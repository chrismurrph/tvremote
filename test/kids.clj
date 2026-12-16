#!/usr/bin/env bb
;; Children's videos (2026-11-14, YouTube; 2026-12-07, Netflix and the 🧒 button):
;; under a name that isn't a child's, a phone play of one is refused and one that
;; comes on anyway is paused. Loads a COPY of tvremote.clj with a test config and
;; the seed lists, like nf_profile.clj, and stubs the tabs, so no Chrome is touched.
;; Run: bb test/kids.clj
(require '[babashka.fs :as fs] '[clojure.test :as t :refer [deftest is testing]])
(def test-dir (str (fs/create-temp-dir {:prefix "tvremote-kids"})))
(let [root (str (fs/parent (fs/parent (fs/absolutize *file*))))]
  (spit (str test-dir "/config.edn")
        (pr-str {:cdp-port 9333
                 :people [{:name "Chris"} {:name "Rica"} {:name "Zyra" :child? true :fade-min 15}]}))
  (fs/copy (str root "/tvremote.clj") (str test-dir "/tvremote.clj"))
  ;; The lists are data on the TV, not in git (2026-12-07): a small stand-in here.
  (spit (str test-dir "/kids-channels.txt") "Super Simple Songs - Kids Songs\nCocomelon - Nursery Rhymes\n")
  (spit (str test-dir "/kids-titles.txt") "Masha and the Bear\nBarbie\n")
  (System/setProperty "tvremote.dir" test-dir)
  (load-file (str test-dir "/tvremote.clj")))
