(ns podcast-server.device-test
  "The server's device on temporary folders, with a feed served by a stub:
  a step of its library through the server's sync folder, a restart from
  its data folder, and the gpodder API behind the server's routes."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [dk.simongray.like-minded.store.folder :as folder]
            [dk.simongray.podcast.app.device :as app-device]
            [dk.simongray.podcast.app.feeds :as feeds]
            [dk.simongray.podcast.app.library :as library]
            [dk.simongray.podcast.app.library.impl :as library.impl]
            [dk.simongray.podcast.feed.guid :as guid]
            [dk.simongray.podcast.feed.rss :as rss]
            [dk.simongray.podcast.profile :as profile]
            [dk.simongray.podcast.test-support :refer [sync! with-temp-dir]]
            [dk.simongray.podcast.util.json :as json]
            [dk.simongray.wary-fetch :as http]
            [dk.simongray.wary-fetch.secret :as secret]
            [io.pedestal.connector.test :refer [response-for]]
            [podcast-server.device :as device]
            [podcast-server.service :as service]))

(def url "https://a.example/rss")

(def id
  [(guid/from-url url) "a1"])

(def feed
  (rss/parse (str "<rss version=\"2.0\"><channel><title>A</title>"
                      "<item><title>One</title><guid>a1</guid>"
                      "<enclosure url=\"https://a.example/1.mp3\" type=\"audio/mpeg\" length=\"1\"/></item>"
                      "</channel></rss>")))

(defn- fetch
  "The feed at `u`, as podcast/fetch! gives it, without the network."
  [u _]
  {:status 200 :url u :feed feed})

(defn- phone-synced!
  "Sync a phone that subscribes to the feed and is ten minutes into its
  episode through `store`."
  [store]
  (sync! (-> (profile/make "phone")
             (profile/subscribe (first id) {:url url :title "A"} #inst "2026-01-01T01:00:00Z")
             (profile/progress id 600 3600 #inst "2026-01-01T01:00:01Z"))
         [(library/backend store)]
         {:at #inst "2026-01-01T01:00:02Z"}))

(deftest the-library-follows-the-listener
  (with-temp-dir
    (fn [dir]
      (let [store (service/sync-store {:data-dir dir})]
        (phone-synced! store)
        (let [lib     (atom (app-device/make))
              library (device/step! lib (library/backend store) {:fetch fetch})]
          (is (identical? library @lib) "the step leaves the library in the atom")
          (is (some? (get-in library [:sync :at])) "synced")
          (is (= (feeds/slim feed) (get-in library [:feeds (first id) :feed])) "the slim feed of the phone's subscription")
          (is (= 600 (:position (profile/episode-entry (:profile library) id))) "the phone's progress")
          (is (.isFile (io/file dir "sync" "podcast-server.edn")) "the library's own document"))))))

(deftest a-restart
  (with-temp-dir
    (fn [dir]
      (let [store   (service/sync-store {:data-dir dir})
            backend (library/backend store)
            data    (folder/store dir)
            asked   (atom [])
            fetch   (fn [u _] (swap! asked conj u) {:status 200 :url u :feed feed :etag "\"v1\""})]
        (phone-synced! store)
        (device/save! (device/step! (atom (app-device/make)) backend {:fetch fetch}) data)
        (is (= [url] @asked))
        (reset! asked [])
        (let [lib     (atom (device/restore! (app-device/make) data))
              library (device/step! lib backend {:fetch fetch :store data})]
          (is (= [] @asked) "no fetch, since the saved feed isn't due yet")
          (is (= "\"v1\"" (get-in library [:feeds (first id) :etag])))
          (is (not (library/loaded? library (first id))) "the feed stays in its document")
          (is (= 600 (:position (profile/episode-entry (:profile library) id))) "the profile, from the sync documents"))
        (spit (io/file dir library.impl/saved-name) "{:feeds")
        (is (= {} (:feeds (device/restore! (app-device/make) data))) "a file that can't be read is left out")))))

(deftest the-gpodder-api-names-episodes-by-the-feeds
  (with-temp-dir
    (fn [dir]
      (let [settings    (assoc service/defaults :port 0 :data-dir dir)
            store       (service/sync-store settings)
            lib         (atom (app-device/make))
            c           (service/connector settings store lib)
            credentials {"authorization" (secret/reveal (http/authorization {:username "simon" :password "x"}))}
            answer      #(:body (response-for c :get "/api/2/episodes/simon.json?since=0" :headers credentials))
            actions     (fn []
                          (map (juxt #(get % "episode") #(get % "position"))
                               (get (json/parse (str (answer))) "actions")))]
        (phone-synced! store)
        (is (= [] (actions)) "no URL for the episode while the server has no feed")
        (device/step! lib (library/backend store) {:fetch fetch})
        (is (= [["https://a.example/1.mp3" 600]] (actions)) "named by the feed that the library fetched")
        (device/unload! lib (folder/store dir))
        (is (not (library/loaded? @lib (first id))))
        (is (= [["https://a.example/1.mp3" 600]] (actions)) "and by its skeleton once the feed is let go")))))

(deftest the-gpodder-api-after-a-restart
  (with-temp-dir
    (fn [dir]
      (let [settings    (assoc service/defaults :port 0 :data-dir dir)
            store       (service/sync-store settings)
            started     #(service/connector settings store (atom (app-device/make)))
            credentials {"authorization" (secret/reveal (http/authorization {:username "simon" :password "x"}))}
            devices     #(json/parse (str (:body (response-for % :get "/api/2/devices/simon.json" :headers credentials))))]
        (response-for (started) :post "/api/2/devices/simon/phone.json"
                      :body (json/write-str {"caption" "My phone" "type" "mobile"}) :headers credentials)
        (is (.isFile (io/file dir app-device/book-name)) "the book, in the data folder")
        (is (= [{"id" "phone" "caption" "My phone" "type" "mobile" "subscriptions" 0}] (devices (started)))
            "a device that registered before the restart")
        (spit (io/file dir app-device/book-name) "{:index")
        (is (= [] (devices (started))) "a book that can't be read is left out")))))
