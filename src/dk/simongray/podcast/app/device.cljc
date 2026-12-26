(ns dk.simongray.podcast.app.device
  "A server as one of the listener's devices: a library that keeps the
  listener's feeds current, and the gpodder API, which names episodes by
  those feeds.

  The library syncs through a sync folder like the listener's other
  devices, and writes a sync document of its own there. A step syncs, and
  fetches the feeds that are due. Nothing here keeps time, so run the
  steps from a timer of your own, e.g. every minute.

  A server holds many feeds for a long time. So the library keeps only
  the slim part of each feed, saves that to a store of its own, so that a
  restart doesn't fetch them all again, and can let the feeds go from
  memory between its steps with library/unload!. What stays in memory is
  a skeleton of each feed, the guid and the media of its items, which
  name the episodes for the gpodder API.

  The gpodder API is a device too, with a sync document of its own. It
  keeps a book in the store: when each change arrived, the apps' devices
  and the URLs of their episodes. So after a restart, the apps get only
  what changed."
  (:require #?(:clj [clojure.edn :as edn])
            #?(:clj [dk.simongray.mind-meld :as crdt])
            [dk.simongray.podcast.app.feeds :as feeds]
            [dk.simongray.podcast.app.library :as library]
            #?(:clj [dk.simongray.podcast.diagnostics :as diagnostics])
            #?(:clj [dk.simongray.podcast.gpodder :as gpodder])
            #?(:clj [dk.simongray.podcast.gpodder.server :as gpodder-server])
            #?(:clj [dk.simongray.podcast.profile :as profile])
            #?(:clj [dk.simongray.podcast.util.time :as time])
            [dk.simongray.wary-fetch.async :as async]
            [dk.simongray.wary-fetch.url :as url]))

(defn make
  "The library of a server, a device of the listener, with the `opts`
  below. Since it doesn't search, it keeps no search index.

  - :id, the id of the device, \"podcast-server\" by default
  - :name, the name that the listener's other devices show for it,
    \"Podcast server\" by default
  - :config, which goes over the library's own"
  ([]
   (make {}))
  ([{:keys [id name config] :or {id "podcast-server" name "Podcast server"} :as opts}]
   (library/make id {:name   name
                     :config (merge {:search? false} config)})))

(def defaults
  "The options of a step of the server's library: its feeds are fetched
  only from the public internet, and only the slim part of each is kept."
  {:allow-pred url/public?
   :keep-fn    feeds/slim})

;; The profile comes back from the sync documents, so it isn't saved, and
;; nor are the cursors of the last sync, which only fit the profile they
;; were made for
(def saved-keys
  "The parts of the library that a server saves between runs: what it
  knows of the feeds and the followed lists."
  [:feeds :fetched-lists])

(defn save!
  "Write the saved parts of `library` to `data-store`, e.g. a folder store,
  which writes a file whole or not at all. It returns what library/save!
  returns, in ClojureScript as a promise."
  [library data-store]
  (library/save! library data-store {:keys saved-keys}))