(in-ns 'tvremote)
(require '[clojure.test :as t :refer [deftest is testing]] '[clojure.string :as str] '[babashka.fs :as fs])

(def a-kids-channel (first (remove str/blank? (str/split-lines (slurp kids-channels-file)))))

(defmacro quiet [& body] `(binding [*out* (java.io.StringWriter.)] ~@body))

(defn yt-stubs
  "act's YouTube play with the tab stubbed; plays logged in calls."
  [calls]
  {#'wake-screen! (fn [] nil) #'keep-awake! (fn [_] nil) #'chrome-up? (fn [] true)
   #'tv-target (fn [] {:id "nf" :type "page" :url "https://www.netflix.com/browse"})
   #'ensure-nf-profile! (fn [& _] nil)
   #'record-watching-2! (fn [] nil) #'set-owner! (fn [& _] nil) #'set-opened! (fn [& _] nil)
   #'yt-play (fn [id] (swap! calls conj [:yt-play id]) true)
   #'navigate (fn [_ url] (swap! calls conj [:navigate url]))})

(deftest youtube-kids-words-and-channels
  (testing "a children's word in the title or channel, or a listed channel"
    (is (kids? {:title "Peppa Pig full episodes" :channel "x"}))
    (is (kids? {:title "Anything" :channel a-kids-channel}))
    (is (not (kids? {:title "John Mearsheimer: Europe Sacrifices Ukraine" :channel "Glenn Diesen"})))))

(deftest youtube-phone-play
  (testing "under Rica's name a children's video is refused; under Zyra's it plays"
    (let [calls (atom [])]
      (with-redefs-fn (yt-stubs calls)
        (fn [] (quiet
                 (is (= false (:ok (act "yt-play" {:id "abcdefghijk" :t "Peppa Pig full episodes" :u "rica"}))))
                 (is (str/includes? (:error (act "yt-play" {:id "abcdefghijk" :t "Peppa Pig" :u "rica"})) "Zyra"))
                 (is (:ok (act "yt-play" {:id "abcdefghijk" :t "Peppa Pig full episodes" :u "zyra"})))
                 (is (= [[:yt-play "abcdefghijk"]] @calls))))))))

(defn tick-with
  "kids-tick! on `svc` under `who`, the playing item `info`. Returns whether it paused."
  [svc who info]
  (let [paused (atom false)]
    (reset! service svc) (reset! tv-who who) (reset! kids-block nil) (reset! kids-fade nil)
    (with-redefs [current-player (fn [] (if (= svc "yt") {:t {:id "yt"} :yt true} {:t {:id "nf"}}))
                  yt-do (fn [_ body] (if (str/includes? body "pauseVideo") (reset! paused true)
                                         (assoc info :playing true :d 600)))
                  player-do (fn [_ body] (cond (str/includes? body "pause()") (reset! paused true)
                                               :else true))
                  js (fn [_ s] (when (= s nf-meta-js) info))
                  player-playing? (fn [_] true)]
      (quiet (kids-tick!)))
    @paused))

(deftest youtube-tick
  (testing "a children's YouTube video that comes on under Rica's name is paused, and the phone told"
    (is (tick-with "yt" "rica" {:title "Peppa Pig full episodes" :channel "x"}))
    (is (= "Peppa Pig full episodes" (:title @kids-block))))
  (testing "under Zyra's name it plays"
    (is (not (tick-with "yt" "zyra" {:title "Peppa Pig full episodes" :channel "x"}))))
  (testing "a grown-up's video plays under Rica's name"
    (is (not (tick-with "yt" "rica" {:title "Mearsheimer" :channel "Glenn Diesen"})))))

(deftest netflix-titles
  (testing "a show in kids-titles.txt, as whole words, or a children's word"
    (is (kids? {:show "Masha and the Bear" :title "Masha and the Bear · E1 · April Fool's Day"}))
    (is (kids? {:show "Barbie Dolphin Magic"}))
    (is (not (kids? {:show "Barbiecue Kings"})))
    (is (not (kids? {:show "The Whisper Man"})))))

(deftest netflix-phone-play
  (testing "under Rica's name a children's show is refused; under Zyra's it plays"
    (let [calls (atom [])]
      (with-redefs-fn (yt-stubs calls)
        (fn [] (quiet
                 (let [r (act "play" {:id "82658317" :t "Masha and the Bear" :u "rica"})]
                   (is (= false (:ok r)))
                   (is (str/includes? (:error r) "Zyra")))
                 (is (:ok (act "play" {:id "82658317" :t "Masha and the Bear" :u "zyra"})))
                 (is (:ok (act "play" {:id "81278442" :t "The Whisper Man" :u "rica"})))
                 (is (= [[:navigate "https://www.netflix.com/watch/82658317"]
                         [:navigate "https://www.netflix.com/watch/81278442"]] @calls))))))))

(deftest netflix-tick
  (testing "a children's show that comes on under Rica's name is paused, and the phone told"
    (is (tick-with "nf" "rica" {:show "Masha and the Bear" :title "Masha and the Bear · E1"}))
    (is (= "Masha and the Bear · E1" (:title @kids-block))))
  (testing "under Zyra's name it plays"
    (is (not (tick-with "nf" "zyra" {:show "Masha and the Bear" :title "Masha and the Bear · E1"}))))
  (testing "a grown-up's show plays under Rica's name"
    (is (not (tick-with "nf" "rica" {:show "The Whisper Man" :title "The Whisper Man"})))))

(deftest kids-button
  (testing "🧒 on Netflix under Rica's name: the show joins kids-titles.txt, and what is on FADES, it is not paused"
    (reset! kids-fade nil) (reset! fade-clock {}) (reset! fade-shown 1.0)
    (let [paused (atom false) css (atom [])
          meta {:show "Gabby's Dollhouse" :title "Gabby's Dollhouse · E2"}]
      (reset! service "nf") (reset! tv-who "rica")
      (with-redefs [current-player (fn [] {:t {:id "nf"}})
                    targets (fn [] [{:id "nf" :type "page" :url "https://www.netflix.com/watch/1"}])
                    js (fn [_ s] (cond (= s nf-meta-js) meta
                                       (str/includes? s "tvr-fade") (do (swap! css conj s) true)
                                       :else nil))
                    player-do (fn [_ body] (when (str/includes? body "pause()") (reset! paused true)) true)
                    player-playing? (fn [_] true)]
        (let [r (quiet (kids-add!))]
          (is (= {:ok true :added "Gabby's Dollhouse" :kind "title"} r)))
        (quiet (kids-tick!))
        (is (not @paused) "the show on screen is not paused under Rica's name")
        ;; 7.5 of Zyra's 15 minutes later, the picture is at half brightness
        (swap! fade-clock assoc "rica" {:watched (* 75 6000) :last (System/currentTimeMillis)})
        (quiet (fade-tick!))
        (is (some #(str/includes? % "brightness(0.5") @css) "the fade's CSS goes on")
        (quiet (kids-tick!))
        (is (not @paused) "still not paused"))
      (is (some #{"Gabby's Dollhouse"} (str/split-lines (slurp kids-titles-file))))
      (is (kids? {:show "Gabby's Dollhouse"}))))
  (testing "a later phone play of the same show under Rica's name is refused"
    (let [calls (atom [])]
      (with-redefs-fn (yt-stubs calls)
        (fn [] (quiet (is (= false (:ok (act "play" {:id "1" :t "Gabby's Dollhouse" :u "rica"})))))))))
  (testing "another show comes on by itself under Rica's name: the fade HOLDS, and it is not paused (2026-12-16)"
    (reset! kids-fade {:user "rica" :kind "title" :name "gabby's dollhouse"})
    (let [paused (atom false)]
      (reset! service "nf") (reset! tv-who "rica")
      (with-redefs [current-player (fn [] {:t {:id "nf"}})
                    js (fn [_ s] (when (= s nf-meta-js) {:show "Masha and the Bear" :title "Masha and the Bear · E1"}))
                    player-do (fn [_ body] (when (str/includes? body "pause()") (reset! paused true)) true)
                    player-playing? (fn [_] true)]
        (quiet (kids-tick!)))
      (is (some? @kids-fade))
      (is (not @paused))))
  (testing "🧒 on YouTube adds the channel and fades, not pauses"
    (reset! service "yt") (reset! tv-who "rica")
    (let [paused (atom false)]
      (with-redefs [current-player (fn [] {:t {:id "yt"} :yt true})
                    targets (fn [] [])
                    yt-do (fn [_ body] (cond (str/includes? body "pauseVideo") (reset! paused true)
                                             (str/includes? body "author:null") "Little Angel"
                                             :else {:title "Wheels on the Bus" :channel "Little Angel" :playing true :d 600}))]
        (is (= "channel" (:kind (quiet (kids-add!)))))
        (quiet (kids-tick!)))
      (is (not @paused))
      (is (kids? {:title "Anything" :channel "Little Angel"}))))
  (testing "nothing playing: refused"
    (reset! service "page")
    (is (= false (:ok (quiet (kids-add!)))))))

(defn yt-tick
  "kids-tick! then fade-tick! on YouTube under `who`, `info` playing.
   Returns {:paused bool :css [fade CSS sent]}."
  [who info]
  (let [paused (atom false) css (atom [])]
    (reset! service "yt") (reset! tv-who who)
    (with-redefs [current-player (fn [] {:t {:id "yt"} :yt true})
                  targets (fn [] [{:id "yt" :type "page" :url "https://www.youtube.com/watch?v=abcdefghijk"}])
                  yt-do (fn [_ body] (cond (str/includes? body "pauseVideo") (reset! paused true)
                                           (str/includes? body "author:null") (:channel info)
                                           :else (assoc info :playing true :d 600)))
                  js (fn [_ s] (when (str/includes? s "tvr-fade") (swap! css conj s)) true)
                  player-playing? (fn [_] true)]
      (quiet (kids-tick!) (fade-tick!)))
    {:paused @paused :css @css}))

(deftest held-fade
  (testing "🧒, then YouTube moves on by itself to another channel: the fade holds and keeps darkening (2026-12-16: it went back to full brightness for 30 min)"
    (reset! kids-fade nil) (reset! fade-clock {}) (reset! fade-shown 1.0)
    (yt-tick "rica" {:title "Cooking Challenge" :channel "Multi DO Challenge Japanese"})
    (with-redefs [current-player (fn [] {:t {:id "yt"} :yt true}) targets (fn [] [])
                  yt-do (fn [_ body] (if (str/includes? body "author:null") "Multi DO Challenge Japanese" true))]
      (is (:ok (quiet (kids-add!)))))
    (swap! fade-clock assoc "rica" {:watched (* 9 60000) :last (System/currentTimeMillis)})
    (let [r (yt-tick "rica" {:title "If Everything We Touch Comes Alive!" :channel "im_siowei"})]
      (is (some? @kids-fade) "the fade is still on")
      (is (not (:paused r)) "the autoplayed video is not paused")
      (is (some #(str/includes? % "brightness(0.4") (:css r)) "still dark, not back to full brightness")))
  (testing "a children's video that autoplays after it is not paused either: it fades"
    (is (not (:paused (yt-tick "rica" {:title "Peppa Pig full episodes" :channel "x"})))))
  (testing "a deliberate play from the phone ends the held fade"
    (let [calls (atom [])]
      (with-redefs-fn (merge (yt-stubs calls) {#'ensure-fullscreen! (fn [] nil)})
        (fn [] (quiet (handler {:uri "/act/yt-play" :query-string "id=abcdefghijk&t=Mearsheimer&u=rica"})))))
    (is (nil? @kids-fade)))
  (testing "a refused play (a children's video under Rica's name) does not end it"
    (reset! kids-fade {:user "rica" :kind "channel" :name "im_siowei"})
    (let [calls (atom [])]
      (with-redefs-fn (merge (yt-stubs calls) {#'ensure-fullscreen! (fn [] nil)})
        (fn [] (quiet (handler {:uri "/act/yt-play" :query-string "id=abcdefghijk&t=Peppa%20Pig&u=rica"})))))
    (is (some? @kids-fade)))
  (testing "a change of person ends it too"
    (reset! kids-fade {:user "rica" :kind "channel" :name "im_siowei"})
    (with-redefs [handler-9 (fn [_] {:status 200 :body "{}"})]
      (quiet (handler-10 {:uri "/act/who" :query-string "u=chris"})))
    (is (nil? @kids-fade)))
  (testing "the held fade is saved, so a server restart keeps it"
    (reset! kids-fade nil) (reset! tv-who "rica")
    (with-redefs [current-player (fn [] {:t {:id "yt"} :yt true}) targets (fn [] [])
                  yt-do (fn [_ body] (if (str/includes? body "author:null") "im_siowei" true))]
      (quiet (kids-add!)))
    (is (= "rica" (get-in (load-state) [:kids-fade :user])))))

(deftest kids-marked-in-status
  (testing "/status says when what is on is already on the children's list, for the 🧒 label"
    (with-redefs [status (fn [] {:chrome true :service "yt" :title "Any video" :picked a-kids-channel})
                  recent (fn [& _] []) yt-gone-ids (fn [& _] [])]
      (reset! service "yt")
      (is (:kids-marked (status-2 "rica"))))
    (with-redefs [status (fn [] {:chrome true :service "yt" :title "Mearsheimer" :picked "Glenn Diesen"})
                  recent (fn [& _] []) yt-gone-ids (fn [& _] [])]
      (is (not (:kids-marked (status-2 "rica")))))
    (with-redefs [status (fn [] {:chrome true :service "nf" :title "Masha and the Bear · E1" :show "Masha and the Bear"})
                  recent (fn [& _] []) yt-gone-ids (fn [& _] [])]
      (reset! service "nf")
      (is (:kids-marked (status-2 "rica"))))))

(let [{:keys [fail error test pass]} (t/run-tests 'tvremote)]
  (fs/delete-tree base-dir)
  (println (str test " tests, " (+ pass fail error) " checks, " (+ fail error) " failing"))
  (System/exit (if (pos? (+ fail error)) 1 0)))
