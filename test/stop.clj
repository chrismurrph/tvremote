#!/usr/bin/env bb
;; Time over (2026-12-25): after the fade reaches black, a person with
;; :stop-after-min watches on (black, sound on) for that many more minutes, then
;; the video is paused, and stays paused for them until the fade's reset time
;; with nothing on. The 🧒 fade uses the child's value. Loads a COPY of
;; tvremote.clj with a test config, like kids.clj, and stubs the tabs, so no
;; Chrome is touched. Run: bb test/stop.clj
(require '[babashka.fs :as fs] '[clojure.test :as t :refer [deftest is testing]])
(def test-dir (str (fs/create-temp-dir {:prefix "tvremote-stop"})))
(let [root (str (fs/parent (fs/parent (fs/absolutize *file*))))]
  (spit (str test-dir "/config.edn")
        (pr-str {:cdp-port 9333
                 :people [{:name "Chris"} {:name "Rica"}
                          {:name "Zyra" :child? true :fade-min 15 :fade-reset-min 45 :stop-after-min 15}
                          {:name "Ana" :fade-min 15}]}))
  (fs/copy (str root "/tvremote.clj") (str test-dir "/tvremote.clj"))
  (spit (str test-dir "/kids-channels.txt") "Cocomelon - Nursery Rhymes\n")
  (spit (str test-dir "/kids-titles.txt") "Masha and the Bear\n")
  (System/setProperty "tvremote.dir" test-dir)
  (load-file (str test-dir "/tvremote.clj")))
