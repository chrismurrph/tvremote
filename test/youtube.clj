#!/usr/bin/env bb
;; YouTube transport and status (2026-12-09). The scripts the server sends to
;; the YouTube tab run here in node, against a fake page: a /watch page with
;; #movie_player, or a /shorts/ page, where #movie_player is a hidden, idle
;; player and the Short plays in a plain <video>. Loads a COPY of tvremote.clj
;; like netflix.clj, so no Chrome is touched. Run: bb test/youtube.clj
(require '[babashka.fs :as fs] '[babashka.process :as proc] '[cheshire.core :as json]
         '[clojure.test :as t :refer [deftest is testing]])
(let [src (str (fs/parent (fs/parent (fs/absolutize *file*))) "/tvremote.clj")
      dir (str (fs/create-temp-dir {:prefix "tvremote-yt"}))]
  (spit (str dir "/config.edn") "{:cdp-port 9333}")
  (fs/copy src (str dir "/tvremote.clj"))
  (System/setProperty "tvremote.dir" dir)
  (load-file (str dir "/tvremote.clj"))
  (fs/delete-tree dir))
(in-ns 'tvremote)
(require '[clojure.test :as t :refer [deftest is testing]] '[babashka.process :as proc]
         '[cheshire.core :as json])

(def ytab {:id "yt" :type "page" :url "https://www.youtube.com/watch?v=x"})

(defn run-page
  "Runs the script f sends (through js) in node against a fake YouTube page.
   page: :watch or :shorts. Returns {:r value :mp {...} :vids [...]}."
  [page f]
  (let [sent (atom nil)
        _ (with-redefs [js (fn [_ s] (reset! sent s) nil)] (f ytab))
        prelude (str "const shorts=" (= page :shorts) ";
const MP={state:shorts?5:1,vol:40,muted:false,t:100,getPlayerState(){return this.state},
  pauseVideo(){this.state=2},playVideo(){this.state=1},seekTo(s){this.t=s},getCurrentTime(){return this.t},
  getDuration(){return 600},getVolume(){return this.vol},setVolume(v){this.vol=v},unMute(){this.muted=false},
  getVideoData(){return {title:'Watch title',author:'Watch channel'}}};
function V(w,h,paused,t,d){return {offsetWidth:w,offsetHeight:h,paused,currentTime:t,duration:d,volume:0.4,muted:false,ended:false,
  pause(){this.paused=true},play(){this.paused=false;return Promise.resolve()}}}
const vids=shorts?[V(0,0,true,0,0),V(351,624,false,30,58)]:[V(1280,720,false,100,600)];
globalThis.location={pathname:shorts?'/shorts/s3O6n6wddp8':'/watch',href:shorts?'https://www.youtube.com/shorts/s3O6n6wddp8':'https://www.youtube.com/watch?v=x'};
globalThis.document={title:shorts?'(4) What Silver Is Actually Worth - YouTube':'Watch title - YouTube',
  getElementById:id=>id==='movie_player'?MP:null,
  querySelector:s=>null,
  querySelectorAll:s=>/video/.test(s)?vids:[]};
")
        script (str prelude "Promise.resolve(" @sent ").then(r=>console.log(JSON.stringify({r:r===undefined?null:r,
  mp:{state:MP.state,vol:MP.vol,t:MP.t},vids:vids.map(v=>({paused:v.paused,t:v.currentTime,vol:v.volume}))})))")
        res (proc/shell {:out :string :err :string :continue true :in script} "node")]
    (when (seq (:err res)) (println "node:" (:err res)))
    (json/parse-string (:out res) true)))

(deftest watch-page
  (testing "a /watch page: the buttons and status use #movie_player"
    (let [r (run-page :watch yt-toggle)]
      (is (true? (:r r)))
      (is (= 2 (get-in r [:mp :state]))))
    (let [r (run-page :watch #(yt-volume % -0.1))]
      (is (true? (:r r)))
      (is (= 30.0 (double (get-in r [:mp :vol])))))
    (let [r (run-page :watch #(yt-do % yt-status-js))]
      (is (= "Watch title" (get-in r [:r :title])))
      (is (true? (get-in r [:r :playing]))))))

(deftest shorts-page
  (testing "a Short (2026-12-09: it could not be paused or turned down): the buttons act on the Short's own <video>"
    (let [r (run-page :shorts yt-toggle)]
      (is (true? (:r r)))
      (is (true? (get-in r [:vids 1 :paused])) "the playing Short is paused")
      (is (= 5 (get-in r [:mp :state])) "the hidden watch player is left alone"))
    (let [r (run-page :shorts yt-pause)]
      (is (true? (get-in r [:vids 1 :paused]))))
    (let [r (run-page :shorts #(yt-volume % -0.1))]
      (is (true? (:r r)))
      (is (< 0.29 (get-in r [:vids 1 :vol]) 0.31)))
    (let [r (run-page :shorts #(yt-seek % 10000))]
      (is (true? (:r r)))
      (is (= 40 (long (get-in r [:vids 1 :t])))))
    (let [r (run-page :shorts #(yt-do % yt-status-js))]
      (is (= "What Silver Is Actually Worth" (get-in r [:r :title])))
      (is (true? (get-in r [:r :playing])))
      (is (= 30000 (long (get-in r [:r :time]))))
      (is (= 58000 (long (get-in r [:r :duration])))))))

(let [{:keys [fail error test pass]} (t/run-tests 'tvremote)]
  (println (str test " tests, " (+ pass fail error) " checks, " (+ fail error) " failing"))
  (System/exit (if (zero? (+ fail error)) 0 1)))
