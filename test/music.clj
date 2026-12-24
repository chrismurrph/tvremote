#!/usr/bin/env bb
;; The music loop (2026-12-24): when a song a person chose ends, the next of
;; their songs plays. A pick from the phone (a play, or a Recent tap) starts a
;; new run from that song: the songs below it in the history as it stood at the
;; pick, then round from the top. On 2026-12-24 a Recent pick part-way through
;; went back to the song played 6 minutes before (Divine). Loads a COPY of
;; tvremote.clj with a test config, stubs the tabs, so no Chrome is touched.
;; Run: bb test/music.clj
(require '[babashka.fs :as fs] '[clojure.test :as t :refer [deftest is testing]])
(def test-dir (str (fs/create-temp-dir {:prefix "tvremote-music"})))
(let [root (str (fs/parent (fs/parent (fs/absolutize *file*))))]
  (spit (str test-dir "/config.edn") (pr-str {:cdp-port 9333 :people [{:name "Chris"}]}))
  (fs/copy (str root "/tvremote.clj") (str test-dir "/tvremote.clj"))
  (spit (str test-dir "/kids-channels.txt") "")
  (spit (str test-dir "/kids-titles.txt") "")
  (System/setProperty "tvremote.dir" test-dir)
  (load-file (str test-dir "/tvremote.clj")))
(in-ns 'tvremote)
(require '[clojure.test :as t :refer [deftest is testing]] '[clojure.string :as str])

(defn song [id title] {:id id :key id :title title :category "Music" :time-s 0 :dur-s 240})
(def A (song "AAAAAAAAAAA" "Song A"))
(def B (song "BBBBBBBBBBB" "Song B"))
(def MW (song "m_wdAD2dlDw" "Song m_wd"))
(def DH (song "d_HlPboLRL8" "Song d_Hl"))
(def MI (song "MitskiNoBdy" "Mitski - Nobody (Jimmy Kimmel Live)"))
(def DV (song "pFiqO0Qpa_g" "Divine - Walk Like A Man (1985) HQ"))

(defn set-history! [ws] (update-state! #(assoc-in % [:history "chris" :yt] (vec ws))))
(defn history [] (get-in (load-state) [:history "chris" :yt]))
(defn played-to-top!
  "What the TV does once a video plays: its entry moves to the top."
  [w] (set-history! (cons w (remove #(= (:id w) (:id %)) (history)))))

(def tab {:id "yt" :type "page" :url "https://www.youtube.com/watch?v=x"})

(defmacro with-tv [[played] & body]
  `(let [~played (atom [])]
     (with-redefs [record-watching-2! (fn [] nil)
                   pause-all (fn [& _] nil)
                   yt-target (fn [] tab)
                   cdp (fn [& _] {})
                   wake-screen! (fn [] nil)
                   keep-awake! (fn [_] nil)
                   chrome-up? (fn [] true)
                   yt-play (fn [id#] (swap! ~played conj id#) true)
                   play-yt! (fn [_# w#] (swap! ~played conj (:id w#)) true)]
       (binding [*out* (java.io.StringWriter.)]
         (reset! music-chain nil)
         ~@body))))

(deftest a-recent-pick-starts-a-new-run
  (testing "2026-12-24: Divine played, then m_wd picked from Recent: when m_wd ends, the next is the song below it, not Divine again"
    (with-tv [played]
      (set-history! [A B MW DH MI])
      (act "yt-play" {:id (:id DV) :t (:title DV) :u "chris"})
      (played-to-top! DV)                       ; Recent now: Divine A B m_wd d_Hl Mitski
      (is (= (:id MW) (:id (nth (vec (shown-history "chris" :yt)) 3))))
      (resume! "yt" "chris" 3 (:id MW))
      (played-to-top! MW)                       ; m_wd Divine A B d_Hl Mitski
      (next-music! tab "chris" (:id MW))
      (is (= (:id DH) (last @played)) "the song below m_wd at the pick, not Divine"))))

(deftest a-run-goes-down-then-round-without-repeats
  (testing "after a pick the whole list plays once before any song comes back"
    (with-tv [played]
      (set-history! [DV A B MW DH MI])
      (resume! "yt" "chris" 3 (:id MW))
      (loop [cur (:id MW) n 0]
        (played-to-top! (first (filter #(= cur (:id %)) (history))))
        (when (< n 5)
          (next-music! tab "chris" cur)
          (recur (last @played) (inc n))))
      (is (= [(:id MW) (:id DH) (:id MI) (:id DV) (:id A) (:id B)] @played)))))

(deftest a-later-pick-starts-again-from-there
  (testing "16:00: d_Hl picked from Recent: next is the song below it then (Mitski)"
    (with-tv [played]
      (set-history! [MW DV A B DH MI])
      (resume! "yt" "chris" 4 (:id DH))
      (played-to-top! DH)
      (next-music! tab "chris" (:id DH))
      (is (= (:id MI) (last @played))))))

(deftest a-loop-of-one
  (testing "only one song: it plays again"
    (with-tv [played]
      (set-history! [DV])
      (resume! "yt" "chris" 0 (:id DV))
      (next-music! tab "chris" (:id DV))
      (is (= [(:id DV) (:id DV)] @played)))))

(let [{:keys [fail error test pass]} (t/run-tests 'tvremote)]
  (println (str test " tests, " (+ pass fail error) " checks, " (+ fail error) " failing"))
  (System/exit (if (zero? (+ fail error)) 0 1)))