(in-ns 'tvremote)
(require '[clojure.test :as t :refer [deftest is testing]] '[clojure.string :as str] '[babashka.fs :as fs])

(def minute 60000)

(defn tick
  "fade-tick! on YouTube under `who`, a (non-children's) video playing.
   Returns {:paused bool :css [fade CSS sent] :out log}."
  [who]
  (let [paused (atom false) css (atom []) out (java.io.StringWriter.)]
    (reset! service "yt") (reset! tv-who who)
    (with-redefs [current-player (fn [] {:t {:id "yt"} :yt true})
                  targets (fn [] [{:id "yt" :type "page" :url "https://www.youtube.com/watch?v=abcdefghijk"}])
                  yt-do (fn [_ body] (cond (str/includes? body "pauseVideo") (do (reset! paused true) true)
                                           :else {:title "Cooking Challenge" :d 600}))
                  js (fn [_ s] (when (str/includes? s "tvr-fade") (swap! css conj s)) true)
                  player-playing? (fn [_] true)]
      (binding [*out* out] (fade-tick!)))
    {:paused @paused :css @css :out (str out)}))

(defn watched! [who mins & [ago-ms]]
  (swap! fade-clock assoc who {:watched (long (* mins minute))
                               :last (- (System/currentTimeMillis) (or ago-ms 0))}))

(defn reset-all! []
  (reset! kids-fade nil) (reset! fade-clock {}) (reset! fade-shown 1.0))

(defn yt-stubs [calls]
  {#'wake-screen! (fn [] nil) #'keep-awake! (fn [_] nil) #'chrome-up? (fn [] true)
   #'tv-target (fn [] {:id "nf" :type "page" :url "https://www.netflix.com/browse"})
   #'ensure-nf-profile! (fn [& _] nil) #'ensure-fullscreen! (fn [] nil)
   #'record-watching-2! (fn [] nil) #'set-owner! (fn [& _] nil) #'set-opened! (fn [& _] nil)
   #'yt-play (fn [id] (swap! calls conj [:yt-play id]) true)
   #'yt-act (fn [& _] (swap! calls conj [:toggle]) {:ok true})
   #'navigate (fn [_ url] (swap! calls conj [:navigate url]))})

(defn press [path qs]
  (let [calls (atom [])
        r (with-redefs-fn (yt-stubs calls)
            (fn [] (binding [*out* (java.io.StringWriter.)]
                     (handler {:uri path :query-string qs}))))]
    {:calls @calls :body (json/parse-string (:body r) true)}))

(deftest dark-then-stop
  (testing "at 15 min the picture is black, and it keeps playing"
    (reset-all!) (watched! "zyra" 15)
    (let [r (tick "zyra")]
      (is (not (:paused r)))
      (is (some #(str/includes? % "brightness(0") (:css r)))))
  (testing "at 29 min, still black and still playing"
    (watched! "zyra" 29)
    (is (not (:paused (tick "zyra")))))
  (testing "at 30 min (15 after dark) the video is paused, and the log says so"
    (watched! "zyra" 30)
    (let [r (tick "zyra")]
      (is (:paused r))
      (is (str/includes? (:out r) "stop: zyra after 15 min dark"))))
  (testing "an autoplay or a play from the TV after that is paused again by the tick"
    (watched! "zyra" 31)
    (is (:paused (tick "zyra")))))

(deftest phone-refused-while-stopped
  (testing "a phone play or toggle under Zyra's name is refused, with when it comes back"
    (reset-all!) (watched! "zyra" 30 (* 5 minute))
    (reset! service "yt")
    (let [{:keys [calls body]} (press "/act/yt-play" "id=abcdefghijk&t=Bluey&u=zyra")]
      (is (= false (:ok body)))
      (is (re-find #"Zyra's TV time is over — back in 40 min" (str (:error body))))
      (is (empty? calls)))
    (let [{:keys [calls body]} (press "/act/toggle" "u=zyra")]
      (is (= false (:ok body)))
      (is (empty? calls))))
  (testing "someone else's play is not blocked"
    (let [{:keys [body]} (press "/act/yt-play" "id=abcdefghijk&t=Mearsheimer&u=chris")]
      (is (:ok body)))))

(deftest reset-after-the-window
  (testing "45 min with nothing on: the clock resets, so Zyra can watch again"
    (reset-all!) (watched! "zyra" 30 (* 46 minute))
    (let [paused (atom false)]
      (reset! service "yt") (reset! tv-who "zyra")
      (with-redefs [current-player (fn [] {:t {:id "yt"} :yt true})
                    targets (fn [] [])
                    yt-do (fn [_ body] (when (str/includes? body "pauseVideo") (reset! paused true)) {:title "x" :d 600})
                    js (fn [& _] true)
                    player-playing? (fn [_] false)]
        (binding [*out* (java.io.StringWriter.)] (fade-tick!)))
      (is (zero? (get-in @fade-clock ["zyra" :watched])))
      (is (not @paused)))
    (let [{:keys [body]} (press "/act/yt-play" "id=abcdefghijk&t=Bluey&u=zyra")]
      (is (:ok body)))))

(deftest kids-button-stops-too
  (testing "the 🧒 fade under Rica's name uses Zyra's stop: paused 15 min after dark"
    (reset-all!)
    (reset! kids-fade {:user "rica" :kind "channel" :name "im_siowei"})
    (watched! "rica" 29)
    (is (not (:paused (tick "rica"))))
    (watched! "rica" 30)
    (is (:paused (tick "rica"))))
  (testing "a deliberate phone play under Rica's name ends the 🧒 fade and its stop"
    (let [{:keys [body]} (press "/act/yt-play" "id=abcdefghijk&t=Mearsheimer&u=rica")]
      (is (:ok body)))
    (is (nil? @kids-fade))
    (is (not (:paused (tick "rica"))))))

(deftest no-stop-without-the-setting
  (testing "a person with :fade-min but no :stop-after-min is never stopped"
    (reset-all!) (watched! "ana" 90)
    (is (not (:paused (tick "ana"))))))

(let [{:keys [fail error test pass]} (t/run-tests 'tvremote)]
  (fs/delete-tree base-dir)
  (println (str test " tests, " (+ pass fail error) " checks, " (+ fail error) " failing"))
  (System/exit (if (pos? (+ fail error)) 1 0)))
