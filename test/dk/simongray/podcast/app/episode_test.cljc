(ns dk.simongray.podcast.app.episode-test
  "The view of an episode: what the feed says, and what its files say,
  read through a stand-in for the sender."
  (:require #?(:cljs [dk.simongray.podcast.test-setup])
            [clojure.test :refer [deftest is testing]]
            [dk.simongray.like-minded.store :as store]
            [dk.simongray.podcast.app.episode :as episode]
            [dk.simongray.podcast.app.episode.impl :as episode.impl]
            [dk.simongray.podcast.feed.local :as local]
            [dk.simongray.podcast.feed.resolve :as resolve]
            [dk.simongray.podcast.feed.rss :as rss]
            [dk.simongray.podcast.test-support :refer [example-guid fetch-from fixture run]]
            [dk.simongray.podcast.test-support.media :refer [audio-frame chap ctoc tag text xing-frame]]
            [dk.simongray.podcast.value :as value]
            [dk.simongray.wary-fetch.async :as async]
            [dk.simongray.webcrypto.bytes :as bytes]))

(def show
  (assoc (rss/parse (fixture "feeds/namespace-example.xml")) :podcast/guid example-guid))

(def item
  "Episode 3, which has a chapters file, two transcripts and five
  enclosures."
  (first (resolve/episodes show)))

(def chapters-json
  "{\"version\":\"1.2.0\",\"chapters\":[{\"startTime\":0,\"title\":\"Intro\"},{\"startTime\":60,\"title\":\"News\"}]}")

(def vtt
  "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\n<v Ann>Hola\n\n00:00:04.000 --> 00:00:06.000\nAdiós\n")

