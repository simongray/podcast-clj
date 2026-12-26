(ns podcast-server.device
  "The server as one of the listener's devices: the library and the
  gpodder API of dk.simongray.podcast.app.device, with a timer that runs
  the library's steps, an atom that holds the library between them, and a
  log of what went wrong.

  The library syncs every minute, then fetches the feeds that are due and
  those that WebSub hubs pushed. The gpodder API syncs before and after
  each call.

  The library saves the slim part of each feed to the server's data
  folder, and keeps no feed in memory between its steps. The gpodder API
  keeps its book in the data folder too."
  (:require [dk.simongray.podcast.app.device :as device]
            [dk.simongray.podcast.app.library :as library]
            [io.pedestal.log :as log]
            [podcast-server.hubs :as hubs])
  (:import [java.util.concurrent Executors ScheduledExecutorService TimeUnit]))

(def step-seconds
  "How often the library syncs and checks which feeds are due."
  60)

(defn save!
  "Write the saved parts of `library` to `data-store`, and log a failure."
  [library data-store]
  (let [{:keys [error] :as saved} (device/save! library data-store)]
    (when error
      (log/warn :msg "The library couldn't be saved" :problem error))
    saved))

(defn restore!
  "The server's `library` with what was saved to `data-store`, with what
  didn't read logged."
  [library data-store]
  (let [{:keys [library report]} (device/restore! library data-store)]
    (doseq [problem report]
      (log/warn :msg (str "The saved library couldn't be read, so its "
                          "feeds are fetched again")
                :problem problem))
    library))

(defn step!
  "Run a step of `lib`, an atom of the server's library, through `backend`
  with the `opts` of device/step!, and log the backends that didn't sync
  and the feeds that it couldn't fetch. Returns the library."
  ([lib backend]
   (step! lib backend {}))
  ([lib backend opts]
   (let [{:keys [library report]} (device/step! @lib backend opts)]
     (doseq [{:keys [id] :as problem} report]
       (cond
         (= :sync/backend-failed id)
         (log/warn :msg "The library couldn't sync" :problem problem)

         (not= "sync" (some-> id namespace))
         (log/warn :msg "The library couldn't fetch a feed" :problem problem)))
     ;; a merge keeps the atom's own skeletons, so they're taken again from
     ;; the feeds that the step fetched
     (swap! lib #(device/remembered (library/merge % library))))))

(defn unload!
  "Let the feeds of `lib`, an atom of the server's library, go from memory,
  each written to its document in `data-store` first, and log a failure."
  [lib data-store]
  (let [{:keys [library report]} (library/unload! @lib data-store :all)]
    (doseq [problem report]
      (log/warn :msg "The feeds couldn't be let go" :problem problem))
    (swap! lib library/merge library)))

(defn start!
  "Run a step of `lib`, an atom of the server's library, through the sync
  folder `sync-store` now and every step-seconds after, and save it to
  `data-store` when its feeds change. With `hubs`, each step also fetches
  the feeds that their hubs pushed, and then sends the hubs what the shows
  need. Returns the executor that runs the steps."
  ([lib sync-store data-store]
   (start! lib sync-store data-store nil))
  ([lib sync-store data-store hubs]
   (let [backend (library/backend sync-store)
         run     #(step! lib backend (assoc % :store data-store))
         step    (fn []
                   (try
                     (let [before (select-keys @lib device/saved-keys)
                           pushed (some-> hubs hubs/pushed!)]
                       (run {})
                       (when (seq pushed)
                         (run {:feed-guids (vec pushed)}))
                       (when hubs
                         (hubs/ask! @lib hubs))
                       (when (not= before (select-keys @lib device/saved-keys))
                         (save! @lib data-store))
                       (unload! lib data-store))
                     ;; the executor runs no more steps after one that throws
                     (catch Throwable e
                       (log/error :msg "A step of the library failed"
                                  :exception e))))]
     (doto (Executors/newSingleThreadScheduledExecutor)
       (.scheduleWithFixedDelay ^Runnable step 0 step-seconds
                                TimeUnit/SECONDS)))))

(defn stop!
  "Stop the steps that `executor` runs."
  [^ScheduledExecutorService executor]
  (.shutdownNow executor)
  nil)

(defn gpodder-handler
  "The gpodder API for AntennaPod, Kasts and gPodder over the sync folder
  `sync-store`, with its book in `data-store`, naming episodes by the
  feeds in `lib`, an atom of the server's library. It lets in the apps
  that `authorized-pred`, a function of a user name and a password, says
  yes to, and logs a book that didn't read or couldn't be saved."
  [sync-store data-store lib authorized-pred]
  (let [logged (fn [{:keys [error] :as result}]
                 (when error
                   (log/warn :msg "The book of the gpodder API didn't read or save"
                             :problem error))
                 result)]
    (device/gpodder-handler
     sync-store
     #(deref lib)
     authorized-pred
     {:book       (:book (logged (device/read-book! data-store)))
      :on-book-fn #(logged (device/save-book! data-store %))})))
