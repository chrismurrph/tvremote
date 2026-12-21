#!/usr/bin/env bb
;; Recent's control on its own line (2026-12-21), per person in state.edn:
;; YouTube Off (no list) / Music / Other, and nothing saved = everything, as
;; before; Netflix Off (no list) / On (the default); Reading has none. Recent
;; and resume! both read shown-history, so a tap's index points at the line the
;; phone shows. Loads a COPY of tvremote.clj with a test config and data folder,
;; like kids.clj; no Chrome is touched. Run: bb test/recent_filter.clj
(require '[babashka.fs :as fs] '[clojure.test :as t :refer [deftest is testing]])
(def test-dir (str (fs/create-temp-dir {:prefix "tvremote-recent-filter"})))
(let [root (str (fs/parent (fs/parent (fs/absolutize *file*))))]
  (spit (str test-dir "/config.edn")
        (pr-str {:cdp-port 9333 :people [{:name "Chris"} {:name "Rica"}]}))
  (fs/copy (str root "/tvremote.clj") (str test-dir "/tvremote.clj"))
  (System/setProperty "tvremote.dir" test-dir)
  (load-file (str test-dir "/tvremote.clj")))
(in-ns 'tvremote)
(require '[clojure.test :as t :refer [deftest is testing]])

(defmacro quiet [& body] `(binding [*out* (java.io.StringWriter.)] ~@body))

(defn press
  "act as the phone's press, with the screen wake and keep-awake stubbed."
  [action q]
  (with-redefs [wake-screen! (fn [] nil) keep-awake! (fn [_] nil) chrome-up? (fn [] false)]
    (quiet (act action q))))

(def song  {:id "s1" :key "s1" :title "A song" :channel "Sing King" :category "Music" :time-s 10 :dur-s 200})
(def talk  {:id "t1" :key "t1" :title "A talk" :channel "Glenn Diesen" :category "People & Blogs" :time-s 10 :dur-s 900})
(def song2 {:id "s2" :key "s2" :title "Another song" :channel "Sing King" :category "Music" :time-s 5 :dur-s 200})
(def bare  {:id "b1" :key "b1" :title "No category" :channel "Someone" :time-s 5 :dur-s 300})
(def show1 {:url "u1" :title "A show" :key "A show" :time-s 10 :dur-s 1800})
(def show2 {:url "u2" :title "Another show" :key "Another show" :time-s 10 :dur-s 1800})
(def page1 {:url "https://x.org/a" :title "A page" :key "https://x.org/a"})

(defn fresh! []
  (update-state! (fn [_] {:history {"rica" {:yt [song talk song2 bare] :nf [show1 show2] :page [page1]}}})))

(defn titles [user svc] (mapv :title (recent user svc)))

(deftest youtube-default-is-everything
  (fresh!)
  (testing "nothing saved: everything shows, as before, until a value is picked"
    (is (= ["A song" "A talk" "Another song" "No category"] (titles "rica" "yt")))
    (is (= "all" (recent-filter-of "rica" "yt")))))

(deftest youtube-values
  (fresh!)
  (is (:ok (press "recent-filter" {:svc "yt" :v "music" :u "rica"})))
  (is (= "music" (get-in (load-state) [:recent-filter "rica" "yt"])))
  (is (= ["A song" "Another song"] (titles "rica" "yt")))
  (press "recent-filter" {:svc "yt" :v "other" :u "rica"})
  (testing "Other: everything not Music, including entries with no category"
    (is (= ["A talk" "No category"] (titles "rica" "yt"))))
  (press "recent-filter" {:svc "yt" :v "off" :u "rica"})
  (testing "Off: no Recent list at all"
    (is (= [] (titles "rica" "yt"))))
  (testing "kept per person: Chris still sees his default"
    (is (= "all" (recent-filter-of "chris" "yt")))))

(deftest netflix-values
  (fresh!)
  (testing "default On: Recent as before"
    (is (= "on" (recent-filter-of "rica" "nf")))
    (is (= ["A show" "Another show"] (titles "rica" "nf"))))
  (is (:ok (press "recent-filter" {:svc "nf" :v "off" :u "rica"})))
  (testing "Off: no Recent list"
    (is (= [] (titles "rica" "nf"))))
  (testing "YouTube's setting is separate"
    (is (= 4 (count (titles "rica" "yt")))))
  (press "recent-filter" {:svc "nf" :v "on" :u "rica"})
  (is (= 2 (count (titles "rica" "nf")))))

(deftest refused-values
  (fresh!)
  (is (not (:ok (press "recent-filter" {:svc "yt" :v "on" :u "rica"}))))
  (is (not (:ok (press "recent-filter" {:svc "nf" :v "music" :u "rica"}))))
  (is (not (:ok (press "recent-filter" {:svc "page" :v "off" :u "rica"}))))
  (is (not (:ok (press "recent-filter" {:svc "yt" :v "music"}))))
  (is (nil? (:recent-filter (load-state)))))

(deftest reading-has-no-control
  (fresh!)
  (is (= ["A page"] (titles "rica" "page"))))

(defn resumed [svc i]
  (let [played (atom nil)]
    (with-redefs [record-watching-2! (fn [] nil) pause-all (fn [] nil)
                  set-owner! (fn [& _] nil) set-opened! (fn [& _] nil)
                  yt-target (fn [] {:id "yt"}) tv-target (fn [] {:id "nf"}) cdp (fn [& _] {})
                  play-yt! (fn [_ w] (reset! played (:title w)))
                  load-nf! (fn [_ w] (reset! played (:title w)))]
      (let [r (quiet (resume! svc "rica" i nil))]
        (if (:ok r) @played r)))))

(deftest a-tap-plays-the-line-the-phone-shows
  (fresh!)
  (press "recent-filter" {:svc "yt" :v "other" :u "rica"})
  (testing "index 1 of the Other list (no key sent) is the second Other line"
    (is (= "No category" (resumed "yt" 1))))
  (press "recent-filter" {:svc "yt" :v "off" :u "rica"})
  (testing "Off: there is no line to play"
    (is (= false (:ok (resumed "yt" 0)))))
  (press "recent-filter" {:svc "nf" :v "off" :u "rica"})
  (is (= false (:ok (resumed "nf" 0)))))

(deftest status-tells-the-phone
  (fresh!)
  (press "recent-filter" {:svc "yt" :v "music" :u "rica"})
  (with-redefs [status (fn [] {:chrome true :service "yt"})
                yt-gone-ids (fn [_] #{})]
    (reset! service "yt")
    (let [s (status-2 "rica")]
      (is (= {"yt" "music" "nf" "on"} (:recent-filter s)))
      (is (= ["A song" "Another song"] (mapv :title (:recent s)))))))

(let [{:keys [fail error test pass]} (t/run-tests 'tvremote)]
  (println (str test " tests, " (+ pass fail error) " checks, " (+ fail error) " failing"))
  (System/exit (if (zero? (+ fail error)) 0 1)))