(defn- answering
  "A sender that answers each URL by `answers`, a map of URL to `{:status
  :body}`, and throws for a URL that is not in it, noting each URL in
  `log`."
  [answers log]
  (fn [{:keys [url]}]
    (swap! log conj url)
    (or (some-> (get answers url) (assoc :headers {}))
        (throw (ex-info (str "No route to " url) {:url url})))))

(deftest what-the-feed-says
  (let [v (episode/view show item)]
    (testing "the item, its properties and the identity"
      (is (= "Episode 3 - The Future" (:title v)))
      (is (= "Episode 3 - The Future" (:rss/title v)) "the raw fields stay")
      (is (= "https://example.com/ep0003" (:guid v)))
      (is (= [(:podcast/guid show) "https://example.com/ep0003"] (:id v)))
      (is (= {:type "full" :season 1 :episode 3} (select-keys (:numbering v) [:type :season :episode]))))
    (testing "the show notes as Hiccup and as text"
      (is (= '([:p {} "A look into the future of podcasting and how we get to Podcasting 2.0!"]) (:notes v)))
      (is (= "A look into the future of podcasting and how we get to Podcasting 2.0!" (:text v))))
    (testing "the links of the show notes, which a listener can follow"
      (let [linked (assoc item
                          :rss/link "https://show.example/ep/3"
                          :rss/description (str "<a href=\"/more\">more</a> "
                                                "<a href=\"nytimes.com/x\">news</a>"))]
        (is (= '([:p {} [:a {:href "https://show.example/more"} "more"] " "
                  [:a {:href "https://nytimes.com/x"} "news"]])
               (:notes (episode/view show linked))))
        (is (= '([:p {} [:a {} "more"] " " [:a {:href "https://nytimes.com/x"} "news"]])
               (:notes (episode/view show linked
                                     {:notes-url-fn #(when (re-find #"^nytimes" %2)
                                                       (str "https://" %2))})))
            "by a function of the app")))
    (testing "the times in the show notes, as the app links them"
      (let [timed (assoc item
                         :itunes/duration 4000
                         :rss/description (str "At 12:34 we start, (1:02:03) is late, and 10:30:00 is past the end. "
                                               "<p>Not 12:75, nor <a href=\"https://x.example/\">5:00</a>.</p>"))
            link  (fn [seconds text] [:a {:href (str "#t=" seconds)} text])
            notes #(:notes (episode/view show timed {:timestamp-fn %}))]
        (is (= '([:p {} "At " [:a {:href "#t=754"} "12:34"] " we start, (" [:a {:href "#t=3723"} "1:02:03"]
                  ") is late, and 10:30:00 is past the end."]
                 [:p {} "Not 12:75, nor " [:a {:href "https://x.example/"} "5:00"] "."])
               (notes link))
            "after the notes are made safe, outside links, and within the episode")
        (is (= (:notes (episode/view show timed)) (notes (constantly nil))) "a time that the app leaves")
        (is (= (:text (episode/view show timed)) (:text (episode/view show timed {:timestamp-fn link})))
            "the text as it was")))
    (testing "the headings of the show notes, under those of the page"
      (is (= '([:h3 {} "Links"] [:p {} [:a {:href "#t=754"} "12:34"]])
             (:notes (episode/view show (assoc item :rss/description "<h1>Links</h1><p>12:34</p>")
                                   {:heading-level 3
                                    :timestamp-fn  (fn [seconds text] [:a {:href (str "#t=" seconds)} text])})))))
    (testing "the links of the show notes, as the app makes them"
      (let [linked (assoc item :rss/description "<p><a href=\"https://x.example/\">x</a> at 12:34</p>")
            link   (fn [[tag attrs & children]] (into [tag (assoc attrs :target "_blank")] children))
            v      (episode/view show linked {:link-fn      link
                                              :timestamp-fn (fn [seconds text] [:a {:href (str "#t=" seconds)} text])})]
        (is (= '([:p {} [:a {:href "https://x.example/" :target "_blank"} "x"] " at " [:a {:href "#t=754"} "12:34"]])
               (:notes v))
            "kept as the function gives them, but not the times, which are the app's own")
        (is (= "x at 12:34" (:text v)))))
    (testing "show notes in plain text, read by their lines"
      (let [plain (assoc item
                         :itunes/duration 4000
                         :rss/description (str "Topics:\n1. News at 12:34\n2. Mail\n-----\n"
                                               "More at https://x.example/?t=1:00."))
            link  (fn [[tag attrs & children]] (into [tag (assoc attrs :target "_blank")] children))
            v     (episode/view show plain {:link-fn      link
                                            :timestamp-fn (fn [seconds text] [:a {:href (str "#t=" seconds)} text])})]
        (is (= '([:p {} "Topics:"]
                 [:ol {} [:li {} "News at " [:a {:href "#t=754"} "12:34"]] [:li {} "Mail"]]
                 [:hr {}]
                 [:p {} "More at "
                  [:a {:href "https://x.example/?t=1:00" :target "_blank"} "https://x.example/?t=1:00"] "."])
               (:notes v))
            "a list, a rule, and a bare address as a link of the app's, with no time of the episode in it")
        (is (= "Topics:\n\n1. News at 12:34\n2. Mail\n\nMore at https://x.example/?t=1:00." (:text v)))))
    (testing "show notes in HTML, whose text outside any block is a paragraph"
      (let [bare (assoc item :rss/description "A talk with <b>Ann</b>.<hr><p>Hosted by Bo.</p>")]
        (is (= '([:p {} "A talk with " [:b {} "Ann"] "."] [:hr {}] [:p {} "Hosted by Bo."])
               (:notes (episode/view show bare))))))
    (testing "the enclosure and the transcript, as the options select them"
      (is (= "https://example.com/file-03.mp3" (:url (:enclosure v))))
      (is (= "https://example.com/file-low-03.opus"
             (:url (:enclosure (episode/view show item {:types ["audio/opus"] :max-bitrate 64000})))))
      (is (= "audio/opus" (:type (:enclosure (episode/view show item {:playable-pred #(= "audio/opus" (:type %))})))))
      (is (= "text/vtt" (:type (:transcript v))) "a timed type first")
      (is (= "text/plain" (:type (:transcript (episode/view show item {:transcript-types ["text/plain"]}))))))
    (testing "the chapters that the feed holds, and the file that it names"
      (is (nil? (:chapters v)) "no embedded chapters, no timestamps in the notes")
      (is (= "https://example.com/ep3_chapters.json" (:chapters-url v)))
      (let [timed (assoc item :rss/description "00:00 Intro\n12:30 News")]
        (is (= [:inferred 2] ((juxt :source (comp count :chapters :document)) (:chapters (episode/view show timed)))))
        (is (= [:chapters/inferred] (map :id (:report (:chapters (episode/view show timed))))))))
    (testing "the links to the apps"
      (is (some #(= :podcastindex (:app %)) (:links v))))
    (testing "what a list leaves out is not computed"
      (let [timed (assoc item :rss/description "00:00 Intro\n12:30 News")
            row   (episode/view show timed {:except #{:notes :text :chapters :links}})]
        (is (= "Episode 3 - The Future" (:title row)))
        (is (not-any? #(contains? row %) [:notes :text :chapters :links]))
        (is (= [:inferred] [(:source (:chapters (episode/view show timed {:except #{:notes :text}})))])
            "the chapters read the text, whether the view keeps it or not")))))

(deftest what-the-files-say-when-some-are-left-out
  (let [log (atom [])]
    (run
     (fn []
       (async/then (episode/read-files! (episode/view show item) {:send (answering {} log) :except #{:chapters :transcript :media}})
                   (fn [files]
                     (is (= [] @log) "no file is asked for")
                     (is (= {} files) "nothing to merge into the view")))))))

(deftest what-the-files-say
  (let [log     (atom [])
        answers {"https://example.com/ep3_chapters.json" {:status 200 :body chapters-json}
                 "https://example.com/episode1/transcript.vtt" {:status 200 :body vtt}
                 "https://example.com/file-03.mp3" {:status 200 :body (bytes/of (repeat 64 0))}}
        page    (fn [view opts]
                  (async/then (episode/read-files! view opts) #(merge view %)))]
    (run
     (fn []
       (async/then (page (episode/view show item {:languages ["es"]}) {:send (answering answers log)})
                   (fn [v]
                     (testing "the chapters file, the transcript and the media file"
                       (is (= [:file "https://example.com/ep3_chapters.json" ["Intro" "News"]]
                              ((juxt :source :url #(map :title (:chapters (:document %)))) (:chapters v))))
                       (is (= ["Hola" "Adiós"] (map :body (:segments (:document (:transcript v))))))
                       (is (= "Ann" (:speaker (first (:segments (:document (:transcript v)))))))
                       (is (= "https://example.com/file-03.mp3" (:url (:media v))))
                       (is (= [:file/unknown-format] (map :id (:report (:media v)))) "64 zero bytes are no media file")
                       (is (= 43200000 (:length (:enclosure v))) "the enclosure is as the feed has it")
                       (is (= [[:transcript :transcript/voices-carried] [:media :file/unknown-format]]
                              (map (juxt :part :id) (episode/report v)))
                           "the transcript names Ann on her first cue alone")
                       (is (= 3 (count (distinct @log))) "one request for each file")))))
     (fn []
       (async/then (page (episode/view show item {:transcript-types ["text/plain"]}) {:send (answering answers log) :except #{:media}})
                   (fn [v]
                     (testing "without the media file"
                       (is (nil? (:media v)))
                       (is (= "text/plain" (:type (:transcript v))))
                       (is (= :file/unreachable (:id (:error (:transcript v)))) "the plain transcript has no route")
                       (is (= [[:transcript :file/unreachable]] (map (juxt :part :id) (episode/report v)))))))))))

(deftest the-files-of-a-local-episode
  (let [b     (bytes/of (concat (tag 3 (ctoc 3 "t" ["a"]) (chap 3 "a" 0 5000 (text 3 "TIT2" "Opening")))
                                (xing-frame 10) (audio-frame)))
        feed  (local/feed [{:url "file:///Users/ann/Books/Dune/01.mp3" :name "01.mp3" :media {:format :mp3 :tags {:album "Dune"}}}])
        log   (atom [])
        opts  {:fetch (fetch-from b log) :send (fn [_] (throw (ex-info "No request" {})))}]
    (run #(async/then (episode/read-files! (episode/view feed (first (:rss/items feed))) opts)
                      (fn [{:keys [chapters]}]
                        (is (= [:media ["Opening"]] [(:source chapters) (map :title (:chapters (:document chapters)))])
                            "the chapters of the file, read through the fetch of the app")
                        (is (seq @log)))))))

(deftest what-a-stream-says
  (let [log     (atom [])
        master  "https://s.example/ep/master.m3u8"
        feed    {:rss/title "Show"
                 :rss/items [{:rss/title "Ep" :rss/guid {:content "ep"} :itunes/duration 600
                              :rss/enclosure {:url master :type "application/vnd.apple.mpegurl" :length 0}}]}
        answers {master
                 {:status 200
                  :body   (str "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720,"
                               "CODECS=\"avc1.64001F,mp4a.40.2\"\n720/index.m3u8\n")}
                 "https://s.example/ep/720/index.m3u8"
                 {:status 200
                  :body   (str "#EXTM3U\n#EXT-X-TARGETDURATION:10\n"
                               (apply str (repeat 70 "#EXTINF:10,\nseg.ts\n")) "#EXT-X-ENDLIST\n")}}
        read    (fn [answers]
                  (episode/read-files! (episode/view feed (first (:rss/items feed)))
                                       {:send (answering answers log) :except #{:chapters :transcript}}))]
    (run
     (fn []
       (async/then (read answers)
                   (fn [{:keys [media duration] :as files}]
                     (testing "the playlists of an HLS enclosure"
                       (is (= [:hls true 700.0 1] [(:format media) (:video? media) duration (count (:variants media))]))
                       (is (= [[:media :file/duration]] (map (juxt :part :id) (episode/report files)))
                           "a stream 100 seconds longer than the feed says, so a position may not carry over")))))
     (fn []
       (async/then (read (assoc-in answers [master :status] 404))
                   (fn [{:keys [media]}]
                     (testing "a playlist that isn't there"
                       (is (= :file/unreachable (:id (:error media)))))))))))

(deftest the-order-of-the-chapter-sources
  (let [log      (atom [])
        embedded (assoc item :psc/chapters [{:start "00:00:00" :title "Embedded"}])
        timed    (assoc item :rss/description "00:00 Intro\n12:30 News")
        gone     {"https://example.com/ep3_chapters.json" {:status 404 :body ""}}
         source  (fn [item answers]
                   (async/then (episode/read-files! (episode/view show item) {:send (answering answers log) :except #{:media}})
                               (fn [files] [(:source (:chapters files)) (map :id (:report (:chapters files))) (:id (:error (:chapters files)))])))]
    (run
     (fn []
       (async/then (source embedded {"https://example.com/ep3_chapters.json" {:status 200 :body chapters-json}})
                   #(is (= [:file () nil] %) "the file first")))
     (fn []
       (async/then (source embedded gone)
                   #(is (= [:embedded [:file/unreachable] nil] %) "then the embedded ones, told of the file")))
     (fn []
       (async/then (source timed gone)
                   #(is (= [:inferred [:chapters/inferred :file/unreachable] nil] %) "then the timestamps")))
     (fn []
       (async/then (source item gone)
                   #(is (= [:file [] :file/unreachable] %) "nothing else: the file, with its error"))))))

(deftest a-cache-of-the-companion-files
  (let [url    "https://example.com/ep3_chapters.json"
        cache  (store/memory (atom {}))
        asked  (atom [])
        server (atom (fn [_] {:status 200 :body chapters-json :headers {"etag" ["\"v1\""]}}))
        send   (fn [{:keys [headers] :as request}]
                 (swap! asked conj (get headers "If-None-Match"))
                 (@server request))
        titles (fn []
                 (async/then (episode/read-files! (episode/view show item) {:send send :cache cache :except #{:media :transcript}})
                             #(map :title (:chapters (:document (:chapters %))))))]
    (run
     (fn []
       (async/then
        (titles)
        (fn [first-titles]
          (is (seq first-titles))
          (reset! server (fn [{:keys [headers]}]
                           (if (= "\"v1\"" (get headers "If-None-Match"))
                             {:status 304 :body "" :headers {}}
                             {:status 200 :body "{}" :headers {}})))
          (async/then
           (titles)
           (fn [again]
             (is (= first-titles again) "a 304 gives the kept copy")
             (is (= [nil "\"v1\""] @asked) "asked for again with its ETag")
             (reset! server (fn [_] (throw (ex-info "offline" {}))))
             (async/then
              (titles)
              (fn [offline]
                (is (= first-titles offline) "and so does a request that fails")
                (reset! server (fn [_] {:status 200 :body chapters-json :headers {"cache-control" ["no-store"]}}))
                (let [fresh (store/memory (atom {}))]
                  (async/then (episode/read-files! (episode/view show item) {:send send :cache fresh :except #{:media}})
                              (fn [_]
                                (is (nil? ((:fetch fresh) (episode.impl/cache-name url) {})) "but none that says no-store"))))))))))))))

(def album
  "The feed of an album with a block of its own and one for its first song."
  "<rss version=\"2.0\" xmlns:podcast=\"https://podcastindex.org/namespace/1.0\"><channel>
   <title>Album</title><podcast:guid>fd</podcast:guid>
   <podcast:value type=\"lightning\" method=\"keysend\">
     <podcast:valueRecipient name=\"Band\" type=\"node\" address=\"02bb\" split=\"100\"/>
   </podcast:value>
   <item><title>Song</title><guid isPermaLink=\"false\">song-1</guid>
     <enclosure url=\"https://album.example/1.mp3\" length=\"1\" type=\"audio/mpeg\"/>
     <podcast:value type=\"lightning\" method=\"keysend\">
       <podcast:valueRecipient name=\"Singer\" type=\"node\" address=\"02cc\" split=\"100\"/>
     </podcast:value>
   </item></channel></rss>")

(deftest the-value-blocks-of-remote-items
  (let [log     (atom [])
        found   {:feed-guid "fa" :item-guid "a"}
        failing {:feed-guid "fb" :item-guid "b"}
        missing {:feed-guid "fc"}
        song    {:feed-guid "fd" :item-guid "song-1" :feed-url "https://album.example/feed.xml"}
        other   {:feed-guid "fd" :item-guid "song-2" :feed-url "https://album.example/feed.xml"}
        block   {:recipients  [{:name "Host" :type "node" :address "01" :split 100}]
                 :time-splits (map-indexed (fn [i remote] {:start-time (* 100 i) :duration 100 :remote-item remote})
                                           [found failing missing song other])}
        index   "https://api.podcastindex.org/api/1.0/value/"
        answers {(str index "byepisodeguid?podcastguid=fa&episodeguid=a")      {:status 200 :body (fixture "index/value-byepisodeguid.json")}
                 (str index "byepisodeguid?podcastguid=fb&episodeguid=b")      {:status 500 :body ""}
                 (str index "bypodcastguid?guid=fc")                           {:status 200 :body (fixture "index/status-false.json")}
                 (str index "byepisodeguid?podcastguid=fd&episodeguid=song-1") {:status 400 :body (fixture "index/status-false.json")}
                 (str index "byepisodeguid?podcastguid=fd&episodeguid=song-2") {:status 400 :body (fixture "index/status-false.json")}
                 (str index "bypodcastguid?guid=fd")                           {:status 200 :body (fixture "index/status-false.json")}
                 "https://album.example/feed.xml"                              {:status 200 :body album}}
        names   #(update-vals % (fn [block] (map :name (:recipients block))))]
    (run
     (fn []
       (async/then (episode/fetch-remote-values! {:value block} {:send (answering answers log) :index {:key "K" :secret "S"}})
                   (fn [{:keys [remote-values remote-report]}]
                     (testing "from the index, and from the feed when the index has none"
                       (is (= {found ["Artist" "Label"] missing () song ["Singer"] other ["Band"]} (names remote-values)))
                       (is (= 1 (count (filter #{"https://album.example/feed.xml"} @log))) "the album once"))
                     (testing "a failure is left out and reported"
                       (is (= [[:value/remote-unresolved failing 500]] (map (juxt :id :remote-item :status) remote-report))))
                     (testing "as recipients-at takes them"
                       (is (= ["Artist" "Label"] (map :name (:recipients (value/recipients-at block 50 remote-values)))))
                       (is (= [] (:recipients (value/recipients-at block 150 remote-values))) "only the fees, as there are none")
                       (is (= ["Host"] (map :name (:recipients (value/recipients-at block 250 remote-values)))))))))
     (fn []
       (reset! log [])
       (async/then (episode/fetch-remote-values! {:value block} {:send (answering answers log)})
                   (fn [{:keys [remote-values remote-report]}]
                     (testing "without the index, only the feed URLs"
                       (is (= {song ["Singer"] other ["Band"]} (names remote-values)))
                       (is (= [found failing missing] (map :remote-item remote-report)))
                       (is (= ["https://album.example/feed.xml"] @log))))))
     (fn []
       (async/then (episode/fetch-remote-values! {:value block} {:fetch (fn [url _] (throw (ex-info "Gone" {:url url})))})
                   (fn [{:keys [remote-values remote-report]}]
                     (testing "a fetch of its own, which throws"
                       (is (= {} remote-values))
                       (is (= [[song "Gone"] [other "Gone"]]
                              (map (juxt :remote-item :reason) (filter :url remote-report))))))))
     (fn []
       (async/then (episode/fetch-remote-values! {:value (dissoc block :time-splits)} {:send (answering {} log)})
                   #(is (= {} %) "nothing to merge without remote items"))))))
