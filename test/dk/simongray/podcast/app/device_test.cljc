(ns dk.simongray.podcast.app.device-test
  "A server as one of the listener's devices, over stores in memory with a
  feed served by a stub: its library follows a phone's profile and fetches
  the feed, a restart reads back what it saved, and the gpodder API names
  the phone's episode by the feed."
  (:require #?(:cljs [dk.simongray.podcast.test-setup])
            [clojure.test :refer [deftest is]]
            [dk.simongray.like-minded.store :as store]
            [dk.simongray.podcast.app.device :as device]
            [dk.simongray.podcast.app.feeds :as feeds]
            [dk.simongray.podcast.app.library :as library]
            [dk.simongray.podcast.feed.guid :as guid]
            [dk.simongray.podcast.feed.rss :as rss]
            [dk.simongray.podcast.profile :as profile]
            [dk.simongray.podcast.test-support :refer [fixture run sync!]]
            #?(:clj [dk.simongray.podcast.util.json :as json])
            #?(:clj [dk.simongray.wary-fetch :as http])
            [dk.simongray.wary-fetch.async :as async]
            #?(:clj [dk.simongray.wary-fetch.secret :as secret])))

(def url "https://a.example/rss")

(def id
  [(guid/from-url url) "a1"])

(def feed
  (rss/parse (str "<rss version=\"2.0\"><channel><title>A</title>"
                  "<item><title>One</title><guid>a1</guid>"
                  "<enclosure url=\"https://a.example/1.mp3\" type=\"audio/mpeg\" length=\"1\"/></item>"
                  "</channel></rss>")))

(def skeleton-items
  "What a server keeps of the feed's items while the feed isn't loaded."
  [{:rss/guid      {:content "a1"}
    :rss/enclosure {:url "https://a.example/1.mp3" :type "audio/mpeg" :length 1}}])

(defn- fetch
  "The feed at `u`, as podcast/fetch! returns it, without the network."
  [u _]
  {:status 200 :url u :feed feed})

(defn- problems
  "The ids of the diagnostics in the `report` of a restore, without the
  note that ClojureScript reads EDN slowly."
  [report]
  (remove #{:library/slow-format} (map :id report)))

(defn- phone-synced!
  "Sync a phone that subscribes to the feed and is ten minutes into its
  episode through `store`."
  [store]
  (sync! (-> (profile/make "phone")
             (profile/subscribe (first id) {:url url :title "A"} #inst "2026-01-01T01:00:00Z")
             (profile/progress id 600 3600 #inst "2026-01-01T01:00:01Z"))
         [(library/backend store)]
         {:at #inst "2026-01-01T01:00:02Z"}))

(deftest the-device-of-a-server
  (let [library (device/make)]
    (is (= "podcast-server" (get-in library [:profile :device])))
    (is (false? (get-in library [:config :search?])) "which keeps no search index"))
  (is (= "elsewhere" (get-in (device/make {:id "elsewhere" :name "Another server"})
                             [:profile :device]))
      "or the id and the name that the server gives it"))

(deftest the-library-follows-the-listener
  (let [sync-store (store/memory)]
    (run
     #(phone-synced! sync-store)
     #(async/then (device/step! (device/make) (library/backend sync-store) {:fetch fetch})
                  (fn [{:keys [library report]}]
                    (is (some? (get-in library [:sync :at])) "synced")
                    (is (not-any? (comp #{:sync/backend-failed} :id) report))
                    (is (= (feeds/slim feed) (get-in library [:feeds (first id) :feed]))
                        "the slim feed of the phone's subscription")
                    (is (= 600 (:position (profile/episode-entry (:profile library) id)))
                        "the phone's progress")
                    (is (= skeleton-items
                           (get-in (device/skeletons library) [(first id) :feed :rss/items]))
                        "and the skeleton of the feed")))
     #(async/then ((:list sync-store))
                  (fn [documents]
                    (is (some #{"podcast-server.edn"} (map :name documents))
                        "the library's own document"))))))

(deftest a-step-that-cant-sync
  (let [down (assoc (store/memory) :list (fn [] (throw (ex-info "The folder is gone" {}))))]
    (run
     #(async/then (device/step! (device/make) (library/backend down) {:fetch fetch})
                  (fn [{:keys [library report]}]
                    (is (some (comp #{:sync/backend-failed} :id) report)
                        "says so in its report rather than throw")
                    (is (= {} (device/skeletons library))))))))

(deftest a-restart
  (let [sync-store (store/memory)
        documents  (atom {})
        data       (store/memory documents)
        backend    (library/backend sync-store)
        asked      (atom [])
        fetch      (fn [u _]
                     (swap! asked conj u)
                     {:status 200 :url u :feed feed :etag "\"v1\""})]
    (run
     #(phone-synced! sync-store)
     #(async/then (device/step! (device/make) backend {:fetch fetch})
                  (fn [{:keys [library]}]
                    (device/save! library data)))
     #(do (is (= [url] @asked))
          (reset! asked []))
     #(async/then
       (device/restore! (device/make) data)
       (fn [{restored :library :keys [report]}]
         (is (= [] (problems report)))
         (is (not (library/loaded? restored (first id))) "the feed stays in its document")
         (is (= skeleton-items
                (get-in (device/skeletons restored) [(first id) :feed :rss/items]))
             "and the server keeps its skeleton")
         (async/then
          (device/step! restored backend {:fetch fetch :store data})
          (fn [{:keys [library]}]
            (is (= [] @asked) "no fetch, since the saved feed isn't due yet")
            (is (= "\"v1\"" (get-in library [:feeds (first id) :etag])))
            (is (not (library/loaded? library (first id))))
            (is (= 600 (:position (profile/episode-entry (:profile library) id)))
                "the profile, from the sync documents")
            (async/then (library/load! library data [(first id)])
                        (fn [{loaded :library}]
                          (is (= (feeds/slim feed)
                                 (get-in loaded [:feeds (first id) :feed])))))))))
     #(do (swap! documents assoc "library.edn" {:body "{:feeds" :version "9"})
          (async/then (device/restore! (device/make) data)
                      (fn [{:keys [library report]}]
                        (is (= {} (:feeds library)) "a file that can't be read is left out")
                        (is (= [:library/unreadable-document] (problems report))
                            "and reported")))))))

(deftest a-saved-library-reads-back
  (let [data    (store/memory)
        show    (rss/parse (fixture "feeds/namespace-example.xml"))
        library (library/subscribe (device/make) "https://example.com/feed.xml" show)]
    (run
     #(device/save! library data)
     #(async/then
       (device/restore! (device/make) data)
       (fn [{restored :library}]
         (is (= 3 (count (get-in (device/skeletons restored)
                                 [(first (keys (:feeds library))) :feed :rss/items])))
             "the skeleton of the feed, read once")
         (async/then (library/load! restored data :all)
                     (fn [{loaded :library}]
                       (is (= (select-keys library device/saved-keys)
                              (select-keys loaded device/saved-keys))))))))))

#?(:clj
   (defn- call
     "The answer of the gpodder `handler` to a request of `method` for
     `path` with the JSON `body`, if any, as the user simon: its status and
     its body read as JSON."
     ([handler method path]
      (call handler method path nil))
     ([handler method path body]
      (let [[_ uri q] (re-matches #"([^?]*)(?:\?(.*))?" path)
            answer    (handler {:request-method method
                                :uri            uri
                                :query-string   q
                                :body           (some-> body json/write-str)
                                :headers        {"authorization"
                                                 (secret/reveal
                                                  (http/authorization {:username "simon" :password "x"}))}})]
        [(:status answer) (some-> (:body answer) str not-empty json/parse)]))))

#?(:clj
   (deftest the-gpodder-api-names-episodes-by-the-feeds
     (let [sync-store (store/memory)
           data       (store/memory)
           lib        (atom (device/make))
           handler    (device/gpodder-handler sync-store #(deref lib) (constantly true))
           actions    #(map (juxt (fn [a] (get a "episode")) (fn [a] (get a "position")))
                            (get (second (call handler :get "/api/2/episodes/simon.json?since=0"))
                                 "actions"))]
       (phone-synced! sync-store)
       (is (= [] (actions)) "no URL for the episode while the server has no feed")
       (reset! lib (:library (device/step! @lib (library/backend sync-store) {:fetch fetch})))
       (is (= [["https://a.example/1.mp3" 600]] (actions))
           "named by the feed that the library fetched")
       (reset! lib (:library (library/unload! @lib data :all)))
       (is (not (library/loaded? @lib (first id))))
       (is (= [["https://a.example/1.mp3" 600]] (actions))
           "and by its skeleton once the feed is let go")
       (is (some #{"podcast-server-gpodder.edn"} (map :name ((:list sync-store))))
           "through a sync document of its own"))))

#?(:clj
   (deftest the-gpodder-api-keeps-its-book
     (let [sync-store (store/memory)
           documents  (atom {})
           data       (store/memory documents)
           made       #(device/gpodder-handler sync-store
                                               device/make
                                               (constantly true)
                                               {:book       (:book (device/read-book! data))
                                                :on-book-fn (partial device/save-book! data)
                                                :id         "elsewhere-gpodder"})
           devices    #(second (call % :get "/api/2/devices/simon.json"))]
       (is (= {:book nil} (device/read-book! data)) "no book before the first call")
       (call (made) :post "/api/2/devices/simon/phone.json" {"caption" "My phone" "type" "mobile"})
       (is (contains? @documents device/book-name) "the book, in the data store")
       (is (= [{"id" "phone" "caption" "My phone" "type" "mobile" "subscriptions" 0}]
              (devices (made)))
           "a device that registered before the restart")
       (is (some #{"elsewhere-gpodder.edn"} (map :name ((:list sync-store))))
           "under the id that the server gave the handler")
       (swap! documents assoc-in [device/book-name :body] "{:index")
       (is (= [:library/unreadable-document device/book-name]
              ((juxt :id :name) (:error (device/read-book! data))))
           "a book that can't be read is an error")
       (is (= [] (devices (made))) "and the handler starts without it")
       (is (= [:library/save-failed device/book-name]
              ((juxt :id :name)
               (:error (device/save-book! (dissoc data :put) {}))))
           "as is a store that can't keep the book"))))

(deftest a-feed-that-doesnt-read-at-a-restart
  (let [documents (atom {})
        data      (store/memory documents)
        show      (rss/parse (fixture "feeds/namespace-example.xml"))
        library   (library/subscribe (device/make) "https://example.com/feed.xml" show)]
    (run
     #(device/save! library data)
     #(do (swap! documents
                 (fn [docs]
                   (into {} (for [[name doc] docs]
                              [name (if (= "library.edn" name) doc (assoc doc :body "{:feed"))]))))
          (async/then (device/restore! (device/make) data)
                      (fn [{restored :library :keys [report]}]
                        (is (= [:library/unreadable-document] (problems report))
                            "is in the report of the restore")
                        (is (= {} (device/skeletons restored))
                            "and has no skeleton until it's fetched again")))))))