(defn- skeleton
  "What a server keeps of the feed of `entry` while it isn't loaded: the
  URL, and the guid and the media of each item."
  [{:keys [url feed] :as entry}]
  (let [kept [:rss/guid :rss/enclosure :podcast/alternate-enclosures
              :media/contents :media/group]]
    {:url  url
     :feed {:rss/items (mapv #(select-keys % kept) (:rss/items feed))}}))

(defn skeletons
  "The skeleton of each feed of `library` by the guid of the feed, as a
  step or a restore left them: a map of the :url and a :feed of nothing
  but the guid and the media of each item."
  [library]
  (::known library))

(defn remembered
  "The `library` with the skeleton of each feed that it holds in memory,
  and without those of the feeds that it no longer has."
  [library]
  (let [feeds (:feeds library)]
    (assoc library ::known
           (into (select-keys (::known library) (keys feeds))
                 (for [[feed-guid entry] feeds
                       :when (:feed entry)]
                   [feed-guid (skeleton entry)])))))

(defn restore!
  "The `library` with what was saved to `data-store`, as a map of the
  :library and the :report of what didn't read, in ClojureScript as a
  promise. The feeds stay in their documents, and each is read once for
  its skeleton."
  [library data-store]
  (async/then
   (library/restore! library data-store {:keys saved-keys :load :none})
   (fn [{restored :library :keys [report]}]
     (let [known (fn [lib feed-guid]
                   (async/then
                    (library/load! lib data-store [feed-guid])
                    (fn [{read :library}]
                      (let [entry (get-in read [:feeds feed-guid])]
                        (cond-> lib
                          (:feed entry)
                          (assoc-in [::known feed-guid] (skeleton entry)))))))]
       (async/then (reduce (fn [lib feed-guid]
                             (async/then lib #(known % feed-guid)))
                           (assoc restored ::known {})
                           (library/unloaded restored))
                   (fn [library]
                     {:library library :report report}))))))

(defn step!
  "Sync `library` through `backend`, fetch the feeds that are due, and
  sync again when that changed the profile, with the `opts` of
  library/refresh! over the defaults. It returns a map of the new :library
  and the :report of the syncs and the fetches, in ClojureScript as a
  promise.

  With the :store of the library's data folder in `opts`, the feeds that
  are due are loaded from it. With :feed-guids, those feeds are fetched
  whether they're due or not, e.g. the ones that a WebSub hub pushed. The
  library that it returns holds the feeds that it fetched and the
  skeletons of all of them."
  ([library backend]
   (step! library backend {}))
  ([library backend opts]
   {:pre [(map? opts)]}
   (async/then
    (library/sync! library [backend])
    (fn [{synced :library first-sync :report}]
      (async/then
       (library/refresh! synced (merge defaults opts))
       (fn [{refreshed :library fetches :report}]
         (async/then
          (if (library/unsynced? refreshed)
            (library/sync! refreshed [backend])
            {:library refreshed :report []})
          (fn [{:keys [library report]}]
            {:library (remembered library)
             :report  (vec (concat first-sync fetches report))}))))))))

(def book-name
  "The name of the document in which the gpodder API keeps its book, so
  that after a restart the apps get only what changed."
  "gpodder-book.edn")

;; The gpodder server calls :sync and gets a state back, not a promise of
;; one, and it reads its book as it's made, so the handler is the JVM's
#?(:clj
   (defn- identities
     "The ways to name the shows and episodes of the feeds of the library
     that `library-fn` returns, by their skeletons, as a function of no
     arguments for the gpodder API. The feeds are indexed again only when
     they changed."
     [library-fn]
     (let [indexed (atom nil)
           index   (fn [known]
                     {:known known
                      :names (gpodder/identities
                              (for [[feed-guid skeleton] known]
                                (assoc skeleton :guid feed-guid)))})]
       (fn []
         (let [known (skeletons (library-fn))]
           (:names (swap! indexed #(if (identical? known (:known %))
                                     %
                                     (index known)))))))))

#?(:clj
   (defn gpodder-handler
     "A Ring handler of the gpodder API for AntennaPod, Kasts and gPodder
     over the sync folder `sync-store`. It names episodes by the feeds of
     the server's library, which `library-fn` returns, a function of no
     arguments. It lets in the apps that `authorized-pred` says yes to, a
     function of a user name and a password. The `opts` are:

     - :data-store, the store where the handler keeps its book between
       runs, under book-name. Without one, the apps get every change
       again after a restart
     - :id and :name, those of the handler's own device among the
       listener's, by default \"podcast-server-gpodder\" and \"Podcast
       server, for gpodder apps\"
     - :on-problem-fn, a function of a diagnostic, called when the book
       doesn't read, which starts it anew, or can't be saved

     The diagnostics are :library/unreadable-document and
     :library/save-failed, each with the :name of the book and a :reason."
     ([sync-store library-fn authorized-pred]
      (gpodder-handler sync-store library-fn authorized-pred {}))
     ([sync-store library-fn authorized-pred
       {:keys [data-store id name on-problem-fn]
        :or   {id            "podcast-server-gpodder"
               name          "Podcast server, for gpodder apps"
               on-problem-fn (constantly nil)}
        :as   opts}]
      {:pre [(map? opts)]}
      (let [problem (fn [id e]
                      (on-problem-fn (diagnostics/describe
                                      {:id     id
                                       :name   book-name
                                       :reason (async/explain e)})))
            book    (when data-store
                      (try
                        (some-> ((:fetch data-store) book-name {})
                                :body
                                edn/read-string)
                        (catch Exception e
                          (problem :library/unreadable-document e)
                          nil)))
            save!   (fn [book]
                      (try
                        ((:put data-store) book-name
                                           (binding [*print-length* nil
                                                     *print-level*  nil]
                                             (pr-str book))
                                           {})
                        (catch Exception e
                          (problem :library/save-failed e))))]
        (gpodder-server/handler
         (cond-> {:state           (atom (crdt/identify (profile/make id)
                                                        {:name name}
                                                        (time/now)))
                  :authorized-pred authorized-pred
                  :identities-fn   (identities library-fn)
                  :sync            (gpodder-server/stepper
                                    [(library/backend sync-store)])
                  :book            book}
           data-store (assoc :on-book-fn save!)))))))
