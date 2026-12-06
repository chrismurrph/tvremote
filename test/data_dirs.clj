#!/usr/bin/env bb
;; Working data out of the code folder (2026-12-07): settings in the XDG config
;; folder (~/.config/tvremote), state and the children's lists in the XDG data
;; folder (~/.local/share/tvremote), Chrome's logs in the XDG state folder
;; (~/.local/state/tvremote). The code only names the files. Loads a COPY of
;; tvremote.clj in a temp folder that holds the OLD files beside it, with the
;; three folders pointed at temp folders by system properties, so loading it
;; runs the one-time move from the old places. No Chrome is touched.
;; Run: bb test/data_dirs.clj
(require '[babashka.fs :as fs] '[clojure.test :as t :refer [deftest is testing]])
(def old (str (fs/create-temp-dir {:prefix "tvremote-old"})))
(def xdg (str (fs/create-temp-dir {:prefix "tvremote-xdg"})))
(let [src (str (fs/parent (fs/parent (fs/absolutize *file*))) "/tvremote.clj")]
  (fs/copy src (str old "/tvremote.clj"))
  (spit (str old "/config.edn") "{:cdp-port 9333 :people [\"Chris\"]}")
  (spit (str old "/state.edn") "{:volume {\"chris\" 0.3}}")
  (spit (str old "/photos.edn") "{\"a.jpg\" {:rotate 90}}")
  (spit (str old "/video-codecs.edn") "{\"b.mp4\" \"h264\"}")
  (spit (str old "/kids-channels.txt") "Blippi\nSesame Street\n")
  (spit (str old "/kids-titles.txt") "Masha and the Bear\n")
  (spit (str old "/kids-added.edn") "{:channels #{\"pinkfong\" \"blippi\"} :titles #{\"gabby's dollhouse\"}}")
  (spit (str old "/chrome.log") "log")
  (System/setProperty "tvremote.config-dir" (str xdg "/config"))
  (System/setProperty "tvremote.data-dir" (str xdg "/data"))
  (System/setProperty "tvremote.log-dir" (str xdg "/log"))
  (binding [*out* (java.io.StringWriter.)]
    (load-file (str old "/tvremote.clj"))))
(in-ns 'tvremote)
(require '[clojure.test :as t :refer [deftest is testing]] '[clojure.string :as str] '[babashka.fs :as fs])
(def old @(resolve 'user/old))
(def xdg @(resolve 'user/xdg))

(deftest the-three-folders
  (testing "the folders come from the properties, and exist"
    (is (= (str xdg "/config") config-dir))
    (is (= (str xdg "/data") data-dir))
    (is (= (str xdg "/log") log-dir))
    (is (every? fs/directory? [config-dir data-dir log-dir])))
  (testing "with no property: the XDG variable, else the usual place under HOME"
    (is (= "/x/conf/tvremote" (xdg-path "/x/conf" "/home/r" ".config")))
    (is (= "/home/r/.local/share/tvremote" (xdg-path nil "/home/r" ".local/share")))
    (is (= "/home/r/.local/state/tvremote" (xdg-path "" "/home/r" ".local/state"))))
  (testing "the files are named in the new folders, not beside the code"
    (is (= (str xdg "/data/state.edn") state-file))
    (is (= (str xdg "/data/kids-channels.txt") kids-channels-file))
    (is (= (str xdg "/data/kids-titles.txt") kids-titles-file))))

(deftest moved-once-from-the-old-places
  (testing "settings and state moved: gone from beside the code, read from the new place"
    (is (not (fs/exists? (str old "/config.edn"))))
    (is (= ["Chris"] (:people config)))
    (is (not (fs/exists? (str old "/state.edn"))))
    (is (= 0.3 (get-in (load-state) [:volume "chris"])))
    (is (not (fs/exists? (str old "/photos.edn"))))
    (is (= {"a.jpg" {:rotate 90}} @ph-files))
    (is (not (fs/exists? (str old "/video-codecs.edn"))))
    (is (= "h264" (get @video-codecs "b.mp4")))
    (is (fs/exists? (str log-dir "/chrome.log"))))
  (testing "the 🧒 additions are merged into the list files, once each, and the old file goes"
    (is (not (fs/exists? (str old "/kids-added.edn"))))
    (is (= ["Blippi" "Sesame Street" "pinkfong"]
           (remove str/blank? (str/split-lines (slurp kids-channels-file)))))
    (is (= ["Masha and the Bear" "gabby's dollhouse"]
           (remove str/blank? (str/split-lines (slurp kids-titles-file)))))
    (is (kids? {:title "x" :channel "PinkFong"}))
    (is (kids-title? "Gabby's Dollhouse S1"))))

(deftest a-missing-list-is-empty
  (is (= [] (read-list (str xdg "/nothing-here.txt")))))

(deftest the-button-writes-the-list-file
  (testing "🧒 on a Netflix show: one line in kids-titles.txt, and it counts at once"
    (is (= "Bluey Minisodes" (add-kids! "title" "Bluey Minisodes")))
    (is (some #{"Bluey Minisodes"} (str/split-lines (slurp kids-titles-file))))
    (is (kids-title? "bluey minisodes")))
  (testing "pressed again: not written twice"
    (add-kids! "title" "bluey minisodes")
    (is (= 1 (count (filter #(= "bluey minisodes" (str/lower-case %)) (str/split-lines (slurp kids-titles-file)))))))
  (testing "🧒 on a YouTube channel: kids-channels.txt"
    (add-kids! "channel" "Super Simple Songs")
    (is (some #{"Super Simple Songs"} (str/split-lines (slurp kids-channels-file))))
    (is (kids? {:title "x" :channel "super simple songs"}))))

(deftest a-second-load-moves-nothing
  (testing "the move runs only when the new file is missing"
    (spit (str old "/state.edn") "{:volume {\"chris\" 0.9}}")
    (binding [*out* (java.io.StringWriter.)] (migrate-data!))
    (is (= 0.3 (get-in (load-state) [:volume "chris"])))
    (is (fs/exists? (str old "/state.edn")))))

(let [{:keys [fail error test pass]} (t/run-tests 'tvremote)]
  (println (str test " tests, " (+ pass fail error) " checks, " (+ fail error) " failing"))
  (System/exit (if (zero? (+ fail error)) 0 1)))
