#!/usr/bin/env bb
;; tvremote — a phone remote for Netflix, YouTube and reading on a TV computer.
;;
;; Runs ON the computer plugged into the TV. Serves a phone page (port 7700 by
;; default) and drives a dedicated Chrome (its own profile, so Chrome allows
;; remote control) over the Chrome DevTools Protocol on 127.0.0.1. Settings are
;; in ~/.config/tvremote/config.edn (see config.example.edn). Nothing fakes keystrokes at the desktop
;; level: play/pause/seek go through Netflix's own player API inside the tab,
;; browsing reads the Netflix page itself. See TVREMOTE.md.

(ns tvremote
  (:require [babashka.http-client :as http]
            [babashka.http-client.websocket :as ws]
            [babashka.process :as p]
            [cheshire.core :as json]
            [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as server]))

;; ---------------------------------------------------------------- Settings
;; ~/.config/tvremote/config.edn; every key is optional (config.example.edn).
;;
;; Working data lives outside the code folder (2026-12-07), in the usual Linux
;; (XDG) places, so a deploy's git pull never meets it and git never holds it:
;;   settings   config.edn                              ~/.config/tvremote
;;   data       state.edn, photos.edn, video-codecs.edn,
;;              kids-channels.txt, kids-titles.txt      ~/.local/share/tvremote
;;   logs       chrome.log, chrome.err                  ~/.local/state/tvremote
;; The code only names the files. Each folder can be moved by its XDG variable,
;; or (tests) by the system property tvremote.config-dir / .data-dir / .log-dir,
;; or all three at once by tvremote.dir.

(def base-dir
  "The folder this file is in: the code, the phone page and the helper scripts.
   No working data lives here (2026-12-07)."
  (-> *file* io/file .getAbsoluteFile .getParent))

(def home (System/getenv "HOME"))

(defn xdg-path
  "<xdg>/tvremote, or <home>/<fallback>/tvremote when the XDG variable is unset."
  [xdg home fallback]
  (str (if (str/blank? xdg) (str home "/" fallback) xdg) "/tvremote"))

(defn- data-folder [prop xdg-var fallback]
  (let [d (or (System/getProperty prop) (System/getProperty "tvremote.dir")
              (xdg-path (System/getenv xdg-var) home fallback))]
    (fs/create-dirs d)
    d))

(def config-dir "Settings: config.edn." (data-folder "tvremote.config-dir" "XDG_CONFIG_HOME" ".config"))
(def data-dir "State and lists the remote keeps." (data-folder "tvremote.data-dir" "XDG_DATA_HOME" ".local/share"))
(def log-dir "Chrome's output." (data-folder "tvremote.log-dir" "XDG_STATE_HOME" ".local/state"))

(defn read-list
  "A list file, one entry a line, blank lines skipped; a missing file is []."
  [f]
  (try (vec (remove str/blank? (map str/trim (str/split-lines (slurp f)))))
       (catch Exception _ [])))

(defn migrate-data!
  "Once, at load: files that used to live beside this file move to their new
   folder, each only when the new one is missing. The two children's lists
   are copied (an older checkout has them in git). The 🧒 button's
   kids-added.edn is merged into those lists and removed. Each move is logged."
  []
  (let [moves [["config.edn" config-dir] ["state.edn" data-dir] ["photos.edn" data-dir]
               ["video-codecs.edn" data-dir] ["chrome.log" log-dir] ["chrome.err" log-dir]]
        copies [["kids-channels.txt" data-dir] ["kids-titles.txt" data-dir]]]
    (doseq [[f d] (concat moves copies)
            :let [from (str base-dir "/" f) to (str d "/" f)]
            :when (and (not= (str (fs/absolutize from)) (str (fs/absolutize to)))
                       (fs/exists? from) (not (fs/exists? to)))]
      (if (some #{[f d]} copies) (fs/copy from to) (fs/move from to))
      (println "data:" (if (some #{[f d]} copies) "copied" "moved") from "->" to))
    (let [added (str base-dir "/kids-added.edn")]
      (when (and (fs/exists? added) (not= (str (fs/absolutize base-dir)) (str (fs/absolutize data-dir))))
        (let [m (try (edn/read-string (slurp added)) (catch Exception _ {}))]
          (doseq [[k f] [[:channels "kids-channels.txt"] [:titles "kids-titles.txt"]]
                  :let [to (str data-dir "/" f)
                        have (set (map str/lower-case (read-list to)))
                        new (remove #(have (str/lower-case %)) (sort (get m k)))]
                  :when (seq new)]
            (spit to (str (str/join "\n" (concat (read-list to) new)) "\n"))))
        (fs/delete added)
        (println "data: merged" added "into" data-dir)))))

(migrate-data!)

(def config
  (merge {:port 7700 :cdp-port 9222 :people [] :chrome nil :chrome-flags [] :profile-dir nil}
         (try (edn/read-string (slurp (str config-dir "/config.edn"))) (catch Exception _ {}))))

;; A :people entry is a name, or a map {:name "Chris" :reading? true}
;; (2026-10-16). Reading is offered only to those with :reading?, or to
;; everyone when no one has it.
(def people-names (mapv #(if (map? %) (:name %) %) (:people config)))
(def reading-people (vec (keep #(when (and (map? %) (:reading? %)) (:name %)) (:people config))))
;; :photos? the same way (2026-10-16), but with no one marked no one gets it.
(def photos-people (vec (keep #(when (and (map? %) (:photos? %)) (:name %)) (:people config))))
;; :keep? false / :not-interested? false (2026-10-21) take Keep this / Not
;; interested away from that person; unmarked, everyone has them.
(def no-keep-people (vec (keep #(when (and (map? %) (false? (:keep? %))) (:name %)) (:people config))))
(def no-nope-people (vec (keep #(when (and (map? %) (false? (:not-interested? %))) (:name %)) (:people config))))
;; :fade-min / :fade-reset-min (2026-11-13): that person's picture dims over
;; :fade-min minutes of watching, to black; sound carries on. A break of
;; :fade-reset-min minutes with nothing (dimmable) playing brings it back.
;; :stop-after-min (2026-12-25): after black, that many more minutes of
;; watching, then the video is paused until the break; none = never stopped.
(def fade-people
  (into {} (keep #(when (and (map? %) (:fade-min %))
                    [(str/lower-case (str/replace (:name %) #"[^A-Za-z]" ""))
                     (cond-> {:fade-ms (* 60000 (:fade-min %)) :reset-ms (* 60000 (or (:fade-reset-min %) 45))}
                       (:stop-after-min %) (assoc :stop-ms (* 60000 (:stop-after-min %))))])
                 (:people config))))
;; :child? true (2026-11-14): only a child's name plays children's videos.
(def child-people
  (set (keep #(when (and (map? %) (:child? %)) (str/lower-case (str/replace (:name %) #"[^A-Za-z]" "")))
             (:people config))))
(defn barred? [names user]
  (boolean (some #(= user (str/lower-case (str/replace % #"[^A-Za-z]" ""))) names)))

(def port (parse-long (or (System/getenv "TVREMOTE_PORT") (str (:port config)))))
(def cdp-port (:cdp-port config))

(def chrome-cmd
  "How to start Chrome: the setting, else google-chrome if installed, else the Flatpak."
  (or (:chrome config)
      (if (fs/which "google-chrome") ["google-chrome"] ["flatpak" "run" "com.google.Chrome"])))

(def profile-dir
  "The remote's own Chrome profile (Chrome refuses remote control of the default
   one). The Flatpak can only write under its own folder, so it goes there."
  (or (:profile-dir config)
      (if (= "flatpak" (first chrome-cmd))
        (str home "/.var/app/com.google.Chrome/config/tvremote-profile")
        (str home "/.config/tvremote-chrome-profile"))))

(def runtime-dir
  "The desktop session's runtime folder (/run/user/<uid>), for reaching its
   display and D-Bus from a service."
  (or (System/getenv "XDG_RUNTIME_DIR")
      (str "/run/user/" (str/trim (:out (p/shell {:out :string} "id" "-u"))))))
(def nf "https://www.netflix.com")

;; The last page read, kept on disk so a fresh Chrome (or a restarted server)
;; gets it back.
(def state-file (str data-dir "/state.edn"))

(defn load-state [] (try (read-string (slurp state-file)) (catch Exception _ {})))

(def state-lock (Object.))

(defn update-state!
  "The one way state.edn is changed: (f state), under a lock, written to a
   temporary file and renamed over the old one. Two saves at once used to
   lose one of them, and a save read mid-write by another could wipe the
   whole file (falsifier, 2026-10-11). A file that exists but won't read
   throws here rather than being overwritten with {}."
  [f]
  (locking state-lock
    (let [st  (if (fs/exists? state-file) (read-string (slurp state-file)) {})
          tmp (str state-file ".tmp")]
      (spit tmp (pr-str (f st)))
      (fs/move tmp state-file {:replace-existing true :atomic-move true})
      nil)))

(defn save-reading! [url] (update-state! #(assoc % :reading url)))

;; ---------------------------------------------------------------- CDP

(defn targets
  "Chrome's open targets, or nil when Chrome isn't listening."
  []
  (try
    (let [r (http/get (str "http://127.0.0.1:" cdp-port "/json/list") {:throw false})]
      (when (= 200 (:status r)) (json/parse-string (:body r) true)))
    (catch Exception _ nil)))

(defn chrome-up? [] (some? (targets)))

(defn on-site?
  "Is target t a page actually ON site (by host, e.g. \"netflix.com\")? Not a
   substring test: Google's sign-in page carries youtube.com in its continue=
   parameter, and running script on that page got the sign-in revoked."
  [site t]
  (and (= "page" (:type t))
       (let [h (try (.getHost (java.net.URI. (:url t))) (catch Exception _ nil))]
         (boolean (and h (or (= h site) (str/ends-with? h (str "." site))))))))

(defn site-tab
  "The tab on site, opened (in the background) if there isn't one. Never any
   other page: script must only ever run on Netflix or YouTube themselves."
  [site url]
  (let [find #(first (filter (partial on-site? site) (targets)))]
    (cond
      (not (chrome-up?)) nil ; Start asks for a tab before Chrome exists
      (find) (find)
      ;; missing? look again first, as yt-target does: a loading tab can drop
      ;; out of Chrome's list for a moment, and opening a second Netflix tab
      ;; got Netflix's M7020 "more than one browser or tab" (2026-10-29)
      (do (Thread/sleep 2000) (find)) (find)
      :else (do (http/put (str "http://127.0.0.1:" cdp-port "/json/new?"
                               (java.net.URLEncoder/encode url "UTF-8")) {:throw false})
                (Thread/sleep 1500)
                (find)))))

(defn tv-target
  "The Netflix tab."
  []
  (site-tab "netflix.com" "https://www.netflix.com/browse"))

(defn cdp
  "One CDP call on a fresh connection to target t. Returns the :result map,
   throws on a CDP error. Messages can arrive in fragments, hence buf."
  ([t method] (cdp t method {}))
  ([t method params]
   (let [res (promise)
         buf (StringBuilder.)
         sock (ws/websocket
               {:uri (:webSocketDebuggerUrl t)
                :on-message (fn [_ data last?]
                              (.append buf (str data))
                              (when last?
                                (let [m (json/parse-string (str buf) true)]
                                  (.setLength buf 0)
                                  (when (= 1 (:id m)) (deliver res m)))))
                :on-error (fn [_ e] (deliver res {:error {:message (str e)}}))})]
     (try
       (ws/send! sock (json/generate-string {:id 1 :method method :params params}))
       (let [m (deref res 20000 {:error {:message (str method " timed out")}})]
         (when-let [e (:error m)] (throw (ex-info (:message e) {:cdp e})))
         (:result m))
       (finally (try (ws/close! sock) (catch Exception _)))))))

(def sign-in-hosts
  "Google's sign-in pages. Script run on one once got the TV's sign-in revoked,
   so js refuses them, whichever way a tab got there (a link followed from
   Reading, a redirect), falsifier 2026-10-11."
  #{"accounts.google.com" "accounts.youtube.com"})

(defn sign-in-page?
  "Is tab t on a Google sign-in page right now? Asks Chrome, as t's own :url
   can be from before a redirect."
  [t]
  (let [now (or (first (filter #(= (:id t) (:id %)) (targets))) t)]
    (boolean (some #(on-site? % now) sign-in-hosts))))

(defn js
  "Evaluate expr in tab t (as a user gesture, so play() is allowed) and return
   its value. Never on a Google sign-in page."
  [t expr]
  (when (sign-in-page? t)
    (throw (ex-info "The TV is on Google's sign-in page - the remote leaves it alone" {})))
  (let [r (cdp t "Runtime.evaluate" {:expression expr :returnByValue true
                                     :awaitPromise true :userGesture true})]
    (when-let [ex (:exceptionDetails r)]
      (throw (ex-info (or (get-in ex [:exception :description]) (:text ex)) {})))
    (get-in r [:result :value])))

(def keys-map
  {"space" {:key " " :code "Space" :windowsVirtualKeyCode 32}
   "f"     {:key "f" :code "KeyF" :windowsVirtualKeyCode 70}
   "esc"   {:key "Escape" :code "Escape" :windowsVirtualKeyCode 27}})

(defn press
  "A real (trusted) key press in the tab — what fullscreen needs."
  [t k]
  (let [m (keys-map k)]
    (cdp t "Page.bringToFront")
    (cdp t "Input.dispatchKeyEvent" (assoc m :type "keyDown" :text (when (= 1 (count (:key m))) (:key m))))
    (cdp t "Input.dispatchKeyEvent" (assoc m :type "keyUp"))))

(defn wait-for
  "Poll expr in tab t until truthy or timeout-ms; returns the value or nil."
  [t expr timeout-ms]
  (let [end (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [v (try (js t expr) (catch Exception _ nil))]
        (cond v v
              (> (System/currentTimeMillis) end) nil
              :else (do (Thread/sleep 300) (recur)))))))

;; ---------------------------------------------------------------- Chrome

(defn other-chromes
  "Pids of Chrome browser processes (the Flatpak's /app/extra/chrome or a
   native /opt/google/chrome/chrome, not their helpers: those carry --type=).
   Only asked while the remote's own Chrome is down, so every one found is
   someone else's, e.g. the normal Chrome of whoever uses this computer."
  []
  (->> (str/split-lines (:out (p/shell {:out :string :continue true} "ps" "-u" (System/getenv "USER") "-o" "pid=,args=")))
       (map str/trim)
       (keep #(let [[_ pid args] (re-matches #"(\d+) (.*)" %)]
                (when (and args (re-find #"^(/app/extra/chrome|/opt/google/chrome/chrome) " args)
                           (not (str/includes? args "--type=")))
                  pid)))))

(defn close-other-chromes!
  "SIGTERM is Chrome's orderly shutdown: it saves the session and records a
   clean exit, so no 'Restore pages?' next time. Waits up to 15s for them to go."
  []
  (let [pids (other-chromes)]
    (doseq [pid pids] (p/shell {:continue true} "kill" "-TERM" pid))
    (loop [n 0]
      (when (and (seq (other-chromes)) (< n 30)) (Thread/sleep 500) (recur (inc n))))
    {:ok (empty? (other-chromes)) :closed (count pids)}))

(defn mark-clean-exit!
  "Chrome shows a 'Restore pages?' bubble after an unclean exit (power off,
   logout). It's browser UI, out of the remote's reach, so before each start
   record the last session as a normal exit."
  []
  (let [f (java.io.File. (str profile-dir "/Default/Preferences"))]
    (when (.exists f)
      (try (let [p (json/parse-string (slurp f))]
             (when (not= "Normal" (get-in p ["profile" "exit_type"]))
               (spit f (json/generate-string
                        (-> p (assoc-in ["profile" "exit_type"] "Normal")
                              (assoc-in ["profile" "exited_cleanly"] true))))))
           (catch Exception _ nil)))))

(defn name-profile!
  "Call the remote's Chrome profile \"TV\" (shown on its profile button), so
   nobody takes it for their own browser. Written while Chrome is down, as
   Chrome rewrites these files from memory while it runs."
  []
  (let [ls (java.io.File. (str profile-dir "/Local State"))
        pf (java.io.File. (str profile-dir "/Default/Preferences"))]
    (try (when (.exists ls)
           (spit ls (json/generate-string
                     (-> (json/parse-string (slurp ls))
                         (assoc-in ["profile" "info_cache" "Default" "name"] "TV")
                         (assoc-in ["profile" "info_cache" "Default" "is_using_default_name"] false)))))
         (when (.exists pf)
           (spit pf (json/generate-string (assoc-in (json/parse-string (slurp pf)) ["profile" "name"] "TV"))))
         (catch Exception _ nil))))

(defn launch-chrome! []
  (mark-clean-exit!)
  (name-profile!)
  (apply p/process
         {:out (java.io.File. (str log-dir "/chrome.log"))
          :err (java.io.File. (str log-dir "/chrome.err"))
          :extra-env {"XDG_RUNTIME_DIR" runtime-dir
                      "WAYLAND_DISPLAY" (or (System/getenv "WAYLAND_DISPLAY") "wayland-0")
                      "DISPLAY" (or (System/getenv "DISPLAY") ":0")
                      "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" runtime-dir "/bus")}}
         (concat ["setsid"] chrome-cmd
                 [(str "--user-data-dir=" profile-dir)
                  (str "--remote-debugging-port=" cdp-port)]
                 (:chrome-flags config)
                 ["--no-first-run" "--no-default-browser-check"
                  ;; dark, so it doesn't look like anyone's everyday Chrome
                  "--force-dark-mode"
                  "--hide-crash-restore-bubble"
                  "--autoplay-policy=no-user-gesture-required"
                  "--start-fullscreen"
                  (str nf "/browse")]))
  (loop [n 0]
    (cond (chrome-up?) true
          (> n 40) false
          :else (do (Thread/sleep 500) (recur (inc n))))))

;; ---------------------------------------------------------------- Netflix

;; The playing session's player, via Netflix's own player API (seeking through
;; the <video> element trips Netflix's M7375 error; its API doesn't).
(def player-js
  "(()=>{try{const vp=netflix.appContext.state.playerApp.getAPI().videoPlayer;
   const ids=vp.getAllPlayerSessionIds();
   const sid=ids.find(s=>s.startsWith('watch'))||ids[ids.length-1];
   return sid?vp.getVideoPlayerBySessionId(sid):null}catch(e){return null}})()")

(defn player-do [t body]
  (js t (str "(()=>{const p=" player-js ";const v=document.querySelector('video');" body "})()")))

;; Netflix's title element (shown only while its controls are) holds the
;; show, episode number and episode name as separate parts with no spaces.
(def nf-title-js
  "(()=>{const t=document.querySelector('[data-uia=\"video-title\"]');if(!t)return null;
   return [...t.children].map(c=>c.textContent.trim()).filter(Boolean).join(' · ')
          ||t.innerText.replace(/\\n+/g,' · ')})()")

;; The show and episode from the player's own data, which is there whether or
;; not the controls are showing: the title element above isn't, so an episode
;; Netflix moved on to by itself went unrecorded (falsifier, 2026-10-11).
(def nf-meta-js
  (str "(()=>{try{const p=" player-js ";if(!p)return null;const mid=p.getMovieId();
   const m=netflix.appContext.state.playerApp.getState().videoPlayer.videoMetadata[mid];
   const v=m&&m._metadataObject&&m._metadataObject.video;if(!v||!v.title)return null;
   const r={show:v.title,title:v.title,episode:null};
   (v.seasons||[]).forEach(s=>(s.episodes||[]).forEach(e=>{if(e.id===mid||e.episodeId===mid){
     r.episode='S'+s.seq+' E'+e.seq;r.title=v.title+' · E'+e.seq+(e.title?' · '+e.title:'')}}));
   return r}catch(e){return null}})()"))

(def nf-last-js
  "True when what's playing is a film, or the last episode of the last season:
   after it there's nothing more to watch (2026-10-22, for Recent)."
  (str "(()=>{try{const p=" player-js ";if(!p)return null;const mid=p.getMovieId();
   const m=netflix.appContext.state.playerApp.getState().videoPlayer.videoMetadata[mid];
   const v=m&&m._metadataObject&&m._metadataObject.video;if(!v)return null;
   const ss=v.seasons||[];if(!ss.length)return true;
   const eps=ss[ss.length-1].episodes||[];const e=eps[eps.length-1];
   return !!e&&(e.id===mid||e.episodeId===mid)}catch(e){return null}})()"))

(def nf-error-code-js
  "Inside a player script: the code of the error Netflix's player is stuck on,
   or null. 2026-11-26: M7500 (\"pause_timeout\", a film left paused too long)
   left the player not playing while isPaused() still said false, so status
   said playing and every press did nothing until the page was reloaded."
  "const nfErr=(()=>{try{const e=p&&p.getError&&p.getError();if(!e)return null;
     return (e.display&&e.display.code)||(e.messageIdList||[]).slice(-1)[0]||'error'}catch(x){return null}})();")

(def status-js
  (str "const base={url:location.href,title:" nf-title-js "};
   let ep=null;try{const s=netflix.falcorCache.videos[p.getMovieId()].summary.value;
     if(s.type==='episode')ep='S'+s.season+' E'+s.episode}catch(e){}
   " nf-error-code-js "
   if(p)return Object.assign(base,{episode:ep,playing:!nfErr&&!p.isPaused(),time:p.getCurrentTime(),
     duration:p.getDuration(),volume:p.getVolume()},nfErr?{'nf-error':nfErr}:{});
   if(v)return Object.assign(base,{playing:!v.paused});
   return base;"))

(def picked
  "The title last chosen on the phone — the watch page itself doesn't name the show."
  (atom nil))

(defn toggle [t]
  (player-do t "if(p){p.isPaused()?p.play():p.pause();return true}
                if(v){v.paused?v.play():v.pause();return true}return false"))

(def nf-paused-js (str "(()=>{const p=" player-js ";return p?p.isPaused():null})()"))

(defn nf-error
  "The error code Netflix's player in tab t is stuck on (M7500...), or nil."
  [t]
  (try (player-do t (str nf-error-code-js "return nfErr")) (catch Exception _ nil)))

(def nf-recovered "When nf-recover! last reloaded the Netflix tab, ms." (atom 0))

(defn nf-recover!
  "Reload Netflix tab t, stuck on a player error, and wait (up to ~20s) for its
   player to come back without one. Netflix comes back at its place. At most
   one reload per 20s, so quick presses don't reload it again mid-load. True
   once the player is back."
  [t]
  (when (> (- (System/currentTimeMillis) @nf-recovered) 20000)
    (reset! nf-recovered (System/currentTimeMillis))
    (println "netflix: player error" (nf-error t) "- reloading the tab")
    (cdp t "Page.reload" {})
    (loop [n 0]
      (Thread/sleep 1000)
      (let [ok (try (and (some? (js t nf-paused-js)) (nil? (nf-error t))) (catch Exception _ false))]
        (cond ok true
              (< n 20) (recur (inc n))
              :else false)))))

(defn nf-play!
  "Play Netflix tab t (not toggle: after a reload it may be playing already)."
  [t]
  (player-do t "if(p){if(p.isPaused())p.play();return true}if(v){if(v.paused)v.play();return true}return false"))

(defn seek [t ms]
  (player-do t (str "if(!p)return false;p.seek(Math.max(0,p.getCurrentTime()+(" ms ")));return true")))

(defn volume [t d]
  (player-do t (str "if(p){p.setVolume(Math.min(1,Math.max(0,p.getVolume()+(" d "))));return true}
                     if(v){v.volume=Math.min(1,Math.max(0,v.volume+(" d ")));return true}return false")))

(defn skip [t]
  (js t "(()=>{const b=document.querySelector('[data-uia^=\"player-skip\"],[data-uia*=\"next-episode\"]');
         if(b){b.click();return true}return false})()"))

(defn navigate [t url]
  (cdp t "Page.bringToFront")
  (cdp t "Page.navigate" {:url url}))

;; Titles are links: /watch/<id> on older pages, ?jbv=<id> (the "more info"
;; card) on the 2026 design, where the link itself carries the title in
;; aria-label and the poster as its <img>. Grouping by row (carousel section, or
;; the older .lolomoRow) gives the browse page's rows; a search page has none,
;; so it comes back as one group.
(def scrape-js
  "(()=>{
   const idOf=a=>{const m=(a.getAttribute('href')||'').match(/(?:\\/watch\\/|[?&]jbv=)(\\d+)/);return m?m[1]:null};
   const card=a=>{const id=idOf(a);if(!id)return null;
     const box=a.closest('.title-card,.slider-item,.title-card-container')||a;
     const img=a.querySelector('img')||box.querySelector('img');
     const title=a.getAttribute('aria-label')||(img&&img.alt)||'';
     return title?{id:id,title:title,img:img?img.src:null}:null};
   const grab=root=>{const s=new Set(),out=[];
     root.querySelectorAll('a[href*=\"/watch/\"],a[href*=\"jbv=\"]').forEach(a=>{const c=card(a);
       if(c&&!s.has(c.id)){s.add(c.id);out.push(c)}});return out};
   const rows=[...document.querySelectorAll('[data-uia^=\"carousel-row-section\"],.lolomoRow')];
   if(rows.length)return rows.map(r=>{const h=r.querySelector('h2,.row-header-title');
     return {title:h?h.innerText.trim():'',items:grab(r)}}).filter(r=>r.items.length);
   const all=grab(document);return all.length?[{title:'Results',items:all}]:[]})()")

;; The Shows/Movies pages carry a hidden genre menu: links with ?bc=<page>.
;; Hidden, so textContent, not innerText.
(def genres-js
  "(()=>[...document.querySelectorAll('a[href*=\"/browse/genre/\"][href*=\"bc=\"]')]
     .map(a=>({name:a.textContent.trim(),id:(a.getAttribute('href').match(/genre\\/(\\d+)/)||[])[1]}))
     .filter(g=>g.name&&g.id))()")

(def row-count-js
  "document.querySelectorAll('[data-uia^=\"carousel-row-section\"],.lolomoRow').length")

(defn scroll-all
  "Netflix adds rows as the page is scrolled. Keep going to the bottom until
   three scrolls in a row add nothing (or 40 scrolls)."
  [t]
  (loop [n 0 last -1 still 0]
    (when (and (< n 40) (< still 3))
      (js t "window.scrollTo(0,document.body.scrollHeight)")
      (Thread/sleep 700)
      (let [c (js t row-count-js)]
        (recur (inc n) c (if (= c last) (inc still) 0)))))
  (js t "window.scrollTo(0,0)"))

(def profiles-js
  "(()=>[...document.querySelectorAll('[data-uia^=\"profile-selector+tile\"]')]
     .map((a,i)=>({i:i,name:a.innerText.trim()})).filter(x=>x.name))()")

(def kind-js
  "What the tab is showing, or null while it is still loading."
  "(()=>{if(document.querySelector('[data-uia^=\"profile-selector+tile\"]'))return 'profiles';
   if(location.pathname.startsWith('/login'))return 'login';
   if(document.querySelector('.lolomoRow,[data-uia^=\"carousel-row-section\"],a[href*=\"/watch/\"],a[href*=\"jbv=\"]'))return 'titles';
   return null})()")

(defn browse
  "Read titles off url in the TV tab. Scrolls so the lazy rows render."
  [url]
  (let [t (tv-target)]
    (navigate t url)
    (Thread/sleep 800)
    (case (wait-for t kind-js 15000)
      "profiles" {:kind "profiles" :profiles (js t profiles-js)}
      "login" {:kind "login"}
      "titles" (do (scroll-all t)
                   {:kind "titles" :genres (js t genres-js) :rows (sort-by #(not (str/starts-with? (:title %) "Continue"))
                                         (js t scrape-js))})
      {:kind "nothing" :url (js t "location.href")})))

(defn profile-landed-js
  "True once the Netflix tab has really moved to profile `want`: the tiles
   gone and Netflix's own data naming it. A profile click starts a switch that
   ends in a page load; an action sent before that lands keeps the old profile,
   or (2026-12-04) froze the tab."
  [want]
  (str "(()=>{try{return !document.querySelector('[data-uia^=\"profile-selector+tile\"]')"
       "&&String(netflix.reactContext.models.userInfo.data.name).trim().toLowerCase()==="
       (pr-str (str/lower-case want)) "}catch(e){return false}})()"))

(def ^:dynamic *profile-attempt-ms*
  "How long one profile click gets to land before it is clicked again."
  6000)

(def profile-attempts "Clicks before a profile switch is given up." 3)

(defn switch-nf-profile!
  "The one way the remote changes Netflix profile (2026-12-13), for the
   phone's pick and the remote's own switch alike. Tab t is on Who's
   watching?. Waits for the page to be ready, clicks `want`'s tile, and
   confirms the switch landed (profile-landed-js). A click Netflix ignored
   (one sent while its page was still loading, 2026-12-13) is clicked again,
   up to profile-attempts times. Returns the attempt it landed on. When it
   never lands it throws, so no Netflix action runs on the wrong profile: the
   phone gets the message. History: a fixed 2.5s wait (2026-12-04: tab
   froze), then a wait whose timeout was taken as success (2026-12-02 and
   2026-12-13: Kids kept, E102)."
  [t want]
  (let [same? #(= (str/lower-case want) (str/lower-case (str/trim (str %))))
        tile  #(some (fn [p] (when (same? (:name p)) (:i p))) (js t profiles-js))]
    (wait-for t "document.readyState==='complete'" 10000)
    (loop [n 1]
      (when-let [i (tile)]
        (js t (str "(()=>{const a=[...document.querySelectorAll('[data-uia^=\"profile-selector+tile\"]')][" i "];
               if(a){a.click();return true}return false})()")))
      (cond
        (wait-for t (profile-landed-js want) *profile-attempt-ms*) n
        (< n profile-attempts) (recur (inc n))
        :else (do (println "netflix profile: switch to" want "did not land after" n "clicks")
                  (throw (ex-info (str "Netflix didn't switch to " want "'s profile — press again")
                                  {::profile-failed true})))))))

(defn pick-profile
  "The phone's pick on Who's watching?: profile i, confirmed, then browse."
  [i]
  (let [t    (tv-target)
        want (some #(when (= i (:i %)) (:name %)) (js t profiles-js))]
    (if want
      (switch-nf-profile! t want)
      (Thread/sleep 2500))
    (browse (str nf "/browse"))))

;; Each person's Netflix profile (2026-11-27): :netflix-profile in :people. A
;; Netflix play or browse by someone whose profile isn't the one the tab is on
;; goes through "Who's watching?" first. Before this, the tab kept whatever was
;; picked at the last start, so Chris got the Kids profile's parental-control
;; block (E102).

(def nf-profile-js
  "The profile the Netflix tab is on: {gate:true} on \"Who's watching?\",
   else {gate:false,name}, or null while Netflix hasn't loaded."
  "(()=>{if(document.querySelector('[data-uia^=\"profile-selector+tile\"]'))return {gate:true};
   try{const n=netflix.reactContext.models.userInfo.data.name;return n?{gate:false,name:n}:null}catch(e){return null}})()")

(defn nf-profile-of
  "user's Netflix profile name (:netflix-profile in config), or nil."
  [user]
  (some #(when (and (map? %) (:netflix-profile %)
                    (= user (str/lower-case (str/replace (:name %) #"[^A-Za-z]" ""))))
           (:netflix-profile %))
        (:people config)))

(defn ensure-nf-profile!
  "Before a Netflix action by user: if tab t is on another profile, or on
   \"Who's watching?\", pick user's :netflix-profile there. Nothing for someone
   with none, or when the tab can't say which profile it is on. True when it
   switched."
  [t user]
  (when-let [want (some-> user nf-profile-of)]
    (let [same? #(= (str/lower-case want) (str/lower-case (str/trim (str %))))
          now   (wait-for t nf-profile-js 5000)]
      (when (and now (or (:gate now) (not (same? (:name now)))))
        (when-not (:gate now)
          (navigate t (str nf "/ProfilesGate"))
          (Thread/sleep 800))
        (if-let [i (when (= "profiles" (wait-for t kind-js 15000))
                     (some #(when (same? (:name %)) (:i %)) (js t profiles-js)))]
          (let [n (switch-nf-profile! t want)]
            ;; logged once it has landed, not before the click (2026-12-13:
            ;; the log said switched when Netflix had ignored the click)
            (println "netflix profile:" (or (:name now) "Who's watching?") "->" want "for" user
                     (str "(click " n ")"))
            true)
          (println "netflix profile: no" want "on Who's watching? for" user))))))

;; ---------------------------------------------------------------- YouTube
;; YouTube lives in its own tab of the same Chrome. Unlike Netflix it lets the
;; page drive its player directly: #movie_player has playVideo/seekTo/etc.

(def yt "https://www.youtube.com")

(def service
  "Which service the transport buttons act on: \"nf\" or \"yt\". Set by
   whatever the phone last browsed, played or switched to."
  (atom "nf"))

(def rv-id
  "The reading-video tab's target id: YouTube videos started from a page being
   read play there, so they never move the main YouTube tab or what it
   remembers. Kept in state.edn, so a restarted server still knows the tab."
  (atom nil))

(defn save-rv-id! [id] (reset! rv-id id) (update-state! #(assoc % :rv-id id)))

(defn main-yt?
  "A YouTube tab that isn't the reading-video one."
  [t]
  (and (on-site? "youtube.com" t) (not= (:id t) @rv-id)))

(def yt-id "The main YouTube tab's id, once chosen." (atom nil))

(defn main-yt-of
  "The main YouTube tab among targets ts: the chosen one (yt-target), else the first."
  [ts]
  (let [ys (filter main-yt? ts)]
    (or (first (filter #(= @yt-id (:id %)) ys)) (first ys))))

(defn yt-target
  "The main YouTube tab, opened (in the background) if there isn't one.
   There is meant to be one. When there are more (a leftover tab from
   Chrome's restore, 2026-10-25), the one in use is kept: the last chosen,
   else the one showing what a phone opened, else the first. The others are
   closed: the first in Chrome's list changes, so the place-saving read a
   leftover tab and Chris's 57-minute video stayed saved at 1s."
  []
  (when (chrome-up?)
    (let [ys (filter main-yt? (targets))
          ;; missing? look again first: a tab loading a new video can drop out
          ;; of Chrome's list for a moment, and the 4-a-second volume and watch
          ;; checks caught that and opened new tabs (2026-10-26)
          ys (if (seq ys) ys (do (Thread/sleep 2000) (filter main-yt? (targets))))]
      (if (empty? ys)
        (do (http/put (str "http://127.0.0.1:" cdp-port "/json/new?"
                           (java.net.URLEncoder/encode (str yt "/") "UTF-8")) {:throw false})
            (Thread/sleep 1500)
            (let [t (first (filter main-yt? (targets)))] (reset! yt-id (:id t)) t))
        (let [k    (delay (get-in (load-state) [:opened "yt" :key]))
              pick (or (first (filter #(= @yt-id (:id %)) ys))
                       (when @k (first (filter #(str/includes? (:url %) (str "v=" @k)) ys)))
                       (first ys))]
          (reset! yt-id (:id pick))
          ;; Closing the others was taken out on 2026-10-26: it closed the tab a
          ;; play had just loaded, so the play and the presses after it failed.
          (when (next ys)
            (println "youtube:" (count ys) "YouTube tabs, using" (pr-str (:url pick))))
          pick)))))

(defn rv-target
  "The reading-video tab, or nil when there isn't one."
  []
  (when-let [id @rv-id] (first (filter #(= id (:id %)) (targets)))))

(def yt-shorts-shim
  "On a /shorts/ page #movie_player is a hidden, idle player, and the Short
   plays in a plain <video> (2026-12-09: a Short could not be paused or turned
   down). This makes p a stand-in with the same calls, backed by the biggest
   visible <video>, so every transport body and the status work unchanged."
  "if(!ok&&location.pathname.startsWith('/shorts/')){
     const sv=[...document.querySelectorAll('video')].filter(v=>v.offsetWidth*v.offsetHeight>0)
       .sort((a,b)=>b.offsetWidth*b.offsetHeight-a.offsetWidth*a.offsetHeight)[0];
     if(sv){ok=true;p={getPlayerState:()=>sv.ended?0:(sv.paused?2:1),pauseVideo:()=>sv.pause(),
       playVideo:()=>{sv.play()},seekTo:s=>{sv.currentTime=s},getCurrentTime:()=>sv.currentTime,
       getDuration:()=>sv.duration||0,getVolume:()=>sv.muted?0:sv.volume*100,
       setVolume:x=>{sv.volume=x/100},unMute:()=>{sv.muted=false},
       getVideoData:()=>({title:document.title.replace(/^\\(\\d+\\) /,'').replace(/ - YouTube$/,''),author:''})}}}")

(defn yt-do [t body]
  (js t (str "(()=>{let p=document.getElementById('movie_player');
              let ok=p&&p.getPlayerState&&location.pathname==='/watch';" yt-shorts-shim body "})()")))

(def yt-status-js
  "const base={url:location.href};if(!ok)return base;
   const d=p.getVideoData();
   return Object.assign(base,{title:d.title,picked:d.author,playing:p.getPlayerState()===1,
     time:p.getCurrentTime()*1000,duration:p.getDuration()*1000,volume:p.getVolume()/100,
     ad:!!document.querySelector('.ad-showing')});")

;; State 3 is buffering — straight after a seek — and counts as playing.
(defn yt-toggle [t] (yt-do t "if(!ok)return false;[1,3].includes(p.getPlayerState())?p.pauseVideo():p.playVideo();return true"))
(defn yt-pause [t] (yt-do t "if(ok&&[1,3].includes(p.getPlayerState()))p.pauseVideo();return true"))
(defn yt-seek [t ms] (yt-do t (str "if(!ok)return false;p.seekTo(Math.max(0,p.getCurrentTime()+(" ms ")/1000),true);return true")))
(defn yt-volume [t d]
  (yt-do t (str "if(!ok)return false;p.unMute();p.setVolume(Math.min(100,Math.max(0,p.getVolume()+(" d ")*100)));return true")))
(defn yt-skip [t]
  (js t "(()=>{const b=document.querySelector('.ytp-skip-ad-button,.ytp-ad-skip-button,.ytp-ad-skip-button-modern');
         if(b){b.click();return true}return false})()"))

(defn pause-youtube!
  "Pause every YouTube tab, the main one and the reading-video one."
  []
  (doseq [y (filter (partial on-site? "youtube.com") (targets))] (yt-pause y)))

(defn nf-pause
  "Pause Netflix if it's playing — before YouTube takes the screen."
  []
  (when-let [t (first (filter (partial on-site? "netflix.com") (targets)))]
    (player-do t "if(p&&!p.isPaused())p.pause();return true")))

;; Every video link is /watch?v=<id> (Shorts are /shorts/ and left out). The
;; thumbnail is built from the id, so it doesn't depend on lazy-loaded <img>s;
;; the title is the longest text any link to that id carries.
(def yt-scrape-js
  "(()=>{const m=new Map();
   document.querySelectorAll('a[href*=\"/watch?v=\"]').forEach(a=>{
     const id=(a.getAttribute('href').match(/[?&]v=([\\w-]{11})/)||[])[1];if(!id)return;
     const box=a.closest('ytd-rich-item-renderer,ytd-video-renderer,yt-lockup-view-model,ytd-grid-video-renderer,ytd-compact-video-renderer,ytd-playlist-video-renderer');
     const txt=(a.getAttribute('title')||a.getAttribute('aria-label')||a.textContent||'').trim().replace(/\\s+/g,' ');
     const e=m.get(id)||{id:id,title:'',img:'https://i.ytimg.com/vi/'+id+'/mqdefault.jpg',channel:null};
     if(txt.length>e.title.length&&!/^[\\d:]+$/.test(txt))e.title=txt;
     if(!e.channel&&box){const c=box.querySelector('a[href^=\"/@\"],a[href^=\"/channel/\"]');
       if(c&&c.textContent.trim())e.channel=c.textContent.trim()}
     m.set(id,e)});
   const items=[...m.values()].filter(e=>e.title);
   return items.length?[{title:document.title.replace(/ - YouTube$/,''),items:items}]:[]})()")

(def yt-upnext-js
  "yt-scrape-js on the side list of the playing video only (Up next, 2026-10-21)."
  (-> yt-scrape-js
      (str/replace "document.querySelectorAll('a[href" "document.querySelectorAll('#secondary a[href")
      (str/replace "{title:document.title.replace(/ - YouTube$/,''),items:items}" "{title:'Up next',items:items}")))

(def yt-kind-js
  "(()=>{if(document.querySelector('a[href*=\"/watch?v=\"]'))return 'titles';
   if(document.querySelector('ytd-message-renderer,ytd-background-promo-renderer,a[href*=\"accounts.google.com/ServiceLogin\"]'))return 'empty';
   return null})()")

(defn yt-browse
  "Read the videos off a YouTube page in the YouTube tab. A few scrolls load
   more of the feed — it's endless, so this stops at about a hundred."
  [url]
  (reset! service "yt")
  (let [t (yt-target)]
    (nf-pause)
    (navigate t url)
    (Thread/sleep 1000)
    (case (wait-for t yt-kind-js 15000)
      "titles" (do (dotimes [_ 4]
                     (js t "window.scrollTo(0,document.documentElement.scrollHeight)")
                     (Thread/sleep 900))
                   (js t "window.scrollTo(0,0)")
                   {:kind "titles" :rows (js t yt-scrape-js)})
      "empty" {:kind "nothing" :note "YouTube shows nothing here — signed in on the TV?"}
      {:kind "nothing" :url (js t "location.href")})))

(def yt-count-js "document.querySelectorAll('a[href*=\"/watch?v=\"]').length")

(defn yt-browse-2
  "As yt-browse, but gentler: 2 scrolls, not 4, and each waits until the
   new videos are in (up to 5s) before the next. 2026-10-19: four quick
   scrolls on Subscriptions froze the YouTube tab on this old machine."
  [url]
  (reset! service "yt")
  (let [t (yt-target)]
    (nf-pause)
    (navigate t url)
    (Thread/sleep 1000)
    (case (wait-for t yt-kind-js 15000)
      "titles" (do (dotimes [_ 2]
                     (let [before (js t yt-count-js)]
                       (js t "window.scrollTo(0,document.documentElement.scrollHeight)")
                       (loop [n 0]
                         (Thread/sleep 700)
                         (when (and (< n 7) (<= (or (js t yt-count-js) 0) (or before 0)))
                           (recur (inc n))))
                       (Thread/sleep 500)))
                   (js t "window.scrollTo(0,0)")
                   {:kind "titles" :rows (js t yt-scrape-js)})
      "empty" {:kind "nothing" :note "YouTube shows nothing here — signed in on the TV?"}
      {:kind "nothing" :url (js t "location.href")})))

(defn play-in-tab!
  "Play YouTube video id in tab t, full-screen once it's going."
  [t id]
  (navigate t (str yt "/watch?v=" id))
  (when (wait-for t "(()=>{const p=document.getElementById('movie_player');
                       return location.pathname==='/watch'&&p&&p.getPlayerState&&p.getPlayerState()===1})()" 15000)
    ;; YouTube ignores keys for a moment after playback starts, so check and retry.
    (loop [n 0]
      (when (and (< n 3) (not (js t "!!document.fullscreenElement")))
        (Thread/sleep 1200)
        (press t "f")
        ;; f toggles, and full-screen takes a moment to land: wait for it
        ;; before deciding to press again, or the retry turns it back off.
        (wait-for t "!!document.fullscreenElement" 2500)
        (recur (inc n)))))
  true)

(defn yt-play
  "Play video id in the main YouTube tab."
  [id]
  (reset! service "yt")
  (nf-pause)
  (when-let [r (rv-target)] (yt-pause r))
  (play-in-tab! (yt-target) id))

(defn rv-play
  "Play video id from the page being read, in the reading-video tab (opened
   the first time), leaving the main YouTube tab and its memory alone."
  [id]
  (nf-pause)
  (when-let [m (main-yt-of (targets))] (yt-pause m))
  (reset! service "rv")
  (let [t (or (rv-target)
              (let [r (http/put (str "http://127.0.0.1:" cdp-port "/json/new?"
                                     (java.net.URLEncoder/encode (str yt "/") "UTF-8")) {:throw false})]
                (save-rv-id! (:id (json/parse-string (:body r) true)))
                (Thread/sleep 1500)
                (rv-target)))]
    (play-in-tab! t id)))

;; ---------------------------------------------------------------- Reading
;; A page opened for reading (bigscreen, or a link sent from the phone). The
;; remote only scripts the tab it opened itself, found by its id — never some
;; other page that happens to be in the window.

(def page-id
  "The reading tab's target id. Kept in state.edn, so a restarted server still
   knows the tab even after its address has changed (a post that forwards)."
  (atom nil))

(defn save-page-id! [id]
  (when (not= id @page-id) (reset! page-id id) (update-state! #(assoc % :page-id id))))

(def rl-id
  "The reading-link tab's target id. Kept in state.edn, like rv-id."
  (atom nil))

(defn page-target
  "The reading tab: by remembered id, else the tab showing the last page read,
   which then becomes the reading tab again. Never just any open page: the
   remote would run script on it every 15s, and on a Google sign-in page that
   once got the sign-in revoked (falsifier, 2026-10-11)."
  []
  (let [ts (targets)
        adopt (fn [t] (when t (save-page-id! (:id t)) t))]
    (or (when-let [id @page-id] (first (filter #(= id (:id %)) ts)))
        (when-let [u (:reading (load-state))]
          ;; never the link or video tab: a jump link's address starts with the page's
          (adopt (first (filter #(and (= "page" (:type %)) (not (#{@rv-id @rl-id} (:id %)))
                                      (str/starts-with? (str/replace (:url %) "://www." "://") (str/replace u "://www." "://"))) ts)))))))

(defn open-page
  "Open url as a new tab in front, and make it the reading tab."
  [url]
  (let [r (http/put (str "http://127.0.0.1:" cdp-port "/json/new?"
                         (java.net.URLEncoder/encode url "UTF-8")) {:throw false})
        t (json/parse-string (:body r) true)]
    (pause-youtube!)
    (nf-pause)
    (save-page-id! (:id t))
    (reset! service "page")
    (save-reading! url)
    (http/get (str "http://127.0.0.1:" cdp-port "/json/activate/" (:id t)) {:throw false})
    (some? (:id t))))

(defn page-scroll [t how]
  (js t (case how
          "down" "window.scrollBy({top:innerHeight*0.8,behavior:'smooth'});true"
          "up"   "window.scrollBy({top:-innerHeight*0.8,behavior:'smooth'});true"
          "top"  "window.scrollTo({top:0,behavior:'smooth'});true"
          ;; ✥ Shift (2026-11-19): a small move, so Up and Down then page on from there
          "n"    "window.scrollBy({top:-innerHeight*0.1,behavior:'smooth'});true"
          "s"    "window.scrollBy({top:innerHeight*0.1,behavior:'smooth'});true"
          "w"    "window.scrollBy({left:-innerWidth*0.1,behavior:'smooth'});true"
          "e"    "window.scrollBy({left:innerWidth*0.1,behavior:'smooth'});true")))

;; Embeds (src or a lazy data-src) and plain links, in page order.
(def page-videos-js
  "(()=>{const out=[],seen=new Set();
   const add=(id,title)=>{if(id&&!seen.has(id)){seen.add(id);out.push({id:id,title:title||'Video '+(out.length+1),
     img:'https://i.ytimg.com/vi/'+id+'/mqdefault.jpg'})}};
   document.querySelectorAll('iframe,a[href]').forEach(e=>{
     const u=e.getAttribute('src')||e.getAttribute('data-src')||e.getAttribute('href')||'';
     const m=u.match(/youtube(?:-nocookie)?\\.com\\/(?:embed\\/|watch\\?v=)([\\w-]{11})|youtu\\.be\\/([\\w-]{11})/);
     if(m)add(m[1]||m[2],e.getAttribute('title')||(e.tagName==='A'?e.textContent.trim():''))});
   return out})()")

(def zooms
  "Text size per reading URL. CSS zoom is lost on reload, so it's kept here
   and put back."
  (atom {}))

(defn set-zoom
  "Zoom the reading tab: \"in\", \"out\" or \"reset\". CSS zoom reflows the text
   to the screen width, unlike pinch-style page scaling. Returns the new zoom."
  [t how]
  (let [url (:url t)
        z (get @zooms url 1.0)
        z (case how "in" (min 3.0 (+ z 0.1)) "out" (max 0.5 (- z 0.1)) "reset" 1.0 z)
        z (/ (Math/round (* z 10)) 10.0)]
    (swap! zooms assoc url z)
    (js t (str "document.documentElement.style.zoom='" z "';true"))
    z))

(defn zoom-of [user] (get-in (load-state) [:zoom user] 1.0))

(defn host-of [url] (some->> url (re-find #"//([^/]+)") second))

(defn tenth [z] (/ (Math/round (* z 10)) 10.0))

(defn set-zoom-2
  "Text size for reading, per person. On the page being read (link? false)
   A-/A+ set the reader's base size (state.edn :zoom); on a linked page they set
   an adjustment for that page's site (:zoom-adj {user {host adj}}), so a link
   shows at base + its site's adjustment. \"keep\" just applies it.
   Returns {:zoom applied, :adj the adjustment (links only)}."
  [t how user link?]
  (let [st   (load-state)
        host (host-of (:url t))
        base (get-in st [:zoom user] 1.0)
        adj  (get-in st [:zoom-adj user host] 0.0)
        step (case how "in" 0.1 "out" -0.1 0.0)
        base (if (or link? (= how "keep")) base
                 (if (= how "reset") 1.0 (tenth (min 3.0 (max 0.5 (+ base step))))))
        adj  (if (or (not link?) (= how "keep")) adj
                 (if (= how "reset") 0.0 (tenth (min (- 3.0 base) (max (- 0.5 base) (+ adj step))))))
        z    (tenth (min 3.0 (max 0.5 (+ base (if link? adj 0.0)))))]
    (when (not= how "keep")
      (update-state! #(if link?
                        (assoc-in % [:zoom-adj user host] adj)
                        (assoc-in % [:zoom user] base))))
    (js t (str "document.documentElement.style.zoom='" z "';true"))
    (cond-> {:zoom z} link? (assoc :adj adj))))

(defn page-back
  "Back to the reading tab, pausing whatever video was playing."
  [t]
  (pause-youtube!)
  (reset! service "page")
  (cdp t "Page.bringToFront")
  true)

;; Links from the page being read (2026-10-08), one level for now: a link opens
;; in its own reading-link tab (service "rl"), like a video in the reading-video
;; tab, so the page keeps its place and pressing Reading goes straight back.
;; Each further link reuses that tab.

(def page-links-js
  "(()=>{const out=[],seen=new Set(),here=location.href.split('#')[0];
   document.querySelectorAll('a[href]').forEach(a=>{
     const u=a.href,parts=u.split('#'),jump=parts[0]===here;
     if(!/^https?:/.test(u)||seen.has(u)||u===location.href||(jump&&!parts[1]))return;
     if(/youtube(?:-nocookie)?\\.com\\/(?:embed\\/|watch\\?v=)|youtu\\.be\\//.test(u))return;
     seen.add(u);
     out.push({url:u,jump:jump,text:(a.textContent.trim().replace(/\\s+/g,' ')||a.title||u).slice(0,120)})});
   return out})()")

(def page-links-js-2
  "page-links-js without the site's own furniture: links in a header, nav or
   footer (and quickblog's site-header, page-link and tag links)."
  (str/replace page-links-js "if(!/^https?:/"
               "if(a.closest('header,nav,footer,[role=navigation],.site-header,.site-nav,.page-link,.tag'))return;\n     if(!/^https?:/"))

(def page-links-js-3
  "page-links-js-2, with a link that has no text of its own (an icon-only link
   beside a heading, as GitHub and many doc sites have) labelled by its heading:
   the heading it's in or next to, else the element it jumps to, else its
   aria-label (2026-10-11)."
  (str/replace page-links-js-2 "text:(a.textContent.trim().replace(/\\s+/g,' ')||a.title||u)"
               "text:(a.textContent.trim().replace(/\\s+/g,' ')||(()=>{const H='h1,h2,h3,h4,h5,h6',h=a.closest(H)||(a.parentElement&&a.parentElement.querySelector(H)),t=parts[1]&&(document.getElementById(decodeURIComponent(parts[1]))||document.getElementById('user-content-'+decodeURIComponent(parts[1])));return ((h||t)?(h||t).textContent:'').trim().replace(/\\s+/g,' ')})()||(a.getAttribute('aria-label')||'').replace(/^Permalink:\\s*/,'')||a.title||u)"))

(def page-links-js-4
  "page-links-js-3, then the site's own header links (a blog's Archive, Tags,
   Feed) after the page's, marked :site so the remote can show them under a
   divider. Same-site only and at most 8, so a big site's menus can't flood the
   list (2026-10-13)."
  (str/replace page-links-js-3 "return out})()"
               "let n=0;document.querySelectorAll('header a[href],nav a[href],.site-header a[href],a.page-link[href]').forEach(a=>{
     const u=a.href;if(n>=8||seen.has(u)||u.split('#')[0]===here||a.origin!==location.origin)return;
     const t=(a.textContent.trim().replace(/\\s+/g,' ')||a.title||a.getAttribute('aria-label')||'').slice(0,120);if(!t)return;
     seen.add(u);n++;out.push({url:u,jump:false,site:true,text:t})});
   return out})()"))

(defn save-rl-id! [id] (reset! rl-id id) (update-state! #(assoc % :rl-id id)))

(defn rl-target []
  (when-let [id @rl-id] (first (filter #(= id (:id %)) (targets)))))

(defn rl-open
  "Open url in the reading-link tab. From a linked page it goes one level
   deeper in the same tab (Chrome drops any levels past the one showing, so the
   trail stays one line); from the page it starts a fresh trail in a new tab."
  [url]
  (let [cur (rl-target) deeper? (and cur (= "rl" @service))]
    (pause-youtube!)
    (nf-pause)
    (reset! service "rl")
    (cond
      ;; A jump within the page showing replaces its history entry rather than
      ;; adding one, so it doesn't add a breadcrumb level.
      (and deeper? (= (str/replace (:url cur) #"#.*" "") (str/replace url #"#.*" "")))
      (do (cdp cur "Page.bringToFront")
          (js cur (str "location.replace(" (json/generate-string url) ")"))
          true)

      deeper?
      (do (navigate cur url) true)

      :else
      (let [_  (when cur (http/get (str "http://127.0.0.1:" cdp-port "/json/close/" (:id cur)) {:throw false}))
            r  (http/put (str "http://127.0.0.1:" cdp-port "/json/new?"
                              (java.net.URLEncoder/encode url "UTF-8")) {:throw false})
            id (:id (json/parse-string (:body r) true))]
        (save-rl-id! id)
        (http/get (str "http://127.0.0.1:" cdp-port "/json/activate/" id) {:throw false})
        (some? id)))))

(defn rl-trail
  "The breadcrumbs: the reading-link tab's history as levels 1..n (Chrome's
   own entries, read over the protocol, no script), and which one is showing."
  []
  (when-let [t (rl-target)]
    (let [h  (cdp t "Page.getNavigationHistory")
          es (:entries h)]
      {:levels  (vec (for [e es :when (re-find #"^https?://" (:url e))]
                       {:id (:id e) :title (:title e)}))
       :current (:id (nth es (:currentIndex h) nil))})))

(defn rl-goto
  "Show breadcrumb level entry-id in the reading-link tab."
  [entry-id]
  (when-let [t (rl-target)]
    (pause-youtube!)
    (nf-pause)
    (reset! service "rl")
    (cdp t "Page.bringToFront")
    (when (not= entry-id (:current (rl-trail)))
      (cdp t "Page.navigateToHistoryEntry" {:entryId entry-id}))
    true))

(defn reading-target
  "The tab the reading panel's buttons act on: the link while one is showing, else the page."
  []
  (or (when (= "rl" @service) (rl-target)) (page-target)))

(def page-wide-js "(()=>{const e=document.scrollingElement||document.documentElement;return e.scrollWidth>e.clientWidth+1})()")

(defn page-wide?
  "Whether what the reading panel acts on is wider than the screen, so ✥ Shift's
   ◀ and ▶ can move it (2026-11-19). False when it can't tell."
  []
  (true? (try (some-> (reading-target) (js page-wide-js)) (catch Exception _ nil))))

;; ---------------------------------------------------------------- A page's own video
;; (2026-11-21) A video stored in the page itself, such as a Substack video
;; post, plays in place in the reading tab: service "pv". It shows first in 🎬
;; Videos, plays full screen from the person's place, and the transport buttons
;; act on it. It plays only while "pv" is current (pv-guard!).

(def pv-video-js
  "The page's own video: the biggest <video> on it, or null."
  "(()=>{const vs=[...document.querySelectorAll('video')];
   return vs.sort((a,b)=>(b.offsetWidth*b.offsetHeight)-(a.offsetWidth*a.offsetHeight))[0]||null})()")

(def page-media-js
  "The 🎬 Videos entry for the page's own video, or null when it has none: a
   <video>, or a player not started yet (Substack's has no <video> until its
   play button is pressed)."
  (str "(()=>{const v=" pv-video-js ";
   if(!v&&!document.querySelector('[class*=\"video-player\"]'))return null;
   const m=document.querySelector('meta[property=\"og:image\"]');
   return {id:'here',here:true,title:'This page\\'s video: '+document.title,
     img:(v&&v.poster)||(m&&m.content)||''}})()"))

(defn pv-start-js
  "Script that starts the page's own video (pressing the player's play button
   first if there is no <video> yet), at second `at` unless that is within 30s
   of the end, with sound at volume `vol` (Substack's preview plays muted),
   then full screen. Answers whether it is playing."
  ([at] (pv-start-js at nil))
  ([at vol]
  (str "(async()=>{const find=()=>" pv-video-js ";let v=find();
   if(!v){const b=document.querySelector('button[class*=\"video-player-play\"],[class*=\"video-player\"] button,button[aria-label*=\"play\" i]');
     if(b)b.click();
     for(let i=0;i<32&&!(v=find());i++)await new Promise(r=>setTimeout(r,250))}
   if(!v)return false;"
       (when at (str "const at=" at ";if(!(v.duration>0)||at<v.duration-30)v.currentTime=at;"))
       "v.muted=false;" (when vol (str "v.volume=" vol ";")) "
   try{await v.play()}catch(e){}
   try{if(!document.fullscreenElement)await v.requestFullscreen()}catch(e){}
   return !v.paused})()")))

(defn pv-do [t body]
  (js t (str "(()=>{const v=" pv-video-js ";" body "})()")))

(def pv-status-body
  "const base={url:location.href,title:document.title};if(!v)return base;
   return Object.assign(base,{playing:!v.paused,time:v.currentTime*1000,
     duration:isFinite(v.duration)?v.duration*1000:0,volume:v.muted?0:v.volume});")

(defn pv-act
  "The transport buttons on the page's own video in tab t."
  [t action q]
  (case action
    "toggle" {:ok (pv-do t "if(!v)return false;v.paused?v.play():v.pause();return true")}
    "seek"   {:ok (pv-do t (str "if(!v)return false;v.currentTime=Math.max(0,v.currentTime+(" (parse-long (:ms q)) ")/1000);return true"))}
    "volume" {:ok (pv-do t (str "if(!v)return false;v.muted=false;v.volume=Math.min(1,Math.max(0,v.volume+(" (parse-double (:d q)) ")));return true"))}
    "skip"   {:ok false :error "Nothing to skip on a page's own video"}
    "full"   {:ok (pv-do t "if(!v)return false;return (document.fullscreenElement?document.exitFullscreen():v.requestFullscreen()).then(()=>true,()=>false)")}))

(def pv-pause-body
  "Pauses the page's own video when it plays, and leaves full screen. Since
   2026-11-21 a muted one too: Substack starts a muted preview when the post
   loads, which looked like the remote playing it with no sound."
  "if(v&&!v.paused){v.pause();if(document.fullscreenElement)document.exitFullscreen().catch(()=>{})}return true")

(defn pv-pause!
  "Pause the reading tab's own video, if it is playing."
  []
  (when-let [p (page-target)]
    (try (pv-do p pv-pause-body) (catch Exception _ nil))))

(defn pv-guard!
  "Each tick: the page's own video plays only while \"pv\" is current, so a
   switch anywhere else (by any route) stops it within 3s."
  []
  (when (not= "pv" @service) (pv-pause!)))

(def pv-owner "Who started the page's own video, whose place is saved." (atom nil))

(def page-own-video-js
  "Whether the page has its own video: a <video>, or a player not started yet."
  "!!(document.querySelector('video')||document.querySelector('[class*=\"video-player\"]'))")

(defn page-own-video?
  "Whether the reading page has its own video, for the phone's ▶ Play this
   page's video button (2026-11-21). False when it can't tell."
  []
  (true? (try (some-> (page-target) (js page-own-video-js)) (catch Exception _ nil))))

(defn pv-play!
  "Play the reading tab's own video for user, from their place in it."
  [user]
  (if-let [p (page-target)]
    (do (nf-pause)
        (pause-youtube!)
        (reset! service "pv")
        (reset! pv-owner user)
        (cdp p "Page.bringToFront")
        (if (js p (let [st (load-state)]
                     (pv-start-js (when user (get-in st [:video-place user (:url p) :time-s]))
                                  (when user (get-in st [:volume user])))))
          {:ok true}
          {:ok false :error "The page's video didn't start. Is the TV signed in to the site?"}))
    {:ok false :error "No page open for reading"}))

(defn page-videos
  "The 🎬 Videos list for reading tab p: the page's own video first, if it has
   one, then its YouTube videos."
  [p]
  (let [here (try (js p page-media-js) (catch Exception _ nil))]
    (vec (cond->> (or (js p page-videos-js) []) here (cons here)))))


;; ---------------------------------------------------------------- Status

(defn status
  "Polled by the phone every few seconds, so it only looks: it never opens a
   tab, and says so when the service's tab is off-site (e.g. signing in)."
  []
  (let [ts (targets)
        tab (fn [site] (first (filter (partial on-site? site) ts)))
        svc @service
        pg (page-target)
        add-page #(cond-> % pg (assoc :page {:title (:title pg) :url (:url pg)}))]
    (add-page (cond
      (nil? ts) {:chrome false :others (count (other-chromes))}
      (= "page" svc) {:chrome true :service "page"}
      (= "rv" svc) (if-let [t (first (filter #(= @rv-id (:id %)) ts))]
                     (assoc (yt-do t yt-status-js) :chrome true :service "rv")
                     {:chrome true :service "rv" :away true})
      (= "pv" svc) (if pg
                     (assoc (pv-do pg pv-status-body) :chrome true :service "pv")
                     {:chrome true :service "pv" :away true})
      (= "yt" svc) (if-let [t (main-yt-of ts)]
                     (assoc (yt-do t yt-status-js) :chrome true :service "yt")
                     {:chrome true :service "yt" :away true})
      :else (if-let [t (tab "netflix.com")]
              (let [m  (try (js t nf-meta-js) (catch Exception _ nil))
                    ;; "Who's watching?" showing by itself (after Start, say):
                    ;; its names go to the phone without a press of Home
                    ps (when-not (str/includes? (:url t) "/watch")
                         (try (seq (js t profiles-js)) (catch Exception _ nil)))]
                (cond-> (assoc (player-do t status-js) :chrome true :service "nf" :picked @picked)
                  m  (assoc :title (:title m) :episode (:episode m) :show (:show m))
                  ps (assoc :profiles (vec ps))))
              {:chrome true :service "nf" :away true})))))

;; status, plus a link from Reading — read from Chrome's target list only.
(defn yt-done?
  "A YouTube history entry watched to the end: within 30s or 5% of it, the
   start-over-if-done! rule. Unknown length (saved before 2026-10-22): no."
  [{:keys [time-s dur-s]}]
  (boolean (and time-s dur-s (pos? dur-s)
                (or (>= time-s (- dur-s 30)) (>= time-s (* 0.95 dur-s))))))

(def yt-category-js
  "The playing video's YouTube category (\"Music\", \"News & Politics\", ...)."
  "try{return ok?p.getPlayerResponse().microformat.playerMicroformatRenderer.category:null}catch(e){return null}")

(defn music? [w] (= "Music" (:category w)))

;; Fish videos (2026-11-10): told by their title, since YouTube files them under
;; five different categories. Watched again and again, like songs.
;; Children's videos (2026-11-14). YouTube doesn't mark them anywhere the page
;; shows, so: a channel in kids-channels.txt (in the data folder, data-dir), or a
;; title or channel name with a children's word. A new channel with none of the
;; words gets through until it is added to the file (by hand, or with 🧒).
(def kids-channels-file (str data-dir "/kids-channels.txt"))
(def kids-words #"(?i)nursery|kids|kid's|toddler|baby|babies|lullab|preschool|children|blippi|cocomelon|peppa|bluey|pinkfong|ms rachel|sesame")
;; Netflix children's shows (2026-12-07): a show in kids-titles.txt (in the data
;; folder), matched as whole words in the show's name ("Barbie" catches "Barbie
;; Dolphin Magic"), or a children's word. Netflix's own kids marking isn't
;; read: the player data doesn't carry it reliably.
(def kids-titles-file (str data-dir "/kids-titles.txt"))
;; Both lists are working data, not code (2026-12-07): the 🧒 button writes
;; straight into them, so they live in the data folder, never in git.
(def kids-lists
  "{:channels #{lower-case} :titles [lower-case]}, as the two files hold them."
  (atom {:channels (set (map str/lower-case (read-list kids-channels-file)))
         :titles   (vec (map str/lower-case (read-list kids-titles-file)))}))

(defn kids-title? [s]
  (let [s (str/lower-case (str s))]
    (boolean (some #(re-find (re-pattern (str "\\b" (java.util.regex.Pattern/quote %) "\\b")) s)
                   (:titles @kids-lists)))))
(def kids-block "A children's video paused under an adult's name: {:at ms :title}." (atom nil))
;; Chris, 2026-12-07: the 🧒 press FADES what is on, whatever the name, rather
;; than stopping it: once it is on, Zyra is already watching, and a sudden stop
;; is worse than easing her off. So the item on screen at the press is not
;; paused by kids-tick! for that name; it fades, as Zyra's fade does. New plays
;; of it under another name are refused as usual.
(def kids-fade
  "The 🧒 press: {:user :kind \"title\"|\"channel\" :name lower-case}. Held
   (2026-12-16): it covers whatever that person watches next by itself
   (autoplay, Up next, the next episode), whatever its channel or show, so it
   keeps fading instead of being paused. Before, it covered only the marked
   channel, and an autoplay to another one put the picture back to full
   brightness for 30 minutes. Ended by a deliberate act (end-kids-fade!): a
   play from the phone, a change of person, or the fade's reset time with
   nothing on. Saved in state.edn, so a server restart keeps it."
  (atom (:kids-fade (load-state))))

(defn kids-fade-for?
  "Whether the 🧒 fade covers `user` now. The held fade covers anything they
   watch; `kind` and `name` are kept for the callers' sake."
  [user _kind _name]
  (let [f @kids-fade]
    (boolean (and f (= user (:user f))))))

(defn start-kids-fade!
  "The 🧒 press: hold the children's fade for `user`, saved in state.edn."
  [f]
  (reset! kids-fade f)
  (update-state! #(assoc % :kids-fade f)))

;; The fade's clock and the stop after it (2026-12-25), here so the 🧒 fade's
;; end can clear them; the fade itself is in the "fade" section.
(def fade-clock "{user {:watched ms :last ms}}" (atom {}))
(def fade-shown "The brightness last put on the tabs." (atom 1.0))
(def fade-stopped "Who has been stopped this run (:stop-after-min), for the log." (atom #{}))

(defn stopped?
  "Whether `watched` ms is past black plus the stop time, for fade config cfg."
  [cfg watched]
  (boolean (and (:stop-ms cfg) (>= watched (+ (:fade-ms cfg) (:stop-ms cfg))))))

(defn end-kids-fade!
  "End the held 🧒 fade, saying why in the log. Its clock goes too (for someone
   with no fade of their own), so its stop (:stop-after-min) ends with it."
  [why]
  (when-let [f @kids-fade]
    (println "children: fade for" (:user f) "ended -" why)
    (reset! kids-fade nil)
    (when-not (get fade-people (:user f)) (swap! fade-clock dissoc (:user f)))
    (update-state! #(dissoc % :kids-fade :kids-fade-clock))))

(defn kids? [{:keys [title channel show]}]
  (boolean (or (contains? (:channels @kids-lists) (str/lower-case (str channel)))
               (kids-title? show) (kids-title? title)
               (re-find kids-words (str title " " channel " " show)))))

(defn add-kids!
  "The 🧒 button: what is on now joins the children's lists. YouTube: its
   channel; Netflix: its show. Returns what was added, or nil."
  [kind name]
  (when-not (str/blank? (str name))
    (let [k    ({"channel" :channels "title" :titles} kind)
          f    ({"channel" kids-channels-file "title" kids-titles-file} kind)
          name (str/trim name)
          lc   (str/lower-case name)]
      (when-not (some #{lc} (map str/lower-case (read-list f)))
        (spit f (str name "\n") :append true))
      (swap! kids-lists update k #(if (some #{lc} %) % (conj % lc)))
      name)))

;; Blippi is out: "Blippi Visits an Aquarium" is Blippi, not fish. And only
;; videos over an hour: those are the calm fish tanks; the short ones are busy
;; (people catching fish, cartoons, compilations). Both 2026-11-10.
(defn fish? [w] (let [t (str (:title w))]
                  (boolean (and (re-find #"(?i)fish|aquarium" t) (not (re-find #"(?i)blippi" t))
                                (some-> (:dur-s w) (> 3600))))))

(defn loop-kind
  "What a video is played on from (a person's songs, or fish videos), or nil."
  [w]
  (cond (fish? w) :fish (music? w) :music))

(def music-chain "{:user u :ids [song ids, in history order at the start]}" (atom nil))

(defn start-music-run!
  "A pick from the phone (a play, or a Recent tap) starts a new run from that
   song (2026-12-24): its kind's songs from the history as it stands at the
   pick, the picked one first, then the ones below it, then round from the
   top. Before, the run was only made when a song ended, from the live
   history, where the picked song had moved to the top and the song played
   just before sat second: so the loop went back to it minutes later. A video
   that isn't a song, or isn't in the history yet, clears the run; one is
   made when it ends."
  [user id]
  (let [hist (get-in (load-state) [:history user :yt])
        kind (some #(when (= id (:id %)) (loop-kind %)) hist)
        ids  (when kind (vec (keep #(when (and (= kind (loop-kind %)) (not (:hidden %))) (:id %)) hist)))
        i    (if ids (.indexOf ^java.util.List ids id) -1)]
    (reset! music-chain (when (>= i 0) {:user user :ids (into (subvec ids i) (subvec ids 0 i))}))))

(defn yt-gone-ids
  "The YouTube videos user is done with: ✕'d, or finished (not music, which
   is for hearing again). The one rule for every YouTube list on the phone
   (Home, Subscriptions, Search, Up next, Watch later), since 2026-11-07;
   half-watched ones stay, to carry on from their place."
  [user]
  (into #{} (comp (filter #(or (:hidden %) (and (yt-done? %) (not (loop-kind %))))) (map :id))
        (get-in (load-state) [:history user :yt])))

(defn without-gone
  "A browse reply's rows without the videos in the set gone."
  [reply gone]
  (cond-> reply (:rows reply)
    (update :rows (fn [rs] (mapv (fn [r] (update r :items (fn [is] (vec (remove (comp gone :id) is))))) rs)))))

(defn nf-done?
  "A Netflix history entry with nothing more to watch: a film or a show's last
   episode, within 30s or 5% of its end. Saved before 2026-10-22: no."
  [w]
  (boolean (and (:last? w) (yt-done? w))))

;; Recent's control (2026-12-21), on the phone's Recent line, kept per person
;; and service (state.edn :recent-filter {user {svc value}}). YouTube: Off (no
;; list), Music (YouTube's "Music" category, music?), Other (the rest, entries
;; with no category too); nothing saved = everything, as before. Netflix: Off
;; (no list) or On, the default. Reading has none.
(def recent-filters {"yt" #{"off" "music" "other"} "nf" #{"off" "on"}})

(def recent-filter-defaults {"yt" "all" "nf" "on"})

(defn recent-filter-of
  "user's Recent setting for svc (\"yt\" or \"nf\"): a saved value, else the
   default (\"all\" for YouTube, \"on\" for Netflix). nil for any other svc."
  [user svc]
  (when-let [ok (recent-filters svc)]
    (or (ok (get-in (load-state) [:recent-filter user svc])) (recent-filter-defaults svc))))

(defn shown-history
  "user's history for k (:nf :yt :page) as Recent shows it: without what was
   ✕'d (:hidden) or watched to the end. Those stay in the history, so Up next
   still leaves them out (2026-10-22). Only what the person's Recent setting
   lets through (recent-filter-of, 2026-12-21): nothing when it is Off. Recent
   and resume! both use this, so a tap's index points at the line the phone
   shows."
  [user k]
  (let [f (recent-filter-of user ({:yt "yt" :nf "nf"} k))]
    (if (= f "off")
      ()
      (cond->> (remove :hidden (get-in (load-state) [:history user k]))
        ;; music is for hearing again: a favourite stays (2026-10-23)
        (= k :yt) (remove #(and (yt-done? %) (not (loop-kind %))))
        (= k :nf) (remove nf-done?)
        (= f "music") (filter music?)
        (= f "other") (remove music?)))))

(defn recent
  "user's Recent for the service svc shows under: all of it (up to the
   history's 100) since 2026-10-29; the phone shows 6 at a time with Newer /
   Older buttons."
  [user svc]
  (when-let [k (and user ({"nf" :nf "yt" :yt "page" :page "rv" :page "rl" :page "pv" :page} svc))]
    (vec (for [w (shown-history user k)]
           {:title (or (:title w) (:url w) (:id w))
            :key   (:key w)
            :sub   (case k
                     :nf   (:episode w)
                     :yt   (:channel w)
                     :page (some->> (:url w) (re-find #"//([^/]+)") second))}))))

(defn status-2 [user]
  (let [svc   @service
        trail (when (#{"page" "rl"} svc) (try (rl-trail) (catch Exception _ nil)))]
    (cond-> (if (and (= "rl" svc) (chrome-up?))
              (let [l (rl-target) pg (page-target)]
                (cond-> {:chrome true :service "rl"}
                  l  (assoc :link {:title (:title l) :url (:url l)})
                  pg (assoc :page {:title (:title pg) :url (:url pg)})))
              (status))
      (seq (:levels trail)) (assoc :trail trail)
      user                  (assoc :recent (recent user svc))
      user                  (assoc :recent-filter {"yt" (recent-filter-of user "yt") "nf" (recent-filter-of user "nf")})
      ;; the person's done YouTube videos, so the phone drops them from a list on screen
      user                  (assoc :gone (vec (yt-gone-ids user)))
      (#{"page" "rl"} svc)  (merge (let [b (zoom-of user) l (and (= "rl" svc) (rl-target))]
                                     (if l
                                       (let [a (get-in (load-state) [:zoom-adj user (host-of (:url l))] 0.0)]
                                         {:zoom (tenth (min 3.0 (max 0.5 (+ b a)))) :adj a})
                                       {:zoom b})))
      ;; for ✥ Shift: ◀ and ▶ are greyed out unless the page is wider than the screen
      (#{"page" "rl"} svc)  (assoc :wide (page-wide?))
      ;; for ▶ Play this page's video: shown only when the page has its own video
      (= "page" svc)        (assoc :own-video (page-own-video?))
      ;; for the 🧒 label: what is on is already a children's video (2026-12-16)
      (#{"yt" "nf"} svc)    (as-> m (if (kids? {:title (:title m) :show (:show m)
                                                 :channel (when (= "yt" svc) (:picked m))})
                                      (assoc m :kids-marked true)
                                      m)))))

;; ---------------------------------------------------------------- Watching
;; One current service — "nf", "yt" or "page" — and, for the two players, what
;; was last watched, so switching back finds it loaded and paused.

(defn pause-all []
  (pause-youtube!)
  (nf-pause)
  (pv-pause!))

(defn save-watched! [svc m]
  (update-state! #(assoc-in % [:watched svc] m)))

(def last-saved "What record-watching! last wrote, per service." (atom {}))

(defn record-watching!
  "Save what each player tab is on, so a switch back can load it again.
   Netflix: the /watch/<episode> address (Netflix keeps the position itself).
   YouTube: the video and the second reached — written when the video changes
   or has moved on 15s. Runs every 15s from -main, phone open or not."
  []
  (let [ts (targets)]
    (when-let [n (first (filter (partial on-site? "netflix.com") ts))]
      (when-let [u (re-find #"https://www\.netflix\.com/watch/\d+" (:url n))]
        (let [title (or (try (js n nf-title-js) (catch Exception _ nil)) @picked)
              prev  (:nf @last-saved)]
          (when (or (not= u (:url prev)) (and title (not= title (:title prev))))
            (let [m {:url u :title title}]
              (save-watched! :nf m)
              (swap! last-saved assoc :nf m))))))
    (when-let [y (main-yt-of ts)]
      (when (str/includes? (:url y) "/watch")
        (let [s   (yt-do y yt-status-js)
              id  (second (re-find #"[?&]v=([\w-]{11})" (or (:url s) "")))
              sec (some-> (:time s) (/ 1000) long)
              prev (:yt @last-saved)]
          (when (and id sec (or (not= id (:id prev)) (>= (abs (- sec (:time-s prev 0))) 15)))
            (let [m {:id id :title (:title s) :channel (:picked s) :time-s sec}]
              (save-watched! :yt m)
              (swap! last-saved assoc :yt m))))))))

;; Per person (2026-10-07): each phone says who holds it (`u`, kept in the
;; phone's localStorage), and what each player tab is on is saved for whoever
;; started it — the service's `owner` — under [:watched-by user svc]. With no
;; user (an old phone page) the shared :watched above is used as before.

(def owner
  "Who started what's in each player tab: {\"nf\" \"ann\", \"yt\" \"bob\"}."
  (atom {}))

(def jump-js
  "Put a jump target (the address's #part) a little way down the screen: the
   browser jumps before the text size is applied, which then moves it away, and
   it lines the target up flush with the top edge, where the TV crops it."
  "(()=>{document.documentElement.style.scrollPaddingTop='12vh';
   const h=decodeURIComponent(location.hash.slice(1));if(!h)return false;
   const e=document.getElementById(h)||document.getElementsByName(h)[0];
   if(!e)return false;
   const b=(e.textContent.trim()===''&&e.parentElement)?e.parentElement:e;
   b.scrollIntoView({block:'start'});return true})()")

(defn zoom-when-loaded!
  "Once tab t has loaded, give it the reader's text size (the page's owner),
   then go to its jump target, if it has one."
  [t]
  (Thread/sleep 800)
  (when (wait-for t "document.readyState==='complete'" 15000)
    (set-zoom-2 t "keep" (get @owner "page") (= (:id t) @rl-id))
    (js t jump-js)))

(defn set-owner! [svc user]
  (when (and user (#{"nf" "yt" "page"} svc) (not= user (get @owner svc)))
    (swap! owner assoc svc user)
    (update-state! #(assoc % :owner @owner))))

(defn watched-for
  "What user last watched on svc (:nf or :yt); the shared record until they have one."
  [user svc]
  (let [st (load-state)]
    (or (get-in st [:watched-by user svc]) (get-in st [:watched svc]))))

(defn watched-for-2
  "What user last watched on svc (:nf or :yt), or nil: never someone else's."
  [user svc]
  (get-in (load-state) [:watched-by user svc]))

(defn save-watched-by! [user svc m]
  (update-state! #(if user
                    (assoc-in % [:watched-by user svc] m)
                    (assoc-in % [:watched svc] m))))

(def last-saved-2 "What record-watching-2! last wrote, per [user svc]." (atom {}))

;; History (2026-10-09): everything each person has watched or read, per
;; service, newest first, 100 kept — [:history user :nf|:yt|:page]. One entry
;; per :key: a Netflix show (so the next episode replaces its line), a YouTube
;; video, a page URL. The phone shows the first 10 of the current service.

(defn add-history! [user svc m]
  (when user
    (update-state!
     (fn [st] (assoc-in st [:history user svc]
                        (->> (get-in st [:history user svc])
                             (remove #(= (:key m) (:key %)))
                             (cons m)
                             (take 100)
                             vec))))))

;; Opened (2026-10-10): what each person opened from their phone, per service
;; — {"yt" {:user "ann" :key "<video id>"} ...}, kept in state.edn :opened.
;; Recent and last-watched are written only for what was opened: the 15s check
;; updates its place but never adds something played on the TV directly or by
;; YouTube's autoplay. A nil :key is filled in by the first check (a page's
;; real address, after any redirect). Netflix is keyed by the show's name,
;; the first part of the title Netflix shows while playing, so the next
;; episodes of an opened show still follow but another show played by hand
;; doesn't (2026-10-10).

(def opened (atom {}))

(defn set-opened! [svc user key]
  (when user
    (swap! opened assoc svc {:user user :key key})
    (update-state! #(assoc % :opened @opened))))

(defn claim
  "The person to save svc's current item (key) for, or nil if no phone opened it."
  [svc key]
  (when-let [{:keys [user] k :key} (get @opened svc)]
    (cond (nil? k)     (do (set-opened! svc user key) user)
          (= k key)    user)))

(def page-place-js
  "(()=>{const h=document.documentElement.scrollHeight-innerHeight;
   return {url:location.href,title:document.title,scroll:h>0?scrollY/h:0}})()")

(def nf-meta-missing
  "Whether the log has been told Netflix's player data is missing (once a run)."
  (atom false))

;; The place is saved when it moved this many seconds since the last save.
;; 15 for the tick; a press binds it to 1, so a place reached just before
;; stop is saved at once and the phone's next status already counts it
;; (2026-11-07: a video stopped 22s from its end still showed as unwatched).
(def ^:dynamic *save-step* 15)

(defn record-watching-2!
  "record-watching!, saved for each tab's owner, and with Netflix's second too
   (so two people in the same show each get their own place back)."
  []
  (let [ts (targets)]
    (when-let [n (first (filter (partial on-site? "netflix.com") ts))]
      (when-let [u (re-find #"https://www\.netflix\.com/watch/\d+" (:url n))]
        (let [s     (player-do n status-js)
              meta  (try (js n nf-meta-js) (catch Exception _ nil))
              _     (if meta
                      (reset! nf-meta-missing false)
                      (when (and (:playing s) (compare-and-set! nf-meta-missing false true))
                        (println "Netflix: no player data (nf-meta-js) while playing - has Netflix changed? Episodes Netflix moves on to won't be recorded until it's fixed.")))
              s     (cond-> s meta (assoc :title (:title meta) :episode (or (:episode meta) (:episode s))))
              show  (or (:show meta) (some-> (:title s) (str/split #" · ") first))
              o     (get @opened "nf")
              prev  (get @last-saved-2 [(:user o) :nf])
              ;; the show decides whose it is; with no title showing, the same
              ;; episode as last saved is still the opener's
              user  (cond show (claim "nf" show)
                          (and o (= u (:url prev))) (:user o))
              title (or (:title s) (when (= u (:url prev)) (:title prev)))
              sec   (some-> (:time s) (/ 1000) long)]
          (when (and user
                     (or (not= u (:url prev)) (and title (not= title (:title prev)))
                         (and sec (>= (abs (- sec (:time-s prev 0))) *save-step*))))
            (let [m (cond-> {:url u :title title :time-s sec}
                      ;; length and last-or-film, so Recent can leave out a finished show
                      (some-> (:duration s) pos?) (assoc :dur-s (long (/ (:duration s) 1000))
                                                         :last? (true? (try (js n nf-last-js) (catch Exception _ nil)))))]
              (save-watched-by! user :nf m)
              (add-history! user :nf (assoc m :key (or show (some-> title (str/split #" · ") first) u)
                                              :episode (:episode s)))
              (swap! last-saved-2 assoc [user :nf] m))))))
    (when-let [y (main-yt-of ts)]
      (when (str/includes? (:url y) "/watch")
        (let [s    (yt-do y yt-status-js)
              id   (second (re-find #"[?&]v=([\w-]{11})" (or (:url s) "")))
              user (claim "yt" id)
              sec  (some-> (:time s) (/ 1000) long)
              prev (get @last-saved-2 [user :yt])]
          ;; no title: an unavailable or not-yet-loaded video, never saved over a good entry
          (when (and user id sec (not (str/blank? (:title s))) (or (not= id (:id prev)) (>= (abs (- sec (:time-s prev 0))) *save-step*)))
            (let [m (cond-> {:id id :title (:title s) :channel (:picked s) :time-s sec}
                      ;; its length, so Recent can leave out what was watched to the end
                      (some-> (:duration s) pos?) (assoc :dur-s (long (/ (:duration s) 1000)))
                      ;; YouTube's category: "Music" is kept on Recent and in Up next
                      true (assoc :category (try (yt-do y yt-category-js) (catch Exception _ nil))))]
              (save-watched-by! user :yt m)
              (add-history! user :yt (assoc m :key id))
              (swap! last-saved-2 assoc [user :yt] m))))))
    (when-let [p (page-target)]
      (let [s    (try (js p page-place-js) (catch Exception _ nil))
            user (when s (claim "page" (:url s)))
            prev (get @last-saved-2 [user :page])]
        (when (and user s (re-find #"^https?://" (:url s))
                   (or (not= (:url s) (:url prev)) (not= (:title s) (:title prev))
                       (> (abs (- (:scroll s) (:scroll prev 0))) 0.005)
                       (not= (zoom-of user) (:zoom prev))))
          (when (not= (:url s) (:reading (load-state))) (save-reading! (:url s)))
          (let [m {:key (:url s) :url (:url s) :title (:title s) :scroll (:scroll s)
                   :zoom (zoom-of user)}]
            (add-history! user :page m)
            (swap! last-saved-2 assoc [user :page] m)))))))

(defn record-page-video!
  "The place in the reading tab's own video, while it is current, for whoever
   started it (pv-play!): [:video-place user url] in state.edn, {:time-s :dur-s}.
   Saved when it moved *save-step* seconds, like the players' places."
  []
  (when (= "pv" @service)
    (when-let [user @pv-owner]
      (when-let [p (page-target)]
        (let [s    (pv-do p pv-status-body)
              url  (:url s)
              sec  (some-> (:time s) (/ 1000) long)
              prev (get @last-saved-2 [user :pv])]
          (when (and url sec (or (not= url (:url prev)) (>= (abs (- sec (:time-s prev 0))) *save-step*)))
            (let [m (cond-> {:time-s sec}
                      (some-> (:duration s) pos?) (assoc :dur-s (long (/ (:duration s) 1000))))]
              (update-state! #(assoc-in % [:video-place user url] m))
              (swap! last-saved-2 assoc [user :pv] (assoc m :url url)))))))))

(def nf-pause-js  (str "(()=>{const p=" player-js ";if(p)p.pause();return true})()"))
;; 2 paused, 5 cued, 0 ended: all count as not playing
(def yt-paused-js "(()=>{const p=document.getElementById('movie_player');
  return (p&&p.getPlayerState&&location.pathname==='/watch')?[0,2,5].includes(p.getPlayerState()):null})()")
(def yt-pause-js "(()=>{const p=document.getElementById('movie_player');if(p&&p.pauseVideo)p.pauseVideo();
  if(location.pathname.startsWith('/shorts/'))document.querySelectorAll('video').forEach(v=>v.pause());return true})()")

(defn hold-paused!
  "Wait for the player in tab t and keep it paused. Autoplay can start AFTER a
   first pause, so it has to read paused three checks running (up to ~20s)."
  [t pause-js paused-js]
  (loop [n 0 still 0]
    (when (and (< n 40) (< still 3))
      (Thread/sleep 500)
      (if (true? (try (js t paused-js) (catch Exception _ nil)))
        (recur (inc n) (inc still))
        (do (try (js t pause-js) (catch Exception _ nil))
            (recur (inc n) 0))))))

(defn switch-service!
  "Make svc (\"nf\", \"yt\" or \"page\") the current one: pause everything,
   bring its tab forward, and — for a player tab that is no longer on a watch
   page — load what was last watched there and hold it paused."
  [svc]
  (pause-all)
  (case svc
    "page" (if-let [p (page-target)]
             (do (reset! service "page") (cdp p "Page.bringToFront") {:ok true})
             {:ok false :error "Nothing open for reading — open a link, or ask for a page"})
    "nf"   (let [t (tv-target) w (get-in (load-state) [:watched :nf])]
             (reset! service "nf")
             (cdp t "Page.bringToFront")
             (if (and w (not (str/includes? (:url t) "/watch/")))
               (do (when (:title w) (reset! picked (:title w)))
                   (cdp t "Page.navigate" {:url (:url w)})
                   (hold-paused! t nf-pause-js nf-paused-js)
                   {:ok true :loaded (or (:title w) "the last episode")})
               {:ok true}))
    "yt"   (let [t (yt-target) w (get-in (load-state) [:watched :yt])]
             (reset! service "yt")
             (cdp t "Page.bringToFront")
             (if (and w (not (str/includes? (:url t) "/watch")))
               (do (cdp t "Page.navigate" {:url (str yt "/watch?v=" (:id w) "&t=" (:time-s w 0) "s")})
                   (hold-paused! t yt-pause-js yt-paused-js)
                   {:ok true :loaded (or (:title w) "the last video")})
               {:ok true}))
    {:ok false :error (str "unknown service " svc)}))

(defn load-nf!
  "Load Netflix watch record w in tab t, held paused at its second."
  [t w]
  (reset! picked (:title w))
  (cdp t "Page.navigate" {:url (:url w)})
  (hold-paused! t nf-pause-js nf-paused-js)
  (when-let [ms (some-> (:time-s w) (* 1000))]
    (player-do t (str "if(!p)return false;
      if(Math.abs(p.getCurrentTime()-" ms ")>15000)p.seek(" ms ");return true"))))

;; Back to the start (2026-10-13): a song came back at its last few seconds.
;; A video under 10 minutes always starts again, and so does any video within
;; 30s of its end or past 95% of it; a long one part-way through keeps its
;; place. Decided in the tab, from the player's own duration, so records saved
;; before this work too. Not during an ad (its duration isn't the video's).

(def yt-start-over-js
  "(()=>{const v=document.querySelector('video'),p=document.getElementById('movie_player');
     if(!v||!(v.duration>0)||(p&&p.classList.contains('ad-showing')))return null;
     const d=v.duration,t=v.currentTime;
     if(d<600||d-t<30||t>0.95*d){if(p&&p.seekTo)p.seekTo(0,true);else v.currentTime=0;return true}return false})()")

(defn start-over-if-done!
  "In tab t, send a short or nearly finished video back to 0:00 (waits up to
   ~5s for the player to know its duration)."
  [t]
  (loop [n 0]
    (let [r (try (js t yt-start-over-js) (catch Exception _ nil))]
      (when (and (nil? r) (< n 10))
        (Thread/sleep 500)
        (recur (inc n))))))

;; No chat replay (2026-10-15): a long video with a recorded live stream
;; opens YouTube's "Top chat replay" beside the player, even full screen,
;; shrinking the video and showing strangers' chat to whoever is watching.
;; YouTube's own hide button closes it and the player fills the screen again;
;; a loop presses it within a few seconds of it appearing (watch-yt-chat!).

(def yt-hide-chat-js
  "(()=>{const f=document.querySelector('ytd-watch-flexy');
     if(!f||!f.hasAttribute('live-chat-present-and-expanded'))return false;
     const b=document.querySelector('ytd-live-chat-frame #show-hide-button button');
     if(b){b.click();return true}return false})()")

(defn hide-yt-chat!
  "Close YouTube's chat replay in any YouTube watch tab (the main one or
   Reading's video tab) where it's open. Never opens a tab."
  []
  (doseq [t (filter #(and (on-site? "youtube.com" %) (str/includes? (str (:url %)) "/watch"))
                    (targets))]
    (try (js t yt-hide-chat-js) (catch Exception _ nil))))

(defn load-yt!
  "Load YouTube watch record w in tab t, held paused at its second — or at the
   start, for a short or nearly finished video (start-over-if-done!)."
  [t w]
  ;; short or finished: load from the start (2026-10-29). Loaded at its end
  ;; (&t=170s of 170) YouTube took it as ended, start-over-if-done! moved the
  ;; video back too late, and play then moved on to the next video.
  (cdp t "Page.navigate" {:url (str yt "/watch?v=" (:id w)
                                    (when-not (or (yt-done? w) (some-> (:dur-s w) (< 600)))
                                      (str "&t=" (:time-s w 0) "s")))})
  (hold-paused! t yt-pause-js yt-paused-js)
  (start-over-if-done! t))

(defn play-yt!
  "Play YouTube watch record w in tab t from its place (from the start when
   short or finished), full-screen: a Recent tap (2026-10-29). Not load-yt!'s
   held pause: YouTube kept starting it, the hold kept re-pausing, and 7 of 55
   taps took over 15s (worst 26s); a play takes ~5s."
  [t w]
  (let [from (when-not (or (yt-done? w) (some-> (:dur-s w) (< 600))) (:time-s w))]
    (navigate t (str yt "/watch?v=" (:id w) (when from (str "&t=" from "s"))))
    (when (wait-for t "(()=>{const p=document.getElementById('movie_player');
                         return location.pathname==='/watch'&&p&&p.getPlayerState&&p.getPlayerState()===1})()" 15000)
      (loop [n 0]
        (when (and (< n 3) (not (js t "!!document.fullscreenElement")))
          (Thread/sleep 1200)
          (press t "f")
          (wait-for t "!!document.fullscreenElement" 2500)
          (recur (inc n)))))
    true))

(defn load-page!
  "Show url in the reading tab (opened if there isn't one) at scroll, a
   fraction of the way down, with its text size put back."
  [url scroll]
  (if-let [p (page-target)]
    (do (reset! service "page") (save-reading! url) (navigate p url))
    (open-page url))
  (Thread/sleep 1000)
  (when-let [p (page-target)]
    (when (wait-for p "document.readyState==='complete'" 15000)
      (let [p (or (page-target) p)]
        (set-zoom-2 p "keep" (get @owner "page") false)
        (js p (str "(()=>{const h=document.documentElement.scrollHeight-innerHeight;
                     scrollTo(0," (or scroll 0) "*h);return true})()")))))
  true)

(defn switch-service-2!
  "switch-service! for user: a player tab is reloaded with what USER last
   watched unless it is already on a watch page that user started. The tab's
   previous owner's place is saved first, and user becomes the owner of what
   gets loaded. Netflix is also sent to the saved second. Switching to Reading
   leaves an open page with whoever opened it; with none open, user's latest
   Recent page is reopened as theirs."
  [svc user]
  (if (or (nil? user) (not (#{"nf" "yt"} svc)))
    (do (when (and user (= "page" svc))
          (try (record-watching-2!) (catch Exception _ nil)))
        (let [w (and user (= "page" svc) (nil? (page-target))
                     (first (get-in (load-state) [:history user :page])))]
          (if w
            ;; nothing open for reading: reopen the latest Recent page
            (do (set-owner! "page" user)
                (set-opened! "page" user nil)
                (load-page! (:url w) (:scroll w)) {:ok true :loaded (or (:title w) (:url w))})
            (switch-service! svc))))
    (do
      (try (record-watching-2!) (catch Exception _ nil))
      (pause-all)
      (case svc
        "nf" (let [t (tv-target) w (watched-for-2 user :nf)]
               (reset! service "nf")
               (cdp t "Page.bringToFront")
               (if (and w (not (and (str/includes? (:url t) "/watch/") (= user (get @owner "nf")))))
                 (do (set-owner! "nf" user)
                     (set-opened! "nf" user nil)
                     (load-nf! t w)
                     {:ok true :loaded (or (:title w) "the last episode")})
                 {:ok true}))
        "yt" (let [t (yt-target) w (watched-for-2 user :yt)]
               (reset! service "yt")
               (cdp t "Page.bringToFront")
               (if (and w (not (and (str/includes? (:url t) "/watch") (= user (get @owner "yt")))))
                 (do (set-owner! "yt" user)
                     (set-opened! "yt" user (:id w))
                     (load-yt! t w)
                     {:ok true :loaded (or (:title w) "the last video")})
                 {:ok true}))))))

(defn resume!
  "Load entry i of user's recent svc (\"nf\", \"yt\" or \"page\"): a show
   paused at its place, a YouTube video playing from its place, a page at its
   scroll position."
  [svc user i k]
  ;; by key when the phone sends one (2026-10-29): an index into a list that
  ;; changed since the phone drew it (a song finished, a ✕) loaded the wrong song
  (if-let [w (and user (or (when (seq k) (first (filter #(= k (:key %)) (get-in (load-state) [:history user (keyword svc)]))))
                           (nth (vec (shown-history user (keyword svc))) i nil)))]
    (do (try (record-watching-2!) (catch Exception _ nil))
        (pause-all)
        (set-owner! svc user)
        (set-opened! svc user (when (= "yt" svc) (:id w)))
        (when (= "yt" svc) (start-music-run! user (:id w)))
        (case svc
          "nf"   (let [t (tv-target)]
                   (reset! service "nf") (cdp t "Page.bringToFront") (load-nf! t w))
          "yt"   (let [t (yt-target)]
                   ;; plays at once since 2026-10-29 (was loaded paused, slow)
                   (reset! service "yt") (cdp t "Page.bringToFront") (play-yt! t w))
          "page" (do (when (:zoom w)
                       ;; the page's own size becomes the reader's base again
                       (update-state! #(assoc-in % [:zoom user] (:zoom w))))
                     (load-page! (:url w) (:scroll w))))
        {:ok true :loaded (or (:title w) "it")})
    {:ok false :error "That's no longer in the list"}))

(defn forget!
  "Hide the entry keyed k from user's recent svc (the phone's ✕, 2026-10-12;
   hidden rather than removed since 2026-10-22, so Up next still knows it).
   Watching it again brings it back.
   Only the list changes: nothing on the TV stops, and Netflix's and YouTube's
   own histories are left alone. If it's the item they opened, it stops being
   theirs too, or the 15s check would put it straight back."
  [svc user k]
  (if (and user k (#{"nf" "yt" "page"} svc))
    (do (when (= {:user user :key k} (get @opened svc))
          (swap! opened dissoc svc))
        (update-state! (fn [st] (-> st
                                    ;; hidden, not removed: Up next still leaves it out (2026-10-22)
                                    (update-in [:history user (keyword svc)]
                                               #(mapv (fn [w] (cond-> w (= k (:key w)) (assoc :hidden true))) %))
                                    (assoc :opened @opened))))
        {:ok true})
    {:ok false :error "Nothing to remove"}))

;; ---------------------------------------------------------------- Tabs
;; The tabs on the TV, for switching. Listing them reads Chrome's target list
;; only — no script runs on any of them.

(defn user-tabs []
  (for [t (targets)
        :when (and (= "page" (:type t)) (re-find #"^https?://" (:url t)))]
    {:id (:id t) :title (:title t) :url (:url t)
     :kind (cond (on-site? "netflix.com" t) "nf" (= (:id t) @rv-id) "rv"
                 (on-site? "youtube.com" t) "yt" :else "page")
     :reading (= (:id t) @page-id)}))

(defn switch-tab
  "Bring tab id to the front. Netflix/YouTube become the current service; any
   other page becomes the reading tab. Whatever was playing pauses."
  [id]
  (when-let [t (first (filter #(= id (:id %)) (targets)))]
    (cond (= (:id t) @rv-id)
          (do (pause-all) (reset! service "rv")
              (= 200 (:status (http/get (str "http://127.0.0.1:" cdp-port "/json/activate/" id) {:throw false}))))
          (on-site? "netflix.com" t) (:ok (switch-service! "nf"))
          (on-site? "youtube.com" t) (:ok (switch-service! "yt"))
          :else (do (pause-all)
                    (save-page-id! id) (reset! service "page") (save-reading! (:url t))
                    (= 200 (:status (http/get (str "http://127.0.0.1:" cdp-port "/json/activate/" id) {:throw false})))))))

(defn switch-tab-2
  "switch-tab, with a Netflix or YouTube tab switched to for user."
  [id user]
  (when-let [t (first (filter #(= id (:id %)) (targets)))]
    (cond (= (:id t) @rv-id) (switch-tab id)
          (= (:id t) @rl-id)
          (do (pause-all) (reset! service "rl")
              (= 200 (:status (http/get (str "http://127.0.0.1:" cdp-port "/json/activate/" id) {:throw false}))))
          (on-site? "netflix.com" t) (:ok (switch-service-2! "nf" user))
          (on-site? "youtube.com" t) (:ok (switch-service-2! "yt" user))
          :else (switch-tab id))))

(defn open-standard-tabs!
  "After a Chrome start: Netflix (the start page) in front, with YouTube and the
   last page read behind it."
  []
  (yt-target)
  (when-let [u (:reading (load-state))]
    (let [r (http/put (str "http://127.0.0.1:" cdp-port "/json/new?"
                           (java.net.URLEncoder/encode u "UTF-8")) {:throw false})]
      (save-page-id! (:id (json/parse-string (:body r) true)))
      ;; the reader's text size; in the background so Start isn't held up
      (future (some-> (page-target) zoom-when-loaded!))))
  (when-let [n (first (filter (partial on-site? "netflix.com") (targets)))]
    (http/get (str "http://127.0.0.1:" cdp-port "/json/activate/" (:id n)) {:throw false})))

(defn close-tab [id]
  (when (= id @page-id) (save-page-id! nil))
  (when (= id @rv-id) (save-rv-id! nil))
  (= 200 (:status (http/get (str "http://127.0.0.1:" cdp-port "/json/close/" id) {:throw false}))))

;; ---------------------------------------------------------------- HTTP

(def page (delay (slurp (str base-dir "/tvremote.html"))))

(defn reply [m] {:status 200 :headers {"Content-Type" "application/json"} :body (json/generate-string m)})

(defn query [req]
  (into {} (for [kv (str/split (or (:query-string req) "") #"&")
                 :let [[k v] (str/split kv #"=" 2)] :when (seq k)]
             [(keyword k) (java.net.URLDecoder/decode (or v "") "UTF-8")])))

(def display-power-js
  "gdbus args to read/set Mutter's display power (0 on, 3 off)."
  ["gdbus" "call" "--session" "--dest" "org.gnome.Mutter.DisplayConfig"
   "--object-path" "/org/gnome/Mutter/DisplayConfig" "--method"])

(defn gnome-call [& args]
  (try (:out (apply p/shell {:out :string :err :string :continue true
                             :extra-env {"DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" runtime-dir "/bus")}}
                    args))
       (catch Exception _ nil)))

(defn display-power! [mode]
  (apply gnome-call (concat display-power-js ["org.freedesktop.DBus.Properties.Set"
                                              "org.gnome.Mutter.DisplayConfig" "PowerSaveMode"
                                              (str "<" mode ">")])))

(defn hdmi-sink-id
  "The HDMI sound output's id, or nil while there is none."
  []
  (try (some->> (:out (p/shell {:out :string :err :string :continue true
                                :extra-env {"XDG_RUNTIME_DIR" runtime-dir}}
                               "pactl" "list" "short" "sinks"))
                str/split-lines
                (some #(when (str/includes? % "hdmi") (first (str/split % #"\t")))))
       (catch Exception _ nil)))

(defn display-off? []
  (some-> (apply gnome-call (concat display-power-js ["org.freedesktop.DBus.Properties.Get"
                                                     "org.gnome.Mutter.DisplayConfig" "PowerSaveMode"]))
          (str/includes? "<3>")))

(defn screensaver! [on?]
  (gnome-call "gdbus" "call" "--session" "--dest" "org.gnome.ScreenSaver"
              "--object-path" "/org/gnome/ScreenSaver" "--method" "org.gnome.ScreenSaver.SetActive"
              (str on?)))

(defn wake-screen!
  "Un-blank the TV: the display's power on (Mutter PowerSaveMode 0). Not the
   screensaver's SetActive false alone: after that GNOME powered the display
   off again ~20s later (the blue screen soon after a press, 2026-10-26).
   Coming back from the remote's own blank, the HDMI sound output can stay
   gone (sound on the laptop's speakers, 2026-10-27): then the screensaver
   is run on and off once, which brings it back, and the power is set on
   again, which holds (tested 2026-10-27 and 2026-11-06)."
  []
  (when (some-> (gnome-call "gdbus" "call" "--session" "--dest" "org.gnome.ScreenSaver"
                            "--object-path" "/org/gnome/ScreenSaver" "--method" "org.gnome.ScreenSaver.GetActive")
                (str/includes? "true"))
    (screensaver! false))
  (when (display-off?)
    (display-power! 0)
    (when-not (some (fn [_] (Thread/sleep 500) (hdmi-sink-id)) (range 4))
      (println "screen: woke without HDMI sound, running the screensaver once to bring it back")
      (screensaver! true)
      (Thread/sleep 6000)
      (screensaver! false)
      (Thread/sleep 3000)
      (display-power! 0)
      (println "screen: HDMI sound" (if (hdmi-sink-id) "back" "STILL MISSING")))))

(defn yt-act
  "The transport buttons on YouTube tab t."
  [t action q]
  (case action
    "toggle" {:ok (yt-toggle t)}
    "seek"   {:ok (yt-seek t (parse-long (:ms q)))}
    "volume" {:ok (yt-volume t (parse-double (:d q)))}
    "skip"   (if (yt-skip t) {:ok true} {:ok false :error "No ad to skip"})
    "full"   (do (press t "f") {:ok true})))

(defn nf-mark
  "A Netflix browse or play makes Netflix the current service again, and
   pauses YouTube so the two don't play over each other."
  [action]
  (when (#{"play" "browse" "shows" "movies" "genre" "search" "profile" "home"} action)
    (when (#{"yt" "rv"} @service) (pause-youtube!))
    (reset! service "nf")))

(defn user-of
  "Who the phone says holds it (?u=, from its localStorage), or nil."
  [q]
  (re-matches #"[a-z]{1,20}" (or (:u q) "")))

;; ---------------------------------------------------------------- input lock
;; Optional (config :input-lock true): the phone can lock the TV computer's own
;; keyboards, mice and touchpads, so a child's presses there do nothing.
;; inputlock.py holds the devices while it runs; ending it unlocks. The power
;; button is set to do nothing while locked (it used to suspend the machine).

(def input-lock? (boolean (:input-lock config)))
(def unlock-word (str/lower-case (or (:unlock-word config) "tvremote")))
(def lock-proc (atom nil))
(def lock-error (atom nil))

(defn locked? [] (boolean (some-> @lock-proc :proc .isAlive)))

(defn power-button
  "The power button's action (GNOME), or set it to action."
  ([] (try (str/replace (str/trim (:out (p/shell {:out :string :err :string}
                                                  "gsettings" "get" "org.gnome.settings-daemon.plugins.power"
                                                  "power-button-action"))) "'" "")
           (catch Exception _ nil)))
  ([action] (try (p/shell {:out :string :err :string} "gsettings" "set"
                          "org.gnome.settings-daemon.plugins.power" "power-button-action" action)
                 (catch Exception _ nil))))

(defn- lock-ended!
  "The lock is off: remember that, and give the power button back."
  []
  (update-state! #(dissoc % :input-locked))
  (when-let [was (:power-button-was (load-state))]
    (power-button was)
    (update-state! #(dissoc % :power-button-was))))

(defn lock-input! []
  (when (and input-lock? (not (locked?)))
    (reset! lock-error nil)
    (let [pr (p/process {:out :string :err :string}
                        "python3" (str base-dir "/inputlock.py") unlock-word)]
      (reset! lock-proc pr)
      (when-not (:power-button-was (load-state))
        (when-let [was (power-button)]
          (when (not= was "nothing")
            (update-state! #(assoc % :power-button-was was)))))
      (power-button "nothing")
      (update-state! #(assoc % :input-locked true))
      ;; it ends by itself when the word is typed, or fails without permission
      (future (let [r @pr]
                (when (identical? pr @lock-proc)
                  (reset! lock-proc nil)
                  (when (not= 0 (:exit r))
                    (reset! lock-error (str/trim (str (:err r))))
                    (println "input lock:" @lock-error))
                  (lock-ended!))))
      (Thread/sleep 500)
      (if (locked?) {:ok true} {:ok false :error (or @lock-error "The lock didn't start")}))))

(defn unlock-input! []
  (when-let [pr @lock-proc]
    (reset! lock-proc nil)
    (p/destroy pr))
  (lock-ended!)
  {:ok true})

(defn input-lock-status []
  (when input-lock? {:locked (locked?) :error @lock-error}))

;; ---------------------------------------------------------------- used at the TV
;; Whether someone used the TV computer's own keyboard or mouse (2026-10-13),
;; so the phone can tell a video picked at the TV from YouTube's autoplay.
;; inputwatch.py only listens (no grab) and prints a line per use; it runs
;; whenever the lock is available (:input-lock), since it needs the same
;; 'input' group. last-press is the latest phone press (handler-8).

(def last-touch "When the keyboard or mouse was last used, ms, or nil." (atom nil))
(def last-press "When a phone last pressed something, ms, or nil." (atom nil))

(defn watch-input!
  "Run inputwatch.py for good, restarting it 30s after it ends."
  []
  (future
    (loop []
      (try (let [pr (p/process {:err :string} "python3" (str base-dir "/inputwatch.py"))]
             (doseq [_ (line-seq (io/reader (:out pr)))]
               (reset! last-touch (System/currentTimeMillis)))
             (let [r @pr] (println "input watch ended:" (:exit r) (str/trim (str (:err r))))))
           (catch Exception e (println "input watch:" (ex-message e))))
      (Thread/sleep 30000)
      (recur))))

;; Still watching? (2026-10-15): after a while with nobody touching anything,
;; Netflix pauses with "Are you still watching?" and a Continue watching
;; button. The tick presses it the first time; the next time, with no phone
;; press or TV keyboard/mouse use since, it is left up and the phone shows it
;; with a Continue button instead. So a show never stops on the first, but
;; also never plays all night to an empty room. The button is found by its
;; text (or Netflix's data-uia); the log says what it was each time.

(def nf-still-js
  "(press=>{const b=document.querySelector('[data-uia=\"interrupt-autoplay-continue\"]')
     ||[...document.querySelectorAll('button')].find(e=>e.offsetParent&&/^\\s*continue (watching|playing)/i.test(e.innerText));
   if(!b)return null;const r={text:b.innerText,uia:b.getAttribute('data-uia')};
   if(press)b.click();return r})(%s)")

(def nf-still
  "Netflix's Still watching? pause: :up while it waits for a phone, :auto-at
   when the tick last pressed Continue itself, ms."
  (atom {}))

(defn nf-watch-tab []
  (first (filter #(and (on-site? "netflix.com" %) (str/includes? (str (:url %)) "/watch"))
                 (targets))))

(defn nf-continue!
  "Press Netflix's Continue watching (the phone's button)."
  []
  (if-let [seen (some-> (nf-watch-tab) (js (format nf-still-js "true")))]
    (do (swap! nf-still assoc :up false) {:ok true :pressed (:text seen)})
    {:ok false :error "Netflix isn't asking now"}))

(defn nf-still-watching!
  "For the tick: deal with Netflix's Still watching? pause, if it's up."
  []
  (let [n    (nf-watch-tab)
        seen (when n (js n (format nf-still-js "false")))
        {:keys [auto-at up]} @nf-still
        since (max (or @last-press 0) (or @last-touch 0))]
    (cond
      (not seen) (when up (swap! nf-still assoc :up false))
      (or (nil? auto-at) (> since auto-at))
      (do (js n (format nf-still-js "true"))
          (swap! nf-still assoc :up false :auto-at (System/currentTimeMillis))
          (println "Netflix still watching?: pressed" (pr-str seen) "itself"))
      (not up)
      (do (swap! nf-still assoc :up true)
          (println "Netflix still watching?: second time with nobody about, left for a phone" (pr-str seen))))))

(def nf-dialog-js
  "Netflix's front pop-up with buttons, if any: %s is nil to read it, or a
   button's index to press it."
  "(press=>{const vis=e=>e&&e.getClientRects().length>0;
   const ds=[...document.querySelectorAll('[role=dialog],[role=alertdialog],[data-uia*=interrupt],[data-uia*=modal],[data-uia*=prompt]')]
     .filter(d=>vis(d)&&d.querySelector('button'));
   const d=ds[ds.length-1];if(!d)return null;
   const bs=[...d.querySelectorAll('button')].filter(b=>vis(b)&&(b.innerText||'').trim()).slice(0,4);
   if(press!==null){const b=bs[press];if(!b)return false;b.click();return true}
   if(!bs.length)return null;
   return {text:(d.innerText||'').trim().replace(/\\s+/g,' ').slice(0,160),uia:d.getAttribute('data-uia'),
           buttons:bs.map(b=>b.innerText.trim().slice(0,40))}})(%s)")

(def nf-dialog
  "Netflix's pop-up the phone shows (2026-10-18): {:id tab :text :buttons}, or
   nil. Still watching? has its own handling; this is for the others, like
   the 'continue with Landman?' that needed the TV's mouse on 2026-10-17."
  (atom nil))

(defn nf-dialog-tick!
  "For the tick: notice a Netflix pop-up, log it once, offer it to the phones."
  []
  (let [t (when (and (= "nf" @service) (not (:up @nf-still)))
            (first (filter #(and (= "page" (:type %)) (on-site? "netflix.com" %)) (targets))))
        d (when t (js t (format nf-dialog-js "null")))]
    (if d
      (do (when (not= (:text d) (:text @nf-dialog))
            (println "Netflix asks:" (pr-str d)))
          (reset! nf-dialog (assoc d :id (:id t))))
      (reset! nf-dialog nil))))

(defn nf-dialog-press!
  "A phone pressed button i of Netflix's pop-up."
  [i]
  (if-let [t (some->> (:id @nf-dialog) (#(first (filter (fn [x] (= % (:id x))) (targets)))))]
    (let [ok (js t (format nf-dialog-js (str (long i))))]
      (println "Netflix asks: pressed" i (get-in @nf-dialog [:buttons i]))
      (reset! nf-dialog nil)
      (if ok {:ok true} {:ok false :error "That button has gone"}))
    {:ok false :error "Netflix isn't asking anything now"}))

(def yt-endscreen-js
  "The title YouTube's end screen offers (Up next, Cancel / Play now), or null.
   It usually counts down and plays; on 2026-10-27 it sat waiting for a click."
  "(()=>{const o=document.querySelector('.ytp-autonav-endscreen-countdown-overlay');
   if(!o||getComputedStyle(o).display==='none')return null;
   const b=document.querySelector('.ytp-autonav-endscreen-upnext-play-button');
   if(!b||!b.offsetParent)return null;
   return (document.querySelector('.ytp-autonav-endscreen-upnext-title')||{}).innerText||'Up next'})()")

(defn yt-endscreen!
  "Press the end screen's Play now (b \"play\") or Cancel."
  [b]
  (let [sel (if (= b "play") ".ytp-autonav-endscreen-upnext-play-button" ".ytp-autonav-endscreen-upnext-cancel-button")]
    (if-let [t (yt-target)]
      {:ok (true? (js t (str "(()=>{const b=document.querySelector('" sel "');if(!b)return false;b.click();return true})()")))}
      {:ok false :error "No YouTube tab"})))

(defn local-status
  "For /status: :touched-ago (ms since the keyboard or mouse was used, when
   that was after the last phone press); :by-itself when YouTube or Netflix
   has moved off what a phone opened; :keepable when what's playing there is
   no phone's (Keep this); :nf-still when Netflix's Still watching? waits for
   a phone."
  [st]
  (let [t @last-touch now (System/currentTimeMillis)
        id (some->> (:url st) (re-find #"[?&]v=([\w-]{11})") second)
        k  (get-in @opened ["yt" :key])]
    (cond-> {}
      (:up @nf-still) (assoc :nf-still true)
      @nf-dialog (assoc :nf-dialog (dissoc @nf-dialog :id))
      (and t (or (nil? @last-press) (> t @last-press))) (assoc :touched-ago (- now t))
      (and (= "yt" (:service st)) id k (not= id k)) (assoc :by-itself true)
      (and (= "yt" (:service st)) id (not= id k))   (assoc :keepable true)
      ;; a children's video paused under an adult's name, in the last 15s
      (some-> @kids-block :at (> (- now 15000))) (assoc :kids-blocked (:title @kids-block))
      ;; YouTube's end screen waiting for a click (2026-10-27)
      (and (= "yt" (:service st)) (not (:playing st)))
      (as-> m (if-let [u (try (some-> (yt-target) (js yt-endscreen-js)) (catch Exception _ nil))]
                (assoc m :yt-upnext u) m))
      (and (= "nf" (:service st)) (:show st)
           (not= (:show st) (get-in @opened ["nf" :key]))) (assoc :keepable true)
      (and (= "nf" (:service st)) (:show st) (get-in @opened ["nf" :key])
           (not= (:show st) (get-in @opened ["nf" :key]))) (assoc :by-itself true))))

(defn shut-down!
  "Power the media machine off (the phone's Shut it down, 2026-10-15; its
   power button does nothing). A second's wait lets the answer reach the
   phone first. Allowed without a password: the service runs in the logged-in
   user's manager, and logind's CanPowerOff says yes there."
  []
  (println "shutting down, from a phone")
  (future (Thread/sleep 1000)
          (try (p/shell "systemctl" "poweroff")
               (catch Exception e (println "shut down:" (ex-message e)))))
  {:ok true})

(defn keep!
  "Make what's playing on svc (\"yt\" or \"nf\") user's, as if they had opened
   it from the phone (Keep this, 2026-10-14): it goes into their Recent and
   its place is saved from now on. For something that came on by itself or
   was picked at the TV, which otherwise only a search could reach. Netflix is
   kept by show, like a phone-opened show, so its next episodes follow."
  [svc user]
  (let [[t js-s] (case svc
                   "yt" [(yt-target) yt-status-js]
                   "nf" [(first (filter (partial on-site? "netflix.com") (targets))) nil]
                   nil)
        k (case svc
            "yt" (some->> (some-> t (yt-do js-s) :url) (re-find #"[?&]v=([\w-]{11})") second)
            "nf" (when (and t (str/includes? (:url t) "/watch"))
                   (:show (try (js t nf-meta-js) (catch Exception _ nil))))
            nil)]
    (if (and user k)
      (do (set-owner! svc user)
          (set-opened! svc user k)
          (record-watching-2!)
          {:ok true :kept (or (:title (first (get-in (load-state) [:history user (keyword svc)]))) k)})
      {:ok false :error "Nothing playing to keep"})))

;; Next and Not interested (2026-10-21): beside Keep this, for a YouTube video
;; no phone opened. Press Next a few times, then Keep this. Not interested is
;; for kids' videos: it tells YouTube (the shared account, so the whole house).

(def yt-next-js
  "YouTube's own next button: the video it would autoplay."
  "if(!ok)return false;const b=document.querySelector('.ytp-next-button');
   if(b&&b.href){b.click();return true}p.nextVideo();return true")

(def yt-nope-js
  "Dislike the playing video, press Don't recommend channel on a video of the
   same channel in the side list (the playing one has no such menu). Returns
   what was done; yt-nope! then goes to Home. Not the side list or YouTube's
   next button: next to a kids' video both are all kids' videos (2026-10-21:
   Next gave three more Ms Rachel, the side list ten more kids' channels)."
  "(async()=>{const sl=ms=>new Promise(r=>setTimeout(r,ms));
   const p=document.getElementById('movie_player');
   if(!(p&&p.getPlayerState&&location.pathname==='/watch'))return {ok:false};
   const own=document.querySelector('ytd-watch-metadata ytd-channel-name a');
   const name=own&&own.innerText.trim();
   const d=document.querySelector('dislike-button-view-model button');
   let disliked=false;
   if(d){if(d.getAttribute('aria-pressed')!=='true')d.click();disliked=true}
   let channel=false;
   const tile=name&&[...document.querySelectorAll('#secondary yt-lockup-view-model')]
     .find(t=>t.innerText.includes(name));
   const mb=tile&&tile.querySelector('button[aria-label*=\"More actions\"]');
   if(mb){mb.click();
     for(let i=0;i<15&&!channel;i++){await sl(200);
       const it=[...document.querySelectorAll('yt-list-item-view-model, ytd-menu-service-item-renderer')]
         .find(e=>e.offsetParent&&e.innerText.trim()===\"Don't recommend channel\");
       if(it){it.click();channel=true}}
     if(!channel)document.body.click()}
   return {ok:true,channel:name,disliked,blocked:channel}})()")

(def yt-home-top-js
  "Click a random one of YouTube Home's first 24 videos, skipping channel %s and
   the video ids %s (both JSON). Random, not the top one: the top of Home is
   music mixes and barely changes between presses, so the top tile cycled a
   few videos and never reached the geopolitics further down (2026-10-21).
   Returns {:id :title}, or null while Home hasn't drawn."
  "(()=>{const name=%s,seen=%s;
   const ts=[...document.querySelectorAll('ytd-rich-item-renderer yt-lockup-view-model')].slice(0,24)
     .map(r=>({r,a:r.querySelector('a[href*=\"/watch?v=\"]')})).filter(x=>x.a)
     .map(x=>Object.assign(x,{id:(x.a.getAttribute('href').match(/v=([\\w-]{11})/)||[])[1]}));
   if(!ts.length)return null;
   const ok=ts.filter(x=>!(name&&x.r.innerText.includes(name))&&!seen.includes(x.id));
   const pick=(ok.length?ok:ts)[Math.floor(Math.random()*(ok.length?ok:ts).length)];
   pick.a.click();return {id:pick.id,title:(pick.r.querySelector('h3')||pick.a).innerText.trim()}})()")

;; Videos Not interested has played or dismissed, so a press never offers one
;; again; forgotten after 6 hours.
(def yt-offered (atom {}))

(defn yt-offered-ids []
  (let [cut (- (System/currentTimeMillis) (* 6 3600 1000))]
    (keys (swap! yt-offered #(into {} (filter (fn [[_ t]] (> t cut))) %)))))

(defn yt-next! []
  (if-let [t (yt-target)]
    {:ok (boolean (yt-do t yt-next-js))}
    {:ok false :error "No YouTube tab"}))

(defn yt-nope! []
  (if-let [t (yt-target)]
    (let [r (js t yt-nope-js)]
      (if-not (:ok r)
        {:ok false :error "YouTube isn't playing a video"}
        ;; then YouTube's top Home suggestion, which the cleaned history now steers
        (let [now-id (some->> (:url t) (re-find #"[?&]v=([\w-]{11})") second)]
            (when now-id (swap! yt-offered assoc now-id (System/currentTimeMillis)))
            (js t (str "location.href='" yt "/'"))
            (Thread/sleep 1500)
            (let [top (wait-for t (format yt-home-top-js (json/generate-string (:channel r))
                                          (json/generate-string (vec (yt-offered-ids)))) 12000)
                  _ (when-let [id (:id top)] (swap! yt-offered assoc id (System/currentTimeMillis)))
                  r (assoc r :next (:title top))]
              (println "yt not interested:" (pr-str r))
              r))))
    {:ok false :error "No YouTube tab"}))

(def repo-url "https://github.com/chrismurrph/tvremote")

(defn share-html
  "The page the TV shows for Share: two QR codes for a phone's camera. One is
   this TV's remote (addr, as the pressing phone saw it), with the names it
   knows; the other is the project on GitHub, for someone's own TV."
  [addr]
  (let [ppl (seq people-names)
        esc #(str/escape (str %) {\< "&lt;" \> "&gt;" \& "&amp;" \' "&#39;" \" "&quot;"})]
    (str "<!doctype html><html><head><meta charset=utf-8><title>Share the TV remote</title>
<script src='https://cdnjs.cloudflare.com/ajax/libs/qrcodejs/1.0.0/qrcode.min.js'></script>
<style>body{margin:0;height:100vh;display:flex;flex-direction:column;align-items:center;justify-content:center;
background:#141414;color:#eee;font:24px/1.35 system-ui,sans-serif;text-align:center}
.row{display:flex;gap:90px;align-items:flex-start}.col{width:440px}
h1{font-size:40px;font-weight:600;margin:0 0 26px}h2{font-size:32px;margin:0 0 6px}
.qr{display:inline-block;background:#fff;padding:18px;border-radius:14px;margin:14px 0}
small{display:block;color:#999;font-size:20px}footer{color:#999;font-size:20px;margin-top:22px}</style></head>
<body><h1>📱 Scan with your phone's camera</h1><div class=row>
<div class=col><h2>Use this TV's remote</h2><small>On this home's Wi-Fi only</small>
<div class=qr id=lan></div><div>http://" addr "/</div>"
         (when ppl
           (str "<small>Names on this TV: " (esc (str/join ", " ppl))
                ". Not there? Ask whoever set the TV up to add your name.</small>"))
         "</div>
<div class=col><h2>Get it for your own TV</h2><small>Free, on GitHub</small>
<div class=qr id=gh></div><div>" (str/replace repo-url "https://" "") "</div>
<small>Needs a spare computer plugged into the TV.</small></div></div>
<footer>This goes away in 2 minutes.</footer>
<script>new QRCode(document.getElementById('lan'),{text:'http://" addr "/',width:300,height:300});
new QRCode(document.getElementById('gh'),{text:'" repo-url "',width:300,height:300})</script>
</body></html>")))

(def share-id (atom nil))

(defn share-off!
  "Take the QR code down (only if it is still tab id, when given) and bring
   back what was showing."
  ([] (share-off! @share-id))
  ([id]
   (when (and id (= id @share-id))
     (close-tab id)
     (reset! share-id nil)
     (some-> (case @service "nf" (tv-target) "yt" (yt-target) "page" (page-target)
                   "rl" (rl-target) nil)
             (cdp "Page.bringToFront")))
   {:ok true}))

(defn share!
  "Put the QR code for addr (host:port, from the phone) in front on the TV for
   two minutes, then close it and bring back what was showing."
  [addr]
  (if-not (re-matches #"[\w.\-]+(:\d+)?" (or addr ""))
    {:ok false :error "Bad address"}
    (let [r  (http/put (str "http://127.0.0.1:" cdp-port "/json/new?"
                            (java.net.URLEncoder/encode (str "http://127.0.0.1:" port "/share?a=" addr) "UTF-8"))
                       {:throw false})
          id (:id (json/parse-string (:body r) true))]
      (some-> @share-id close-tab)
      (reset! share-id id)
      (future (Thread/sleep 120000) (share-off! id))
      {:ok (boolean id)})))

(def awake-proc "The gnome-session-inhibit holding the screen on, or nil." (atom nil))

(defn keep-awake! [on?]
  (let [pr @awake-proc alive (and pr (.isAlive (:proc pr)))]
    (cond
      (and on? (not alive))
      (do (reset! awake-proc
                  (p/process {:out :discard :err :discard
                              :extra-env {"XDG_RUNTIME_DIR" runtime-dir
                                          "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" runtime-dir "/bus")}}
                             "gnome-session-inhibit" "--inhibit" "idle" "--reason" "tvremote: watching"
                             "sleep" "infinity"))
          (println "keep-awake: on"))
      (and (not on?) alive)
      ;; destroy-tree takes the process record: given (:proc pr) it threw a
      ;; message-less NullPointerException every 3s and never let go (fixed 2026-10-26)
      (do (reset! awake-proc nil) (p/destroy-tree pr) (println "keep-awake: off")))))

(defn act [action q]
  (wake-screen!)
  ;; before GNOME's re-blank 15s after a wake with no real input (2026-10-22)
  (try (keep-awake! true) (catch Exception _ nil))
  (if (and (not (chrome-up?)) (not (#{"start" "close-all" "input-lock" "recent-filter"} action)))
    {:ok false :error "Chrome isn't running — press Start"}
    ;; looked up only when used: finding it opens a Netflix tab if there's none
    (let [t (delay (tv-target))]
      (nf-mark action)
      ;; the presser's own Netflix profile first (2026-11-27)
      (when (or (#{"play" "browse" "shows" "movies" "genre" "search" "home"} action)
                (and (= "switch" action) (= "nf" (:to q)))
                (and (= "resume" action) (= "nf" (:svc q))))
        (try (ensure-nf-profile! @t (user-of q))
             (catch Exception e
               ;; a switch that didn't land stops the action: the phone says so
               (if (::profile-failed (ex-data e))
                 (throw e)
                 (println "netflix profile:" (ex-message e))))))
      (case action
        ("toggle" "seek" "volume" "skip" "full")
        (cond
          (#{"page" "rl"} @service) {:ok false :error "Reading is current — switch to Netflix or YouTube for a video"}
          (= "yt" @service) (yt-act (yt-target) action q)
          (= "rv" @service) (if-let [r (rv-target)]
                              (yt-act r action q)
                              {:ok false :error "The reading video's tab is gone — play it again from the page"})
          (= "pv" @service) (if-let [p (page-target)]
                              (pv-act p action q)
                              {:ok false :error "The page is gone — open it again"})
          :else
          (case action
            ;; a player stuck on an error (M7500) ignores presses: reload it first
            "toggle"  (if (nf-error @t)
                        {:ok (boolean (and (nf-recover! @t) (nf-play! @t)))}
                        {:ok (toggle @t)})
            "seek"    (do (when (nf-error @t) (nf-recover! @t))
                          {:ok (seek @t (parse-long (:ms q)))})
            "volume"  {:ok (volume @t (parse-double (:d q)))}
            "skip"    (if (skip @t) {:ok true} {:ok false :error "Nothing to skip right now"})
            "full"    (do (press @t "f") {:ok true})))
        "close-all"  (if (chrome-up?)
                       {:ok false :error "Only while the remote's Chrome is closed"}
                       (close-other-chromes!))
        "switch"     (let [r (switch-service-2! (:to q) (user-of q))]
                       ;; nothing of theirs to resume: the phone reads the titles instead
                       (cond-> r (and (:ok r) (not (:loaded r)) (#{"nf" "yt"} (:to q))
                                      (nil? (watched-for-2 (user-of q) (keyword (:to q)))))
                         (assoc :fresh true)))
        "page-video" (if (= "here" (:id q))
                       (pv-play! (user-of q))
                       {:ok (rv-play (re-find #"[\w-]{11}" (:id q)))})
        "open"       (do (set-owner! "page" (user-of q))
                         ;; bigscreen sends no user: the page is the current reader's
                         (set-opened! "page" (or (user-of q) (get @owner "page")) nil)
                         (let [ok (open-page (:url q))]
                           (when ok (some-> (page-target) zoom-when-loaded!))
                           {:ok ok}))
        "resume"     (resume! (:svc q) (user-of q) (parse-long (:i q)) (:k q))
        "forget"     (forget! (:svc q) (user-of q) (:key q))
        "recent-filter" (if (and (user-of q) ((get recent-filters (:svc q) #{}) (:v q)))
                          (do (update-state! #(assoc-in % [:recent-filter (user-of q) (:svc q)] (:v q)))
                              {:ok true :recent-filter (:v q)})
                          {:ok false :error (if (= "nf" (:svc q))
                                              "Netflix's Recent is Off or On"
                                              "YouTube's Recent is Off, Music or Other")})
        "keep"       (if (barred? no-keep-people (user-of q))
                       {:ok false :error "Keep this is turned off for you"}
                       (keep! (:svc q) (user-of q)))
        "yt-next"    (yt-next!)
        "yt-endscreen" (yt-endscreen! (:b q))
        "yt-nope"    (if (barred? no-nope-people (user-of q))
                       {:ok false :error "Not interested is turned off for you"}
                       (yt-nope!))
        "shutdown"   (shut-down!)
        "nf-continue" (nf-continue!)
        "tabs"       {:ok true :tabs (user-tabs)}
        "share"      (share! (:host q))
        "share-off"  (share-off!)
        "input-lock" (cond (not input-lock?) {:ok false :error "The lock is off in config.edn (:input-lock)"}
                           (= "1" (:on q)) (lock-input!)
                           :else (unlock-input!))
        "tab"        {:ok (boolean (switch-tab-2 (:id q) (user-of q)))}
        "tab-close"  {:ok (close-tab (:id q))}
        "page-scroll" (if-let [p (reading-target)] {:ok (page-scroll p (:how q))} {:ok false :error "No page open for reading"})
        "page-videos" (if-let [p (page-target)] {:ok true :videos (page-videos p)} {:ok false :error "No page open for reading"})
        ;; ignoreCache so a just-republished page really is fetched again;
        ;; Chrome keeps the scroll position across a reload.
        ;; Chrome's own restore puts back the pixel offset before the text size
        ;; is reapplied, which lands higher up the page; the place is kept as a
        ;; fraction of the way down instead, and put back after the size.
        "page-reload" (if-let [p (reading-target)]
                          (let [frac (or (:scroll (js p page-place-js)) 0)]
                            (cdp p "Page.reload" {:ignoreCache true})
                            (Thread/sleep 500)
                            (when (wait-for p "document.readyState==='complete'" 15000)
                              (set-zoom-2 p "keep" (get @owner "page") (= (:id p) @rl-id))
                              (Thread/sleep 300)
                              (js p (str "(()=>{const h=document.documentElement.scrollHeight-innerHeight;
                                          scrollTo(0," frac "*h);return true})()")))
                            {:ok true})
                          {:ok false :error "No page open for reading"})
        "page-zoom"  (if-let [p (reading-target)] (assoc (set-zoom-2 p (:how q) (or (user-of q) (get @owner "page")) (= (:id p) @rl-id)) :ok true) {:ok false :error "No page open for reading"})
        "page-links" (if-let [p (reading-target)] {:ok true :links (js p page-links-js-4)} {:ok false :error "No page open for reading"})
        "page-link"  (do (set-owner! "page" (user-of q))
                         (let [ok (rl-open (:url q))]
                           (when ok (some-> (rl-target) zoom-when-loaded!))
                           {:ok ok}))
        "crumb"      (let [ok (boolean (rl-goto (parse-long (:id q))))]
                       (when ok (some-> (rl-target) zoom-when-loaded!))
                       {:ok ok})
        "page-back"  (if-let [p (page-target)] {:ok (page-back p)} {:ok false :error "No page open for reading"})
        "yt-home"    (assoc (without-gone (yt-browse-2 (str yt "/")) (yt-gone-ids (user-of q))) :ok true)
        "yt-subs"    (assoc (without-gone (yt-browse-2 (str yt "/feed/subscriptions")) (yt-gone-ids (user-of q))) :ok true)
        "yt-history" (assoc (yt-browse-2 (str yt "/feed/history")) :ok true)
        ;; newest first: YouTube adds each save at the bottom (2026-10-25)
        "yt-later"   (-> (yt-browse-2 (str yt "/playlist?list=WL"))
                         ;; and only the 10 newest: the top one is nearly always the one wanted;
                         ;; leaving out what this person finished or ✕'d (YouTube never
                         ;; takes a watched video off Watch later, 2026-11-07)
                         (update :rows (fn [rs]
                                         (let [gone (yt-gone-ids (user-of q))]
                                           (mapv #(update % :items (fn [is] (vec (take 10 (remove (comp gone :id) (reverse is)))))) rs))))
                         (assoc :ok true))
        ;; the TV's right-hand list, read without leaving the video
        "yt-upnext"  (let [t (yt-target)
                           rows (when (and t (str/includes? (:url t) "/watch")) (js t yt-upnext-js))
                           now-id (some->> t :url (re-find #"[?&]v=([\w-]{11})") second)
                           ;; and what this person is done with (the one rule, 2026-11-07;
                           ;; it used to leave out half-watched videos too)
                           seen (conj (yt-gone-ids (user-of q)) now-id)
                           rows (mapv (fn [r] (update r :items (fn [is] (vec (remove #(seen (:id %)) is))))) rows)]
                       (if (seq rows) {:ok true :kind "titles" :rows rows}
                           {:ok false :error "Nothing playing on YouTube, so no Up next list"}))
        "yt-search"  (assoc (without-gone (yt-browse-2 (str yt "/results?search_query=" (java.net.URLEncoder/encode (:q q) "UTF-8")))
                                          (yt-gone-ids (user-of q))) :ok true)
        "yt-play"    (if (and (not (child-people (user-of q))) (seq child-people)
                              (kids? {:title (:t q)}) (not (fish? {:title (:t q) :dur-s 99999})))
                       {:ok false :error (str "Children's videos play under " (str/join " or " (map str/capitalize child-people)) "'s name")}
                       (do (try (record-watching-2!) (catch Exception _ nil))
                         (set-owner! "yt" (user-of q))
                         (set-opened! "yt" (user-of q) (re-find #"[\w-]{11}" (:id q)))
                         (start-music-run! (user-of q) (re-find #"[\w-]{11}" (:id q)))
                         {:ok (yt-play (re-find #"[\w-]{11}" (:id q)))}))
        ;; Never alongside another Chrome: one window on the TV, and the other
        ;; one closed means it has stopped playing (Chris, 2026-10-07).
        "start"   (cond
                    (chrome-up?) {:ok true :note "already running"}
                    ;; Pressing Start (or bigscreen) means "take over the TV": another
                    ;; Chrome there is closed first, not left blocking (2026-10-10).
                    (and (seq (other-chromes)) (not (:ok (close-other-chromes!))))
                    {:ok false :error "Couldn't close the other Chrome"}
                    :else
                    (let [ok (launch-chrome!)]
                      ;; Netflix is in front after a start, so it's current
                      (when ok (Thread/sleep 1500) (open-standard-tabs!) (reset! service "nf"))
                      {:ok ok}))
        "home"    (do (navigate @t (str nf "/browse")) {:ok true})
        "play"    (if (and (seq child-people) (not (child-people (user-of q))) (kids? {:title (:t q) :show (:t q)}))
                    {:ok false :error (str "Children's videos play under " (str/join " or " (map str/capitalize child-people)) "'s name")}
                    (do (try (record-watching-2!) (catch Exception _ nil))
                        (set-owner! "nf" (user-of q))
                        (set-opened! "nf" (user-of q) nil)
                        (reset! picked (:t q))
                        (navigate @t (str nf "/watch/" (re-find #"\d+" (:id q)))) {:ok true}))
        "browse"  (assoc (browse (str nf "/browse")) :ok true)
        "shows"   (assoc (browse (str nf "/browse/genre/83")) :ok true)
        "movies"  (assoc (browse (str nf "/browse/genre/34399")) :ok true)
        "genre"   (assoc (browse (str nf "/browse/genre/" (re-find #"\d+" (:id q)))) :ok true)
        "search"  (assoc (browse (str nf "/search?q=" (java.net.URLEncoder/encode (:q q) "UTF-8"))) :ok true)
        "profile" (assoc (pick-profile (parse-long (:i q))) :ok true)
        {:ok false :error (str "unknown action " action)}))))

(defn ensure-fullscreen!
  "Put the TV's Chrome window back to full screen if it has dropped out:
   leaving a video's full screen can leave the window normal, and there's no
   keyboard at the TV to press F11 (Chris, 2026-10-11)."
  []
  (when-let [t (first (filter #(= "page" (:type %)) (targets)))]
    (let [w (cdp t "Browser.getWindowForTarget")]
      (when-not (= "fullscreen" (get-in w [:bounds :windowState]))
        (cdp t "Browser.setWindowBounds" {:windowId (:windowId w) :bounds {:windowState "fullscreen"}})))))

(defn time-over-min
  "For a person with their own fade and :stop-after-min who has been stopped:
   the minutes until the break brings their TV back. Else nil."
  [u]
  (when-let [cfg (get fade-people u)]
    (let [{:keys [watched last]} (get @fade-clock u)
          left (- (:reset-ms cfg) (- (System/currentTimeMillis) (or last 0)))]
      (when (and watched (stopped? cfg watched) (pos? left))
        (max 1 (long (Math/ceil (/ left 60000.0))))))))

(defn time-over-refusal
  "A phone play or toggle by someone whose TV time is over: refused, saying
   when it comes back. Else nil."
  [action q]
  (when (#{"play" "yt-play" "resume" "toggle" "page-video"} action)
    (when-let [u (user-of q)]
      (when-let [n (time-over-min u)]
        {:ok false :error (str (str/capitalize u) "'s TV time is over — back in " n " min")}))))

(defn handler [req]
  (let [uri (:uri req)]
    (try
      (cond
        (= uri "/") {:status 200 :headers {"Content-Type" "text/html; charset=utf-8"} :body @page}
        (= uri "/status") (reply (cond-> (status-2 (user-of (query req))) @share-id (assoc :sharing true) input-lock? (assoc :lock (input-lock-status)) input-lock? (as-> st (merge st (local-status st)))))
        (str/starts-with? uri "/act/")
        (let [action (subs uri 5)
              r      (or (time-over-refusal action (query req))
                         (act action (query req)))]
          ;; a deliberate pick that went through ends the held 🧒 fade
          ;; (2026-12-16); an autoplay doesn't, and nor does a refused play
          (when (and (:ok r) (#{"play" "yt-play" "resume" "switch" "page-video"} action))
            (end-kids-fade! (str "a phone " action)))
          ;; after every press, so the window never stays out of full screen
          (when-not (= "close-all" action)
            (future (try (ensure-fullscreen!) (catch Exception _ nil))))
          (reply r))
        :else {:status 404 :body "not found"})
      (catch Exception e
        (reply {:ok false :error (or (ex-message e) (str e))})))))

(defn adopt-front-tab!
  "A restarted server has forgotten what the TV shows (service starts as
   \"nf\"), so take it from the front tab: Chrome lists the most recently
   active tab first."
  []
  (when-let [t (first (filter #(and (= "page" (:type %)) (re-find #"^https?://" (:url %))) (targets)))]
    (cond (= (:id t) @rv-id) (reset! service "rv")
          (= (:id t) @rl-id) (reset! service "rl")
          (on-site? "netflix.com" t) (reset! service "nf")
          (on-site? "youtube.com" t) (reset! service "yt")
          (= (:id t) @page-id) (reset! service "page"))))

(defn handler-2
  "handler, logging every button press to the journal: who, from which phone
   (its address), what, how long, and the error if it failed. /status (polled every 3s) is not logged."
  [req]
  (if-not (str/starts-with? (:uri req) "/act/")
    (handler req)
    (let [t0   (System/currentTimeMillis)
          q    (query req)
          res  (handler req)
          ms   (- (System/currentTimeMillis) t0)
          out  (try (json/parse-string (:body res) true) (catch Exception _ nil))
          args (for [[k v] (dissoc q :u)] (str (name k) "=" (subs v 0 (min 80 (count v)))))]
      (println (str/join " " (concat [(or (:u q) "-") (str "@" (:remote-addr req)) (subs (:uri req) 5)] args
                                     [(str ms "ms") (if (:ok out) "ok" (str "FAILED: " (:error out)))])))
      (flush)
      res)))

(defn handler-3
  "handler-2, plus /config: the names the phone offers (the :people setting),
   who gets Reading (empty: everyone) and who gets Photos (empty: no one)."
  [req]
  (if (= "/config" (:uri req))
    (reply {:people people-names :reading reading-people :photos photos-people
            :no-keep no-keep-people :no-nope no-nope-people
            :children (mapv str/capitalize child-people)})
    (handler-2 req)))

(def home-screen-files
  "What a phone fetches to put the remote on its home screen: name and icons."
  {"/manifest.json"        ["manifest.json" "application/manifest+json"]
   "/icon-192.png"         ["icons/icon-192.png" "image/png"]
   "/icon-512.png"         ["icons/icon-512.png" "image/png"]
   "/apple-touch-icon.png" ["icons/icon-180.png" "image/png"]})

(defn handler-4
  "handler-3, plus the home-screen files."
  [req]
  (if-let [[f ct] (home-screen-files (:uri req))]
    {:status 200 :headers {"Content-Type" ct "Cache-Control" "max-age=86400"}
     :body (io/file base-dir f)}
    (handler-3 req)))

(defn handler-5
  "handler-4, plus /share: the QR code page the TV shows for Share."
  [req]
  (if (= "/share" (:uri req))
    (let [a (:a (query req))]
      (if (re-matches #"[\w.\-]+(:\d+)?" (or a ""))
        {:status 200 :headers {"Content-Type" "text/html; charset=utf-8"} :body (share-html a)}
        {:status 400 :body "bad address"}))
    (handler-4 req)))

(defn last-svc-of
  "Which service a successful press shows the presser using, or nil."
  [action q]
  (case action
    "play" "nf"
    "yt-play" "yt"
    ("open" "page-link" "crumb" "page-video") "page"
    "switch" (#{"nf" "yt" "page"} (:to q))
    "resume" (#{"nf" "yt" "page"} (:svc q))
    "keep" (#{"nf" "yt"} (:svc q))
    nil))

(defn handler-6
  "handler-5, plus Take over resuming the presser's last thing: each press
   that shows them using a service is remembered (state.edn :last-svc
   {user svc}); Start then switches to that service, which loads their own
   last show, video or page. Netflix opens on \"Who's watching?\" after a
   start, so for Netflix it waits for the profile pick instead."
  [req]
  (let [res (handler-5 req)]
    (when (str/starts-with? (:uri req) "/act/")
      (let [action (subs (:uri req) 5)
            q      (query req)
            user   (user-of q)
            ok     (:ok (try (json/parse-string (:body res) true) (catch Exception _ nil)))
            svc    (and user (get-in (load-state) [:last-svc user]))]
        (when (and ok user)
          (try
            (when-let [s (last-svc-of action q)]
              (when (not= s svc) (update-state! #(assoc-in % [:last-svc user] s))))
            (cond
              (and (= action "start") (#{"yt" "page"} svc)) (switch-service-2! svc user)
              (and (= action "profile") (= "nf" svc))     (switch-service-2! "nf" user))
            (catch Exception e (println "resume last:" (ex-message e)))))))
    res))

(def person-volume
  "Each person's own volume, 0-1: where their last Vol press left it
   (state.edn :volume {name v})."
  (atom {}))

(defn current-volume
  "The current player's volume, 0-1, or nil."
  []
  (case @service
    "nf" (some-> (tv-target) (player-do "return p?p.getVolume():(v?v.volume:null)"))
    "yt" (some-> (yt-target) (yt-do "return ok?p.getVolume()/100:null"))
    "rv" (some-> (rv-target) (yt-do "return ok?p.getVolume()/100:null"))
    nil))

(defn set-volume! [x]
  (let [yt (str "if(!ok)return false;p.unMute();p.setVolume(" (* 100 x) ");return true")]
    (case @service
      "nf" (some-> (tv-target) (player-do (str "if(p){p.setVolume(" x ");return true}if(v){v.volume=" x ";return true}return false")))
      "yt" (some-> (yt-target) (yt-do yt))
      "rv" (some-> (rv-target) (yt-do yt))
      nil)))

(defn yt-save-volume!
  "Write v (0-1) as YouTube's own saved volume in the main YouTube tab
   (localStorage/sessionStorage yt-player-volume), so the next video YouTube
   loads starts there by itself (2026-10-29)."
  [v]
  (when-let [t (yt-target)]
    (js t (str "(()=>{const now=Date.now(),d=JSON.stringify({volume:" (Math/round (* 100 (double v))) ",muted:false});
      localStorage.setItem('yt-player-volume',JSON.stringify({data:d,expiration:now+30*24*3600*1000,creation:now}));
      sessionStorage.setItem('yt-player-volume',JSON.stringify({data:d,creation:now}));return true})()"))))

(defn remember-volume!
  "After a Vol press: the level it left is now this person's own."
  [u]
  (when-let [v (when u (current-volume))]
    (swap! person-volume assoc u v)
    (update-state! #(assoc-in % [:volume u] v))
    (when (#{"yt" "rv"} @service) (try (yt-save-volume! v) (catch Exception _ nil)))))

;; Volume per item (2026-11-08): a Vol press also saves the level for the video
;; or Netflix show playing now, for whoever opened it, in state.edn
;; :item-volume {user {"yt" {video-id v} "nf" {show v}}}. When that item plays
;; again, its own level wins over the person's (:volume). Chris lowered the fish
;; tank video every time.

(defn item-of
  "[svc key] of what user opened and is now playing (YouTube or Netflix), or nil."
  [u]
  (let [svc @service
        {ou :user k :key} (get @opened svc)]
    (when (and u k (#{"yt" "nf"} svc) (= u ou)
               ;; not a video YouTube autoplayed after it
               (or (= "nf" svc)
                   (= k (second (re-find #"[?&]v=([\w-]{11})" (or (some-> (yt-target) :url) ""))))))
      [svc k])))

(defn item-volume
  "User's saved level for what is playing now, or nil."
  [u]
  (when-let [[svc k] (item-of u)]
    (get-in (load-state) [:item-volume u svc k])))

(defn remember-volume-2!
  "remember-volume!, plus the level saved for the item playing now."
  [u]
  (remember-volume! u)
  (when-let [[svc k] (item-of u)]
    (when-let [v (current-volume)]
      (update-state! #(assoc-in % [:item-volume u svc k] v)))))

(defn volume-floor!
  "Whatever plays now goes to user's level for this item when there is one
   (2026-11-08), else to the person's own level (2026-10-17), else stays. Then,
   for anyone, nearly silent (below 5%) becomes 20%. The first floor (below 30%
   -> 50%, 2026-10-12: YouTube's own volume had drifted to 5%, so a video
   seemed not to play) undid Rica's quiet 15% on every song."
  [u]
  (when-let [cur (current-volume)]
    (let [want (or (item-volume u) (get @person-volume u) cur)
          want (if (< want 0.05) 0.2 want)]
      (when (> (abs (- cur want)) 0.02)
        (set-volume! want)
        (println "volume:" (or u "-") cur "->" want)))))

(defn volume-watch!
  "volume-floor! a few times from the moment of a press: a newly loaded YouTube
   player starts at YouTube's own saved 5%, and a single check 4s after the
   press left a video too quiet for those seconds (2026-10-23). Each check
   changes nothing once the volume is right, and reads the levels afresh, so a
   Vol press meanwhile isn't undone. YouTube's saved volume is written from the
   person's level at once, then from the item's after 1.5s, when a Recent tap
   has made the new video the opened one (2026-11-08)."
  [u]
  (future
    ;; YouTube's own saved volume first, so a new video starts right by itself;
    ;; then a few checks as a safety net, not 40 (2026-10-29)
    (let [save! #(when (#{"yt" "rv"} @service)
                   (when-let [v (or (item-volume u) (get @person-volume u))]
                     (try (yt-save-volume! v) (catch Exception _ nil))))]
      (save!)
      (doseq [ms [0 1500 4000 8000]]
        (Thread/sleep ms)
        (when (= ms 1500) (save!))
        (try (volume-floor! u) (catch Exception _ nil))))))

(def watch-until "press-watch! runs until this time, ms." (atom 0))

(defn press-watch!
  "For 3 minutes after a press, log each change in YouTube's player state,
   the HDMI sound output's state and the screen's power, with the time: to
   catch the TV's blue no-signal screen ~20s after a first play after a power
   cut (2026-10-24; not the idle blank, keep-awake was on). One watcher at a
   time; a new press extends it. Log lines start `watch:`."
  []
  (let [running? (> @watch-until (System/currentTimeMillis))]
    (reset! watch-until (+ (System/currentTimeMillis) (* 3 60 1000)))
    (when-not running?
      (future
        (loop [last nil]
          (let [yt   (try (some-> (when (= "yt" @service) (yt-target))
                                  (yt-do "return ok?p.getPlayerState():'no player'"))
                          (catch Exception _ "?"))
                sink (try (some->> (:out (p/shell {:out :string :err :string :continue true
                                                   :extra-env {"XDG_RUNTIME_DIR" runtime-dir}}
                                                  "pactl" "list" "short" "sinks"))
                                   str/split-lines
                                   (some #(when (str/includes? % "hdmi")
                                            (let [f (str/split % #"\t")] (str (first f) " " (last f))))))
                          (catch Exception _ "?"))
                scr  (try (some->> (:out (p/shell {:out :string :err :string :continue true
                                                   :extra-env {"DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" runtime-dir "/bus")}}
                                                  "gdbus" "call" "--session" "--dest" "org.gnome.Mutter.DisplayConfig"
                                                  "--object-path" "/org/gnome/Mutter/DisplayConfig" "--method"
                                                  "org.freedesktop.DBus.Properties.Get" "org.gnome.Mutter.DisplayConfig" "PowerSaveMode"))
                                   (re-find #"\d"))
                          (catch Exception _ "?"))
                now  {:yt yt :hdmi (or sink "none") :screen-power scr}]
            (when (not= now last)
              (println "watch:" (pr-str now)))
            (when (< (System/currentTimeMillis) @watch-until)
              (Thread/sleep 500)
              (recur now))))))))

(defn handler-7
  "handler-6, plus volume-floor! after each press that starts or loads
   something to watch (a few seconds on, once the player is there)."
  [req]
  (binding [*save-step* 1]
  (let [starts? (#{"/act/play" "/act/yt-play" "/act/resume" "/act/switch" "/act/start"
                   "/act/profile" "/act/page-video" "/act/yt-next" "/act/yt-nope"
                   ;; a plain play: the last person's level was kept until a Vol
                   ;; press (2026-10-24); a new person (/act/who) is in handler-9
                   "/act/toggle"} (:uri req))
        ;; from the start of the press, not after it (2026-10-23)
        _   (when starts? (volume-watch! (:u (query req))))
        res (handler-6 req)]
    (when starts?
      (volume-watch! (:u (query req)))
      (press-watch!))
    (when (= "/act/volume" (:uri req))
      (future (Thread/sleep 300)
              (try (remember-volume-2! (:u (query req))) (catch Exception e (println "remember-volume:" (ex-message e))))))
    (when (#{"/act/toggle" "/act/seek" "/act/skip" "/act/yt-next" "/act/yt-nope" "/act/yt-endscreen"} (:uri req))
      ;; a press is an event: save the place now, not at the tick's next 15s
      (try (record-watching-2!) (catch Exception e (println "record-watching:" (ex-message e))))
      (try (record-page-video!) (catch Exception e (println "record-page-video:" (ex-message e)))))
    res)))

(defn handler-8
  "handler-7, plus remembering when a phone last pressed something, so a later
   use of the TV's keyboard or mouse can be told apart (local-status)."
  [req]
  (let [res (handler-7 req)]
    (when (str/starts-with? (str (:uri req)) "/act/")
      (reset! last-press (System/currentTimeMillis)))
    res))

;; ---------------------------------------------------------------- Photos
;; Photos (2026-10-16): the phone's Photos button (only for :photos? people)
;; shows the pictures and videos under :photos-dir, one at a time, full screen
;; in a tab of their own on the TV (/photos/tv). Newest first. Archive takes
;; one out of the collection by moving it, same path, under :photos-archive:
;; nothing is ever deleted, and Undo moves the last ones back. Ours is Rica's
;; phone backup on the Synology, mounted on the TV over SMB.

(def photos-dir (some-> (:photos-dir config) io/file .getCanonicalFile))
(def photos-archive (some-> (:photos-archive config) io/file))

(def photo-exts #{"jpg" "jpeg" "png" "gif" "webp" "mp4" "mov" "webm" "3gp"})
(def video-exts #{"mp4" "mov" "webm" "3gp"})

(defn ext-of [s] (some-> (re-find #"\.([^./]+)$" (str s)) second str/lower-case))

(defn photo-time
  "When a photo was taken, ms: from its name (IMG_20260319_173238.jpg,
   2026-03-02-....mp4, or ms since 1970 as in FB_IMG_1712345678901.jpg), else
   the file's own time."
  [^java.io.File f]
  (let [n (.getName f)
        at (fn [s pat] (try (-> (java.time.LocalDateTime/parse s (java.time.format.DateTimeFormatter/ofPattern pat))
                                (.atZone (java.time.ZoneId/systemDefault)) .toInstant .toEpochMilli)
                            (catch Exception _ nil)))]
    (or (when-let [[_ d t] (re-find #"(?<!\d)(20\d{6})_?(\d{6})(?!\d)" n)] (at (str d t) "yyyyMMddHHmmss"))
        (when-let [[_ d] (re-find #"(?<!\d)(20\d\d-\d\d-\d\d)(?!\d)" n)] (at (str d " 12:00") "yyyy-MM-dd HH:mm"))
        (when-let [[_ ms] (re-find #"(?<!\d)(1[5-9]\d{11})(?!\d)" n)] (parse-long ms))
        (.lastModified f))))

(def ph-index "Every photo: [{:rel path-under-photos-dir :t ms}], newest first." (atom nil))
(def ph-at "The photo showing, by :rel." (atom nil))
(def ph-id "The photos tab's target id." (atom nil))

(defn index-photos!
  "Walk photos-dir (skipping Synology's @eaDir thumbnails and dot folders)."
  []
  (let [root (.getPath photos-dir)
        fs   (->> (file-seq photos-dir)
                  (remove #(some (fn [part] (or (str/starts-with? part "@") (str/starts-with? part ".")))
                                 (str/split (subs (.getPath ^java.io.File %) (count root)) #"/")))
                  (filter #(and (.isFile ^java.io.File %) (photo-exts (ext-of (.getName ^java.io.File %))))))]
    (reset! ph-index (vec (sort-by (comp - :t)
                                   (for [^java.io.File f fs]
                                     {:rel (subs (.getPath f) (inc (count root))) :t (photo-time f)}))))))

(defn ph-file ^java.io.File [rel]
  (let [f (.getCanonicalFile (io/file photos-dir rel))]
    (when (str/starts-with? (.getPath f) (str (.getPath photos-dir) "/")) f)))

;; Video copies the TV can play (2026-10-16): most of Rica's phone videos are
;; HEVC, which this Chrome can't show (2014 graphics, no HEVC; sound only).
;; The server makes an H.264 copy of each, same path under :videos-dir, and
;; Photos plays the copy. It works only while the TV is idle: nothing making
;; sound and no phone press or TV keyboard/mouse use for 10 minutes. The
;; moment that changes, ffmpeg is frozen (SIGSTOP), and it carries on (SIGCONT)
;; once idle again. Lowest priority too. Newest first. A video's codec is
;; found once with ffprobe and kept in video-codecs.edn.

(def videos-dir (some-> (:videos-dir config) io/file))
(def codecs-file (str data-dir "/video-codecs.edn"))
(def video-codecs "{rel codec} for each video probed." (atom (try (read-string (slurp codecs-file)) (catch Exception _ {}))))

(defn video-codec [rel]
  (or (get @video-codecs rel)
      (let [c (try (str/trim (:out (p/shell {:out :string :err :string :continue true}
                                            "ffprobe" "-v" "error" "-select_streams" "v:0"
                                            "-show_entries" "stream=codec_name" "-of" "csv=p=0"
                                            (str (io/file photos-dir rel)))))
                   (catch Exception _ ""))
            c (first (str/split c #"[,\s]"))]
        (when (seq c)
          (swap! video-codecs assoc rel c)
          (spit codecs-file (pr-str @video-codecs)))
        (not-empty c))))

(defn video-copy ^java.io.File [rel] (when videos-dir (io/file videos-dir rel)))

(defn needs-copy? [rel] (not= "h264" (video-codec rel)))

(defn playable-file
  "The file to send for rel: a video's H.264 copy when it has one."
  ^java.io.File [rel]
  (let [c (video-copy rel)]
    (if (and c (video-exts (ext-of rel)) (.isFile c)) c (ph-file rel))))

(defn unconverted? [rel]
  (and (video-exts (ext-of rel)) (needs-copy? rel)
       (not (some-> (video-copy rel) .isFile))))

(defn tv-idle?
  "Nothing making sound, and no press or TV keyboard/mouse use for 10 min."
  []
  (let [quiet (try (str/blank? (:out (p/shell {:out :string :err :string :continue true
                                               :extra-env {"XDG_RUNTIME_DIR" runtime-dir}}
                                              "pactl" "list" "short" "sink-inputs")))
                   (catch Exception _ false))
        ago   (- (System/currentTimeMillis) (max (or @last-press 0) (or @last-touch 0)))]
    (and quiet (> ago (* 10 60 1000)))))

(def converting "The ffmpeg at work: {:proc p :rel rel :stopped bool}, or nil." (atom nil))

(def convert-off-until "No converting before this, ms (state.edn :convert-off-until; /act/convert-off)." (atom 0))

(defn signal!
  "Send sig to the conversion c's ffmpeg, found by its output file (unique)."
  [c sig]
  (p/shell {:continue true} "pkill" (str "-" sig) "-f" (str (:part c))))

(def indexed-at "When the conversion last re-walked the photos, to catch new files." (atom 0))

(defn next-to-convert []
  (when (and videos-dir photos-dir (.isDirectory ^java.io.File photos-dir))
    (when (or (nil? @ph-index) (> (- (System/currentTimeMillis) @indexed-at) (* 10 60 1000)))
      (index-photos!)
      (reset! indexed-at (System/currentTimeMillis)))
    (first (filter #(and (video-exts (ext-of %)) (not (get-in @video-codecs [:failed %])) (unconverted? %))
                   (map :rel @ph-index)))))

(defn start-convert! [rel]
  (let [out  (video-copy rel)
        part (io/file (str (.getPath out) ".part.mp4"))]
    (.mkdirs (.getParentFile out))
    (println "videos: converting" rel)
    (reset! converting
            {:rel rel :part part :out out :stopped false
             :proc (p/process {:err :string :out :string}
                              "nice" "-n" "19" "ffmpeg" "-v" "error" "-y" "-threads" "1" "-i" (str (io/file photos-dir rel))
                              "-threads" "1" "-c:v" "libx264" "-preset" "veryfast" "-crf" "22" "-pix_fmt" "yuv420p"
                              "-c:a" "aac" "-b:a" "128k" "-movflags" "+faststart" (str part))})))

(defn convert-tick!
  "Every few seconds: freeze, thaw, finish or start a conversion."
  []
  (let [c @converting idle (and (> (System/currentTimeMillis) @convert-off-until) (tv-idle?))]
    (cond
      (and c (not (p/alive? (:proc c))))
      (let [r @(:proc c)]
        (reset! converting nil)
        (if (zero? (:exit r))
          (do (fs/move (:part c) (:out c) {:replace-existing true})
              (println "videos: done" (:rel c)))
          (do (fs/delete-if-exists (:part c))
              (swap! video-codecs assoc-in [:failed (:rel c)] true)
              (spit codecs-file (pr-str @video-codecs))
              (println "videos: failed" (:rel c) (str/trim (str (:err r)))))))
      (and c (not idle) (not (:stopped c))) (do (signal! c "STOP") (swap! converting assoc :stopped true))
      (and c idle (:stopped c))             (do (signal! c "CONT") (swap! converting assoc :stopped false))
      (and (nil? c) idle)                   (some-> (next-to-convert) start-convert!))))

(defn convert-videos!
  "The converter's own loop, for good. Leftover .part files from a restart
   are removed first (systemd ends ffmpeg with the server)."
  []
  (future
    (when videos-dir
      (doseq [f (file-seq videos-dir) :when (str/ends-with? (.getName ^java.io.File f) ".part.mp4")]
        (fs/delete-if-exists f))
      (loop []
        (Thread/sleep 3000)
        (try (convert-tick!) (catch Exception e (println "videos:" (ex-message e))))
        (recur)))))

(defn ph-pos [] (or (first (keep-indexed #(when (= @ph-at (:rel %2)) %1) @ph-index)) 0))

(defn ph-now
  "What the TV shows and the phone says: the photo at ph-at, and the next
   one for the TV to fetch ahead."
  []
  (let [ix @ph-index i (ph-pos) p (get ix i)]
    (if-not p
      {:total 0}
      {:rel (:rel p) :n (inc i) :total (count ix)
       :video (boolean (video-exts (ext-of (:rel p))))
       :unconverted (boolean (and (video-exts (ext-of (:rel p))) (unconverted? (:rel p))))
       :date (.format (.atZone (java.time.Instant/ofEpochMilli (long (:t p))) (java.time.ZoneId/systemDefault))
                      (java.time.format.DateTimeFormatter/ofPattern "EEE d MMM yyyy, h:mm a"))
       :next (:rel (get ix (inc i)))
       :undo (boolean (seq (:ph-archived (load-state))))})))

(defn ph-target []
  (when-let [id @ph-id] (first (filter #(= id (:id %)) (targets)))))

(defn ph-show!
  "Make the TV's photos tab show ph-now (it fetches it), and keep the place."
  []
  (update-state! #(assoc % :ph-at @ph-at))
  (when-let [t (ph-target)] (try (js t "window.showNow&&showNow()") (catch Exception _ nil))))

(defn ph-open!
  "Switch the TV to Photos: pause the players, then the photos tab in front
   (opened if it isn't there)."
  []
  (cond
    (nil? photos-dir) {:ok false :error "Photos aren't set up yet (:photos-dir)"}
    (not (.isDirectory ^java.io.File photos-dir)) {:ok false :error "Can't reach the photos (is the Synology on?)"}
    :else
    (do (pause-all)
        (when (or (nil? @ph-index) (empty? @ph-index)) (index-photos!))
        (reset! service "ph")
        (if-let [t (ph-target)]
          (cdp t "Page.bringToFront")
          (let [r (http/put (str "http://127.0.0.1:" cdp-port "/json/new?"
                                 (java.net.URLEncoder/encode (str "http://127.0.0.1:" port "/photos/tv") "UTF-8"))
                            {:throw false})
                t (json/parse-string (:body r) true)]
            (reset! ph-id (:id t))
            (update-state! #(assoc % :ph-id (:id t)))
            (http/get (str "http://127.0.0.1:" cdp-port "/json/activate/" (:id t)) {:throw false})))
        {:ok true :count (count @ph-index)})))

(defn ph-step!
  "Move by n photos (+ older, - newer), or by a month when month is true."
  [n month?]
  (let [ix @ph-index i (ph-pos)]
    (when (seq ix)
      (let [j (if month?
                (let [cal #(let [d (.atZone (java.time.Instant/ofEpochMilli (long %)) (java.time.ZoneId/systemDefault))]
                             (+ (* 12 (.getYear d)) (.getMonthValue d)))
                      m (cal (:t (ix i)))]
                  (if (pos? n)
                    (or (first (filter #(< (cal (:t (ix %))) m) (range i (count ix)))) (dec (count ix)))
                    ;; the first photo of the next newer month
                    (let [newer (filter #(> (cal (:t (ix %))) m) (range i -1 -1))]
                      (if-let [k (first newer)]
                        (last (take-while #(= (cal (:t (ix %))) (cal (:t (ix k)))) (range k -1 -1)))
                        0))))
                (max 0 (min (dec (count ix)) (+ i n))))]
        (reset! ph-at (:rel (ix j)))
        (ph-show!)))
    {:ok (boolean (seq ix))}))

(defn ph-archive!
  "Move the photo showing to photos-archive, same path below it; the next
   older one shows. Recorded in state.edn :ph-archived (last 50, newest
   first), for Undo."
  []
  (let [rel @ph-at f (some-> rel ph-file)]
    (cond
      (nil? photos-archive) {:ok false :error "No archive folder set (:photos-archive)"}
      (not (and f (.isFile f))) {:ok false :error "That photo isn't there any more"}
      :else
      (let [to (io/file photos-archive rel) i (ph-pos)]
        (.mkdirs (.getParentFile to))
        (fs/move f to)
        (println "photos: archived" rel)
        (update-state! #(update % :ph-archived (fn [a] (vec (take 50 (cons rel a))))))
        (swap! ph-index (fn [ix] (vec (remove #(= rel (:rel %)) ix))))
        (reset! ph-at (:rel (get @ph-index (min i (dec (count @ph-index))))))
        (ph-show!)
        {:ok true}))))

(defn ph-undo!
  "Move the last archived photo back, and show it."
  []
  (if-let [rel (first (:ph-archived (load-state)))]
    (let [from (io/file photos-archive rel) to (io/file photos-dir rel)]
      (if-not (.isFile from)
        (do (update-state! #(update % :ph-archived (comp vec rest)))
            {:ok false :error "It isn't in the archive any more"})
        (do (.mkdirs (.getParentFile to))
            (fs/move from to)
            (println "photos: put back" rel)
            (update-state! #(update % :ph-archived (comp vec rest)))
            (swap! ph-index (fn [ix] (vec (sort-by (comp - :t) (conj ix {:rel rel :t (photo-time to)})))))
            (reset! ph-at rel)
            (ph-show!)
            {:ok true})))
    {:ok false :error "Nothing to undo"}))

(defn ph-toggle!
  "Play or pause a video showing on the photos tab."
  []
  (if-let [t (ph-target)]
    {:ok (boolean (js t "(()=>{const v=document.querySelector('video');if(!v)return false;v.paused?v.play():v.pause();return true})()"))}
    {:ok false :error "Photos aren't showing on the TV"}))

(defn serve-file
  "f, honouring a Range request (videos need it to start and to seek)."
  [^java.io.File f req]
  (let [len  (.length f)
        type (case (ext-of (.getName f))
               ("jpg" "jpeg") "image/jpeg" "png" "image/png" "gif" "image/gif" "webp" "image/webp"
               "mp4" "video/mp4" "mov" "video/quicktime" "webm" "video/webm" "3gp" "video/3gpp"
               "application/octet-stream")
        [_ a b] (re-find #"bytes=(\d*)-(\d*)" (str (get-in req [:headers "range"])))]
    (if-not a
      {:status 200 :headers {"Content-Type" type "Accept-Ranges" "bytes" "Content-Length" (str len)} :body f}
      (let [start (if (seq a) (parse-long a) (max 0 (- len (parse-long b))))
            end   (min (dec len) (if (and (seq a) (seq b)) (parse-long b) (+ start (* 4 1024 1024) -1)))
            buf   (byte-array (inc (- end start)))]
        (with-open [r (java.io.RandomAccessFile. f "r")]
          (.seek r start) (.readFully r buf))
        {:status 206
         :headers {"Content-Type" type "Accept-Ranges" "bytes"
                   "Content-Range" (str "bytes " start "-" end "/" len)}
         :body (java.io.ByteArrayInputStream. buf)}))))

(def photos-tv-html
  "<!doctype html><html><head><meta charset=utf-8><title>Photos</title>
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden;cursor:none}
#box{position:fixed;inset:0;display:flex;align-items:center;justify-content:center}
#box img,#box video{max-width:100vw;max-height:100vh;object-fit:contain}
#cap{position:fixed;left:24px;bottom:18px;color:#ccc;font:22px system-ui,sans-serif;text-shadow:0 0 6px #000}
#none{color:#888;font:32px system-ui,sans-serif;text-align:center}#none small{font-size:22px}</style></head><body>
<div id=box></div><div id=cap></div>
<script>
var shown=null,ahead=null;
function src(rel){return '/photos/file?p='+encodeURIComponent(rel)}
function showNow(){return fetch('/photos/now').then(r=>r.json()).then(function(n){
  var box=document.getElementById('box');
  if(!n.rel){box.innerHTML='<div id=none>No photos</div>';document.getElementById('cap').textContent='';shown=null;return true}
  var key=n.rel+(n.unconverted?'|u':'');
  if(n.build){if(window.tvrBuild&&window.tvrBuild!==n.build&&key!==shown){location.reload();return true}window.tvrBuild=n.build}
  if(key!==shown){shown=key;
    if(n.unconverted){box.innerHTML='<div id=none>This video isn’t ready yet<br><small>The TV converts videos while it’s idle</small></div>';}
    else{
    var el=document.createElement(n.video?'video':'img');el.src=src(n.rel);
    if(n.video){el.autoplay=true;el.controls=false;el.playsInline=true;if(n.volume!=null)el.volume=n.volume}
    box.replaceChildren(el)}}
  var cur=box.querySelector('img,video');if(cur){var r=n.rotate||0,side=(r%180)!==0;
    cur.style.transform=r?'rotate('+r+'deg)':'';cur.style.maxWidth=side?'100vh':'';cur.style.maxHeight=side?'100vw':''}
  document.getElementById('cap').textContent=n.date+'  ·  '+n.n+' of '+n.total;
  if(n.next&&!/\\.(mp4|mov|webm|3gp)$/i.test(n.next)){ahead=new Image();ahead.src=src(n.next)}
  return true})}
document.addEventListener('visibilitychange',function(){var v=document.querySelector('video');if(v&&document.hidden)v.pause()});
showNow();
</script></body></html>")

;; A new name on a phone (2026-10-16): the TV goes to what that person used
;; last (state.edn :last-svc), loaded with their own place, as Take over does,
;; so the phone's buttons are theirs. Nothing used yet: nothing changes.

(def shared-list "The last list: {:seq n :kind k :svc s :r reply}." (atom {:seq 0}))

(defn who!
  "Switch the TV to user's last service, with their last show, video, page
   or photo."
  [user]
  (let [svc (and user (get-in (load-state) [:last-svc user]))]
    (println "who:" user "->" (or svc "nothing yet"))
    ;; the last person's list (results, Up next, links) goes from every phone (2026-10-24)
    (swap! shared-list (fn [{n :seq}] {:seq (inc n) :kind "clear"}))
    (cond
      (nil? svc)  {:ok true}
      (= "ph" svc) (ph-open!)
      ;; since 2026-10-29 nothing is loaded: what's on stops, the TV goes to
      ;; their service, and the phone shows their Recent to tap (it plays).
      ;; Loading their last one paused fought YouTube's autoplay (~9s, up to 21s).
      (#{"nf" "yt"} svc)
      (do (try (record-watching-2!) (catch Exception _ nil))
          (pause-all)
          (reset! service svc)
          (some-> (if (= "yt" svc) (yt-target) (tv-target)) (cdp "Page.bringToFront"))
          {:ok true})
      :else        (switch-service-2! svc user))))

(defn handler-9
  "handler-8, plus Photos: the TV's photos page and its files, and the phone's
   ph- presses; /status says \"ph\" while Photos is the current service."
  [req]
  (let [uri (:uri req) q (query req)
        ;; these presses skip act, so wake the screen here too (2026-10-26)
        ph  (fn [r] (reset! last-press (System/currentTimeMillis)) (wake-screen!) (reply r))]
    (case uri
      "/photos/tv"   {:status 200 :headers {"Content-Type" "text/html; charset=utf-8"} :body photos-tv-html}
      "/photos/now"  (reply (ph-now))
      "/photos/file" (if-let [f (and photos-dir (ph-file (:p q)) (playable-file (:p q)))]
                       (if (.isFile f) (serve-file f req) {:status 404 :body "not found"})
                       {:status 404 :body "not found"})
      "/act/ph-open"    (ph (let [r (ph-open!)]
                              (when (and (:ok r) (user-of q))
                                (update-state! #(assoc-in % [:last-svc (user-of q)] "ph")))
                              r))
      ;; and their own volume, at once (2026-10-24)
      "/act/who"        (ph (let [r (binding [*save-step* 1] (who! (user-of q)))] (volume-watch! (user-of q)) r))
      "/act/ph-step"    (ph (ph-step! (or (parse-long (str (:n q))) 1) (= "1" (:month q))))
      "/act/ph-archive" (ph (ph-archive!))
      "/act/ph-undo"    (ph (ph-undo!))
      "/act/ph-toggle"  (ph (ph-toggle!))
      (let [res (handler-8 req)]
        (if (and (= "/status" uri) (= "ph" @service) (= 200 (:status res)))
          (let [s (json/parse-string (:body res) true)]
            (if (:chrome s)
              (reply (-> s (dissoc :playing :time :duration :title :url :episode :show :away :profiles)
                         (assoc :service "ph" :photo (ph-now))))
              res))
          res)))))

;; One person for the TV (2026-10-16): there's one TV, so every phone shows
;; the same person, the TV's: whoever last pressed anything or picked a name
;; on any phone (state.edn :tv-who). /status carries it as :who and each
;; phone takes it on, with that person's buttons and Recent.

(def tv-who "The TV's current person (a phone's u=)." (atom nil))

(defn handler-10
  "handler-9, plus the TV's one current person: set by each press, given out
   with /status."
  [req]
  (let [uri (:uri req)
        u   (when (str/starts-with? uri "/act/") (user-of (query req)))]
    (when (and u (not= u @tv-who))
      (end-kids-fade! (str "the person changed to " u))
      (reset! tv-who u)
      (update-state! #(assoc % :tv-who u)))
    (let [res (handler-9 req)]
      (if (and (= "/status" uri) @tv-who (= 200 (:status res)))
        (reply (assoc (json/parse-string (:body res) true) :who @tv-who))
        res))))

;; Shared lists (2026-10-16): what one phone looks up shows on every phone.
;; The last list asked for (search or browse results, a page's videos or
;; links, the TV's tabs) is kept here with a number; /status gives out the
;; number, and a phone that hasn't drawn that one fetches /list.


(def list-kinds
  {"browse" "results" "shows" "results" "movies" "results" "genre" "results" "search" "results"
   "yt-home" "results" "yt-subs" "results" "yt-history" "results" "yt-search" "results" "yt-upnext" "results" "yt-later" "results"
   "page-videos" "videos" "page-links" "links" "tabs" "tabs"})

(defn handler-11
  "handler-10, plus shared lists."
  [req]
  (let [uri    (:uri req)
        action (when (str/starts-with? uri "/act/") (subs uri 5))
        kind   (get list-kinds action)]
    (cond
      (= "/list" uri) (reply @shared-list)
      kind (let [res (handler-10 req)
                 r   (try (json/parse-string (:body res) true) (catch Exception _ nil))]
             (if (:ok r)
               (let [l (swap! shared-list (fn [{n :seq}]
                                            {:seq (inc n) :kind kind :r r
                                             :svc (cond (str/starts-with? action "yt-") "yt"
                                                        (= "results" kind) "nf"
                                                        (= "tabs" kind) nil
                                                        :else "page")}))]
                 (reply (assoc r :list-seq (:seq l))))
               res))
      :else (let [res (handler-10 req)]
              (if (and (= "/status" uri) (= 200 (:status res)))
                (reply (assoc (json/parse-string (:body res) true) :list-seq (:seq @shared-list)))
                res)))))

(defn handler-12
  "handler-11, but a press counts as using the TV before it runs, not after.
   A slow press (Start Chrome while a video converts) used to finish first, so
   the conversion kept every core and the press timed out."
  [req]
  (when (str/starts-with? (str (:uri req)) "/act/")
    (reset! last-press (System/currentTimeMillis))
    (when-let [c @converting] (signal! c "STOP") (swap! converting assoc :stopped true)))
  (cond
    (= "/act/nf-dialog" (:uri req))
    (reply (nf-dialog-press! (or (parse-long (or (:b (query req)) "")) 0)))
    (= "/act/convert-off" (:uri req))
    (let [h     (or (parse-double (or (:hours (query req)) "")) 10)
          until (+ (System/currentTimeMillis) (long (* h 3600 1000)))]
      (reset! convert-off-until until)
      (update-state! #(assoc % :convert-off-until until))
      (println "videos: off until" (str (java.time.Instant/ofEpochMilli until)))
      (reply {:ok true :until until}))
    :else (handler-11 req)))

(defn nocursor-js [on]
  (str "(()=>{let s=document.getElementById('tvr-nocursor');"
       (if on
         "if(!s){s=document.createElement('style');s.id='tvr-nocursor';s.textContent='*{cursor:none!important}';document.documentElement.appendChild(s)}return true"
         "if(s)s.remove();return false")
       "})()"))

(defn hide-cursor!
  "While the keyboard and mouse are locked, no cursor over Netflix or YouTube
   (2026-10-17: left over the picture after a sign-in, it showed all evening;
   Netflix hides it only after seeing the mouse move and stop). Unlocked, the
   pages get their normal cursor back."
  []
  (let [on (locked?)]
    (doseq [t (filter #(and (= "page" (:type %))
                            (or (on-site? "netflix.com" %) (on-site? "youtube.com" %)))
                      (targets))]
      (try (js t (nocursor-js on)) (catch Exception _ nil)))))

(defn nocursor-js-2
  "As nocursor-js, but says \"added\" when this call put the style in."
  [on]
  (str "(()=>{let s=document.getElementById('tvr-nocursor');"
       (if on
         "if(s)return true;s=document.createElement('style');s.id='tvr-nocursor';s.textContent='*{cursor:none!important}';document.documentElement.appendChild(s);return 'added'"
         "if(s)s.remove();return false")
       "})()"))

;; The real pointer nudge (2026-11-19). On the TV (Wayland, GNOME) a page's
;; cursor:none shows only after the pointer really moves: GNOME Shell draws the
;; pointer and asks Chrome for its image only then, and neither the made-up CDP
;; move nor the locked mouse gives it one. pointernudge.py makes a virtual
;; mouse ("tvremote nudge", which the lock and inputwatch.py skip) and moves it
;; 1 pixel and back for each line it reads. It needs rw on /dev/uinput (the
;; udev rule in TVREMOTE.md), so it runs only where the lock can (:input-lock).
;; Since 2026-11-28 it also parks the pointer (park-point): a hidden pointer
;; left on Netflix's speed button had opened its Playback Speed panel.

(def screen-size "The TV's screen, one mirrored logical monitor." {:w 1280 :h 720})

(def park-point
  "Where a hidden pointer is left: the middle of the top edge, over no
   player's controls. The real pointer (pointernudge.py) and every made-up
   CDP move go here, so Chrome's idea of the pointer matches the real one."
  {:x (quot (:w screen-size) 2) :y 10})

(def nudge-proc "pointernudge.py while it runs, or nil." (atom nil))
(def nudge-failed "When pointernudge.py last ended or failed, ms, or nil." (atom nil))

(defn- nudge-proc!
  "The running pointernudge.py, started if needed. Not started again within
   5 minutes of it ending, so a missing permission isn't retried every tick."
  []
  (or (when-let [pr @nudge-proc] (when (.isAlive (:proc pr)) pr))
      (when-not (some-> @nudge-failed (> (- (System/currentTimeMillis) 300000)))
        (let [pr (p/process {:out :string :err :string}
                            "python3" (str base-dir "/pointernudge.py")
                            (str (:w screen-size)) (str (:h screen-size))
                            (str (:x park-point)) (str (:y park-point)))]
          (reset! nudge-proc pr)
          (future (let [r @pr]
                    (reset! nudge-failed (System/currentTimeMillis))
                    (println "pointer nudge ended:" (:exit r) (str/trim (str (:err r))))))
          pr))))

(defn nudge-pointer!
  "One real move of the TV's pointer, to park-point, so a page's hidden
   pointer really disappears and rests over no controls. Does nothing without
   :input-lock."
  []
  (when input-lock?
    (try (when-let [pr (nudge-proc!)]
           (doto (:in pr) (.write (.getBytes "n\n")) (.flush)))
         (catch Exception e
           (reset! nudge-failed (System/currentTimeMillis))
           (println "pointer nudge:" (ex-message e))))))

(defn hide-cursor-2!
  "As hide-cursor!, plus one made-up mouse move when the style goes in.
   2026-10-19: the style was on the Netflix page but the cursor still showed
   all evening. Chrome redraws the cursor only on a mouse move, and the lock
   stops real ones. Netflix shows its controls for a moment, then hides them."
  []
  (let [on (locked?)]
    (doseq [t (filter #(and (= "page" (:type %))
                            (or (on-site? "netflix.com" %) (on-site? "youtube.com" %)))
                      (targets))]
      (try (when (= "added" (js t (nocursor-js-2 on)))
             (cdp t "Input.dispatchMouseEvent" (assoc park-point :type "mouseMoved"))
             (nudge-pointer!))
           (catch Exception _ nil)))))

;; Reading pages: the pointer hides after 3s without moving (2026-11-19), locked
;; or not, and comes back on the next real move. The page keeps its own timer;
;; the tick only installs it and gives the one made-up move Chrome needs to
;; redraw the pointer once the style is in (as hide-cursor-2!). Since
;; 2026-11-28 that move, like the real nudge (nudge-pointer!), goes to
;; park-point, so the page ignores every move for 1.5s after it asks for the
;; nudge: neither can wake it.

(def idle-cursor-js
  "Installs the idle pointer hider once per document. Answers {:x :y} when it
   has just hidden the pointer and wants the made-up move, else true."
  "(()=>{let w=window.__tvrIdle;
   if(!w){w=window.__tvrIdle={hidden:false,nudged:false,x:5,y:5,t:null,quiet:0};
     const s=document.createElement('style');s.id='tvr-idlecursor';s.textContent='*{cursor:none!important}';
     const hide=()=>{document.documentElement.appendChild(s);w.hidden=true;w.nudged=false};
     addEventListener('mousemove',e=>{
       if(e.clientX===w.x&&e.clientY===w.y)return;
       if(Date.now()<w.quiet){w.x=e.clientX;w.y=e.clientY;return}
       w.x=e.clientX;w.y=e.clientY;
       if(w.hidden){s.remove();w.hidden=false}
       clearTimeout(w.t);w.t=setTimeout(hide,3000)},true);
     w.t=setTimeout(hide,3000)}
   if(w.hidden&&!w.nudged){w.nudged=true;w.quiet=Date.now()+1500;return {x:w.x,y:w.y}}
   return true})()")

(defn reading-tabs
  "The reading tab, the reading-link tab and the reading-video tab that are
   open, by their remembered ids only."
  []
  (let [ids (set (remove nil? [@page-id @rl-id @rv-id]))]
    (filter #(and (= "page" (:type %)) (ids (:id %))) (targets))))

(defn idle-cursor!
  "Each tick: the idle pointer hider in every reading tab, plus its one
   made-up move when it has just hidden the pointer."
  []
  (doseq [t (reading-tabs)]
    (try (let [r (js t idle-cursor-js)]
           (when (map? r)
             (cdp t "Input.dispatchMouseEvent" (assoc park-point :type "mouseMoved"))
             (nudge-pointer!)))
         (catch Exception _ nil))))

;; Code boxes with language tabs (2026-12-19): on a reading page, a box that
;; offers the same code in several languages shows the first of
;; :code-languages it has (Chris: Clojure, then Java, then JavaScript). The
;; script presses the box's own tab, so what shows is the author's code, never a
;; translation. General, not per site: a tab is a short button, [role=tab], li,
;; label or same-page link near a <pre>, named by its text or its
;; data-lang/data-language/data-value/aria-label/title, compared whole (Java is
;; never JavaScript). It needs a sibling tab, so a lone "Java" link is not a box.
;; A box is pressed once (data-tvr-code), so the tick catches boxes that load late.

(def code-languages
  "Tab preference for code boxes, first match wins. config.edn :code-languages."
  (vec (or (:code-languages config) ["Clojure" "Java" "JavaScript"])))

(def code-tabs-js
  "A JS function of the preference list. Presses the preferred tab in each code
   box not yet done, and answers how many it pressed."
  "(prefs)=>{
   const norm=s=>String(s||'').replace(/\\s+/g,' ').trim().toLowerCase();
   const alias={javascript:['javascript','js'],typescript:['typescript','ts'],
     clojure:['clojure','clj'],clojurescript:['clojurescript','cljs']};
   const want=prefs.map(p=>alias[norm(p)]||[norm(p)]);
   const names=el=>[el.textContent,el.getAttribute('data-lang'),el.getAttribute('data-language'),
     el.getAttribute('data-value'),el.getAttribute('aria-label'),el.getAttribute('title')].map(norm).filter(Boolean);
   const tabby=el=>!el.closest('pre,code')&&el.textContent.trim().length<=24&&
     (el.tagName!=='A'||(el.getAttribute('href')||'#').startsWith('#'));
   const rank=el=>el.matches('[role=tab]')?0:el.tagName==='BUTTON'?1:2;
   const on=el=>['aria-selected','aria-pressed','aria-checked'].some(a=>el.getAttribute(a)==='true')||
     /(^|[ _-])(active|selected|current|checked)($|[ _-])/i.test(typeof el.className==='string'?el.className:'');
   const siblings=el=>el.parentElement&&[...el.parentElement.children].filter(c=>c!==el&&c.matches('button,[role=tab],li,label,a')&&tabby(c)).length>0;
   let pressed=0;
   for(const pre of document.querySelectorAll('pre')){
     let box=pre.parentElement;
     for(let i=0;box&&i<6;i++,box=box.parentElement){
       if(box.dataset&&box.dataset.tvrCode)break;
       const ctl=[...box.querySelectorAll('button,[role=tab],li,label,a')].filter(tabby).sort((a,b)=>rank(a)-rank(b));
       let pick=null;
       for(const w of want){pick=ctl.find(c=>siblings(c)&&names(c).some(n=>w.includes(n)));if(pick)break;}
       if(!pick)continue;
       if(!on(pick)){
         for(const t of ['pointerdown','mousedown','pointerup','mouseup'])
           pick.dispatchEvent(new MouseEvent(t,{bubbles:true,cancelable:true,view:window}));
         pick.click();pressed++;}
       box.dataset.tvrCode='1';
       break;}}
   return pressed;}")

(defn code-tabs!
  "Each tick: press the preferred language tab in every reading tab's code boxes."
  []
  (doseq [t (reading-tabs)]
    (try (let [n (js t (str "(" code-tabs-js ")(" (json/generate-string code-languages) ")"))]
           (when (and (number? n) (pos? n))
             (println "code tabs: pressed" n "on" (:url t))))
         (catch Exception _ nil))))

(defn frozen-tabs
  "The Netflix and YouTube tabs that don't answer a simple question in 4s.
   Only those two sites: script runs on no other page."
  []
  (let [ts (filter #(or (on-site? "netflix.com" %) (on-site? "youtube.com" %)) (targets))
        fs (mapv (fn [t] [t (future (try (js t "1") (catch Exception _ :error)))]) ts)]
    (for [[t f] fs :when (= ::hung (deref f 4000 ::hung))] t)))

(defn handler-13
  "Start, with Chrome already running, also closes a frozen Netflix or
   YouTube tab (2026-10-19: a frozen YouTube tab held every press up, and
   Start said only \"already running\"). The phone's last service then
   opens a fresh one, as after any Start."
  [req]
  (when (and (= "/act/start" (:uri req)) (chrome-up?))
    (doseq [t (frozen-tabs)]
      (println "start: closing frozen tab" (:url t))
      (close-tab (:id t))))
  (handler-12 req))

(def playing-js "(()=>{const v=document.querySelector('video');return !!(v&&!v.paused)})()")

(defn photos-guard!
  "While Photos is on the TV, Netflix and YouTube stay paused. 2026-10-19:
   YouTube played behind Photos - a person's video was still loading when
   Photos paused everything, and it started after."
  []
  (when (= "ph" @service)
    (doseq [t (filter #(or (on-site? "netflix.com" %) (on-site? "youtube.com" %)) (targets))]
      (when (js t playing-js)
        (println "photos: paused" (:url t) "playing behind Photos")
        (if (on-site? "netflix.com" t) (nf-pause) (yt-pause t))))))

(def unlogged-acts
  "Presses handled above handler-2, so it never logged them."
  #{"/act/who" "/act/ph-open" "/act/ph-step" "/act/ph-toggle" "/act/ph-undo"
    "/act/ph-archive" "/act/nf-dialog" "/act/convert-off"})

(defn handler-14
  "handler-13, plus the press log line (as handler-2 writes it) for the
   presses that never reached handler-2: choosing a person, Photos, Netflix
   pop-ups. 2026-10-19: Rica's Photos press was missing from the log."
  [req]
  (if-not (unlogged-acts (:uri req))
    (handler-13 req)
    (let [t0   (System/currentTimeMillis)
          q    (query req)
          res  (handler-13 req)
          ms   (- (System/currentTimeMillis) t0)
          out  (try (json/parse-string (:body res) true) (catch Exception _ nil))
          args (for [[k v] (dissoc q :u)] (str (name k) "=" (subs v 0 (min 80 (count v)))))]
      (println (str/join " " (concat [(or (:u q) "-") (str "@" (:remote-addr req)) (subs (:uri req) 5)] args
                                     [(str ms "ms") (if (:ok out) "ok" (str "FAILED: " (:error out)))])))
      (flush)
      res)))

(defn ph-video-js
  "Script for the video on the photos tab: body runs with v, the video.
   Returns false when no video is showing."
  [body]
  (str "(()=>{const v=document.querySelector('video');if(!v)return false;" body "})()"))

(defn ph-video!
  "A video control press on Photos (2026-10-19: Photos had no volume, and
   its videos often have sound). Volume is the person's own, as for Netflix
   and YouTube: what Vol leaves is remembered, and new videos start at it."
  [action q]
  (let [t (ph-target)
        u (user-of q)
        r (when t
            (js t (ph-video-js
                   (case action
                     "ph-seek"   (str "v.currentTime=Math.max(0,v.currentTime+(" (or (parse-long (or (:ms q) "")) 0) ")/1000);return true")
                     "ph-start"  "v.currentTime=0;v.play();return true"
                     "ph-mute"   "v.muted=!v.muted;return true"
                     "ph-volume" (str "v.muted=false;v.volume=Math.max(0,Math.min(1,v.volume+(" (or (parse-double (or (:d q) "")) 0) ")));return v.volume")))))]
    (when (and u (number? r))
      (swap! person-volume assoc u r)
      (update-state! #(assoc-in % [:volume u] r)))
    (cond
      (nil? t) {:ok false :error "Photos aren't showing on the TV"}
      (false? r) {:ok false :error "No video is showing"}
      :else {:ok true})))

(def ph-video-acts #{"/act/ph-seek" "/act/ph-start" "/act/ph-mute" "/act/ph-volume" "/act/ph-rotate"})

(def server-build
  "Changes on every server start. The Photos page reloads itself when it
   changes, on its next photo, so it never keeps old code after a deploy."
  (str (System/currentTimeMillis)))

(def ph-files-file
  "Settings for single photos and videos, by :rel: {rel {:rotate 90}}.
   Its own file, not state.edn, so it reads and edits easily by hand."
  (str data-dir "/photos.edn"))

(def ph-files
  (atom (try (read-string (slurp ph-files-file)) (catch Exception _ {}))))

(defn ph-rotate!
  "Turn what Photos shows a quarter turn clockwise, and remember it for that
   file (2026-10-19)."
  []
  (if-let [rel @ph-at]
    (let [r (mod (+ 90 (get-in @ph-files [rel :rotate] 0)) 360)]
      (swap! ph-files (fn [m] (if (zero? r) (update m rel dissoc :rotate) (assoc-in m [rel :rotate] r))))
      (swap! ph-files (fn [m] (if (empty? (get m rel)) (dissoc m rel) m)))
      (spit ph-files-file (str "{" (str/join "\n " (for [[k v] (sort-by key @ph-files)] (str (pr-str k) " " (pr-str v)))) "}\n"))
      (ph-show!)
      {:ok true :rotate r})
    {:ok false :error "Photos aren't showing on the TV"}))

(defn handler-15
  "handler-14, plus the video buttons on Photos (logged and stopping a
   conversion like any press), and /photos/now telling the TV page the
   person's volume for the next video."
  [req]
  (let [uri (:uri req)]
    (cond
      (ph-video-acts uri)
      (let [t0 (System/currentTimeMillis)
            q  (query req)]
        (reset! last-press t0)
        (when-let [c @converting] (signal! c "STOP") (swap! converting assoc :stopped true))
        (let [out (try (if (= uri "/act/ph-rotate") (ph-rotate!) (ph-video! (subs uri 5) q)) (catch Exception e {:ok false :error (ex-message e)}))
              args (for [[k v] (dissoc q :u)] (str (name k) "=" v))]
          (println (str/join " " (concat [(or (:u q) "-") (str "@" (:remote-addr req)) (subs uri 5)] args
                                         [(str (- (System/currentTimeMillis) t0) "ms") (if (:ok out) "ok" (str "FAILED: " (:error out)))])))
          (flush)
          (reply out)))
      (= "/photos/now" uri)
      (reply (let [_ (when (and (empty? @ph-index) photos-dir (.isDirectory ^java.io.File photos-dir))
                       ;; 2026-10-19: after a restart the list was empty until
                       ;; someone pressed Photos, so the TV said "No photos"
                       (index-photos!))
                   n (ph-now) v (get @person-volume @tv-who)]
               (cond-> (assoc n :build server-build) v (assoc :volume v)
                 (get-in @ph-files [(:rel n) :rotate]) (assoc :rotate (get-in @ph-files [(:rel n) :rotate])))))
      :else (handler-14 req))))

;; ---------------------------------------------------------------- queue
;; "Put it up on the tab" on the Oryx also sends the doc here, through
;; `bigscreen --quiet` (2026-11-08). Nothing changes on the TV: the page is
;; only kept in state.edn :pending-page, and the next switch to Reading opens it.

(defn handler-16
  "handler-15, plus /act/queue?url=: keep the page as :pending-page. A switch
   to Reading opens a pending page."
  [req]
  (let [uri (:uri req)
        q   (query req)]
    (cond
      (= "/act/queue" uri)
      (do (update-state! #(assoc % :pending-page (:url q)))
          (println (str "- @" (:remote-addr req) " queue url=" (:url q)))
          (flush)
          (reply {:ok true :queued true}))

      (and (= "/act/switch" uri) (= "page" (:to q)) (:pending-page (load-state)))
      (let [url (:pending-page (load-state))
            r   (handler-15 req)
            u   (user-of q)]
        (update-state! #(dissoc % :pending-page))
        (set-owner! "page" u)
        (set-opened! "page" u nil)
        (load-page! url 0)
        (println (str (or u "-") " @" (:remote-addr req) " opened the pending page " url))
        (flush)
        r)

      :else (handler-15 req))))

;; ---------------------------------------------------------------- music
;; A person's songs as a playlist (2026-11-09). When a song (YouTube category
;; Music) a person chose from the phone ends, the next song from their own
;; history plays, before YouTube's autoplay drifts off (into children's videos,
;; that day). "Next" is down the list as it stood when the run started
;; (`music-chain`): each song played moves to the top of the history, so the
;; live order would bounce between two songs. At the bottom it starts again
;; at the top. Anything that isn't Music ends as YouTube decides.

;; music-chain is defined beside loop-kind, above resume!, which starts a run.
(def music-last "The opened song as last seen: {:id :near-end? :at}." (atom nil))
(def music-busy (atom false))

(defn next-music!
  "Play the song after ended-id in user's chain, in tab t."
  [t user ended-id]
  (let [hist  (get-in (load-state) [:history user :yt])
        kind  (some #(when (= ended-id (:id %)) (loop-kind %)) hist)
        songs #(vec (keep (fn [w] (when (and kind (= kind (loop-kind w)) (not (:hidden w))) (:id w))) hist))
        chain (let [c @music-chain]
                (if (and c (= user (:user c)) (some #{ended-id} (:ids c))) c {:user user :ids (songs)}))
        ids   (:ids chain)
        i     (.indexOf ^java.util.List ids ended-id)
        ;; a loop of one plays that one again (2026-11-10)
        nxt   (when (>= i 0) (nth ids (mod (inc i) (count ids))))
        w     (when nxt (first (filter #(= nxt (:id %)) hist)))]
    (when w
      (reset! music-chain chain)
      (reset! music-last nil)
      (println "music: next for" user "-" (:title w))
      (set-owner! "yt" user)
      (set-opened! "yt" user nxt)
      (play-yt! t w))))

(defn music-tick! []
  (when (and (= "yt" @service) (not @music-busy))
    (when-let [{:keys [user] k :key} (get @opened "yt")]
      (let [song? (some #(and (= k (:id %)) (loop-kind %)) (get-in (load-state) [:history user :yt]))
            t     (when song? (yt-target))
            s     (when t (yt-do t "return ok?{id:(p.getVideoData()||{}).video_id,st:p.getPlayerState(),t:p.getCurrentTime(),d:p.getDuration()}:null"))
            ended (cond
                    (nil? s) false
                    (= k (:id s)) (= 0 (:st s))
                    ;; YouTube's autoplay already moved on from the song at its end
                    :else (let [m @music-last]
                            (and m (= k (:id m)) (:near-end? m)
                                 (< (- (System/currentTimeMillis) (:at m)) 20000))))]
        (when (and s (= k (:id s)))
          (reset! music-last {:id k :at (System/currentTimeMillis)
                              :near-end? (and (pos? (or (:d s) 0)) (>= (:t s) (- (:d s) 8)))}))
        (when ended
          (reset! music-busy true)
          (future (try (next-music! t user k)
                       (catch Exception e (println "music:" (ex-message e)))
                       (finally (reset! music-busy false)))))))))

;; ---------------------------------------------------------------- overview
;; GNOME opens in the Activities overview after login, so after a power cut
;; (the machine starts by itself on AC) the TV showed a row of app icons until
;; someone pressed the Windows key (2026-10-24). The tick closes it, unless the
;; TV computer's own keyboard or mouse was used in the last 2 minutes.

(defn gnome-shell-prop [& args]
  (try (:out (apply p/shell {:out :string :err :string :continue true
                             :extra-env {"XDG_RUNTIME_DIR" runtime-dir
                                         "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" runtime-dir "/bus")}}
                    "gdbus" "call" "--session" "--dest" "org.gnome.Shell" "--object-path" "/org/gnome/Shell"
                    "--method" args))
       (catch Exception _ nil)))

(defn overview-tick! []
  (when (and (some-> (gnome-shell-prop "org.freedesktop.DBus.Properties.Get" "org.gnome.Shell" "OverviewActive")
                     (str/includes? "true"))
             (not (some-> @last-touch (> (- (System/currentTimeMillis) (* 2 60 1000))))))
    (gnome-shell-prop "org.freedesktop.DBus.Properties.Set" "org.gnome.Shell" "OverviewActive" "<false>")
    (println "overview: closed it")))

;; ---------------------------------------------------------------- HDMI drops
;; The HDMI link to the TV drops for a few seconds (blue screen), often ~15s
;; after play following a break. Its sound output vanishes and comes back with
;; a new id, and YouTube/Netflix pause because their sound has nowhere to go.
;; The tick watches the HDMI sink; when it went away or changed while a video
;; was playing, and no phone pressed anything since, it presses play once the
;; sink is back (2026-10-22).

(defn current-player
  "The tab of the video service that's current, and how to ask/play it."
  []
  (case @service
    "yt" (when-let [t (yt-target)] {:t t :yt true})
    "rv" (when-let [t (rv-target)] {:t t :yt true})
    "nf" (when-let [t (first (filter (partial on-site? "netflix.com") (targets)))] {:t t})
    nil))

(defn player-playing? [{:keys [t yt]}]
  (boolean (if yt (yt-do t "return ok&&[1,3].includes(p.getPlayerState())")
               (player-do t "return !!(p&&!p.isPaused())"))))

(defn player-play! [{:keys [t yt]}]
  (if yt (yt-do t "if(ok)p.playVideo();return ok")
      (player-do t "if(p&&p.isPaused())p.play();return !!p")))

(def hdmi "{:id last sink id, :playing what the last tick saw, :armed {:at ms}}" (atom {}))

(defn hdmi-tick! []
  (let [id (hdmi-sink-id)
        {:keys [playing armed] old :id} @hdmi
        drop? (or (nil? id) (and old (not= id old)))]
    (cond
      ;; it went (or came back as a new one) while a video was playing
      (and drop? playing (not armed))
      (do (println "hdmi: sound output" (if id (str "changed " old " -> " id) "gone") "while playing")
          (swap! hdmi assoc :id id :armed {:at (System/currentTimeMillis)} :playing false)
          ;; back already: resume on the next tick
          )
      (and armed id)
      (let [pl (current-player)]
        (if (and pl (or (nil? @last-press) (< @last-press (:at armed))))
          (when-not (player-playing? pl)
            (Thread/sleep 1500)
            (player-play! pl)
            (println "hdmi: back, pressed play"))
          (println "hdmi: back, a phone pressed since, left alone"))
        (reset! hdmi {:id id :armed nil :playing (boolean (some-> pl player-playing?))}))
      :else
      (reset! hdmi {:id id :armed armed
                    :playing (boolean (when id (some-> (current-player) player-playing?)))}))))

;; ---------------------------------------------------------------- children
;; A children's video playing under a name that isn't a child's (autoplay, a
;; Recent tap, Up next) is paused at once, and the phone says why
;; (2026-11-14: Rica's name was picked to get Zyra a bright picture). A play
;; from the phone is refused before it starts ("yt-play"). Calm fish videos
;; are for everyone.

(defn kids-tick-nf!
  "Netflix's half of kids-tick! (2026-12-07): the show playing, from the
   player's own data."
  []
  (when-let [pl (current-player)]
    (when (player-playing? pl)
      (let [m (try (js (:t pl) nf-meta-js) (catch Exception _ nil))]
        (when (and m (kids? {:title (:title m) :show (:show m)})
                   (not (kids-fade-for? @tv-who "title" (:show m))))
          (player-do (:t pl) "if(p&&!p.isPaused())p.pause();return true")
          (reset! kids-block {:at (System/currentTimeMillis) :title (:title m)})
          (println "children: paused" (pr-str (:title m)) "under" (or @tv-who "-")))))))

(defn kids-tick! []
  (when (and (seq child-people) (= "nf" @service) (not (child-people @tv-who)))
    (kids-tick-nf!))
  (when (and (seq child-people) (= "yt" @service) (not (child-people @tv-who)))
    (when-let [pl (current-player)]
      (let [info (yt-do (:t pl) "return ok?{title:p.getVideoData().title,channel:p.getVideoData().author,d:p.getDuration(),playing:[1,3].includes(p.getPlayerState())}:null")]
        (when (and info (:playing info) (kids? info)
                   (not (fish? {:title (:title info) :dur-s (:d info)}))
                   (not (kids-fade-for? @tv-who "channel" (:channel info))))
          (yt-do (:t pl) "if(ok)p.pauseVideo();return ok")
          (reset! kids-block {:at (System/currentTimeMillis) :title (:title info)})
          (println "children: paused" (pr-str (:title info)) "under" (or @tv-who "-")))))))

;; ---------------------------------------------------------------- fade
;; For a person with :fade-min (ours: Zyra, 15 min, back after 45 min). Their
;; watching time is added up across videos (so starting a new one doesn't bring
;; the picture back) and the picture of every Netflix and YouTube tab is dimmed
;; to match (CSS filter on the video, so full screen too); the sound is not
;; touched. Calm fish videos (fish?) don't count and aren't dimmed. A break of
;; :reset-ms with nothing counting resets it. The clock is in memory only.



(defn fade-js [b]
  (str "(()=>{let s=document.getElementById('tvr-fade');"
       (if (< b 0.999)
         (str "if(!s){s=document.createElement('style');s.id='tvr-fade';document.documentElement.appendChild(s)}"
              "s.textContent='video{filter:brightness(" b ") !important;transition:filter 3s linear}';")
         "if(s)s.remove();")
       "return true})()"))

(defn fade-tick! []
  (let [now (System/currentTimeMillis)
        u   @tv-who
        cfg (or (get fade-people u)
                ;; the 🧒 press: Zyra's fade, for whoever is watching (2026-12-07)
                (when (and @kids-fade (= u (:user @kids-fade)))
                  (or (some fade-people child-people) {:fade-ms (* 15 60000) :reset-ms (* 45 60000)})))
        b   (if-not cfg
              1.0
              (let [pl     (current-player)
                    info   (when (and pl (:yt pl))
                             (yt-do (:t pl) "return ok?{title:p.getVideoData().title,d:p.getDuration()}:null"))
                    fish   (and info (fish? {:title (:title info) :dur-s (:d info)}))
                    counts (and pl (not fish) (player-playing? pl))
                    {:keys [watched last]} (get @fade-clock u {:watched 0 :last now})
                    watched (cond
                              counts (+ watched (min 5000 (- now (or last now))))
                              (> (- now (or last now)) (:reset-ms cfg)) 0
                              :else watched)]
                (swap! fade-clock assoc u {:watched watched :last (if counts now last)})
                ;; :stop-after-min: past black plus the stop time, the video is
                ;; paused, again each tick it plays, until the break (2026-12-25)
                (if (stopped? cfg watched)
                  (when counts
                    (try (if (:yt pl) (yt-do (:t pl) "if(ok)p.pauseVideo();return ok")
                             (player-do (:t pl) "if(p&&!p.isPaused())p.pause();return true"))
                         (catch Exception _ nil))
                    (when-not (@fade-stopped u)
                      (swap! fade-stopped conj u)
                      (println "stop:" u "after" (quot (:stop-ms cfg) 60000) "min dark")
                      (when (and @kids-fade (= u (:user @kids-fade)))
                        (update-state! #(assoc % :kids-fade-clock (get @fade-clock u))))))
                  (swap! fade-stopped disj u))
                ;; the held 🧒 fade: ended by its reset time with nothing on, and
                ;; its clock saved, so a restart picks it up (2026-12-16)
                (when (and @kids-fade (= u (:user @kids-fade)) (not (get fade-people u)))
                  (when (and (not counts) (> (- now (or last now)) (:reset-ms cfg)))
                    (end-kids-fade! "nothing on for the reset time")))
                (max 0.0 (- 1.0 (/ (double watched) (:fade-ms cfg))))))
        b   (/ (Math/round (* 100 b)) 100.0)]
    (when (or (< b 0.999) (not= b @fade-shown))
      (doseq [t (filter #(and (= "page" (:type %)) (or (on-site? "netflix.com" %) (on-site? "youtube.com" %))) (targets))]
        (try (js t (fade-js b)) (catch Exception _ nil))))
    (when (not= (quot (* 10 @fade-shown) 1) (quot (* 10 b) 1))
      (println "fade:" (or u "-") (str (Math/round (* 100 b)) "%"))
      ;; the held 🧒 fade's clock, saved at each 10% step for a restart (2026-12-16)
      (when (and @kids-fade (= u (:user @kids-fade)))
        (update-state! #(assoc % :kids-fade-clock (get @fade-clock u)))))
    (reset! fade-shown b)))

;; ---------------------------------------------------------------- switcher tag
;; Lost Switcher (2026-11-19): a Bluetooth "iTag" tag stuck to the TV's
;; switcher, at the address in config :switcher-tag. This computer holds a
;; connection to it all the time (BlueZ, through bluetoothctl and busctl), so
;; the phone's Beep and Stop are a plain request here (/tag?level=1 or 0): no
;; Bluetooth on the phone, so any phone and no pop-up. The tag sounds its own
;; alarm for ~15s whenever a connection drops, and it has no Link Loss service
;; to turn that off, so the connection is never let go on purpose. tag-tick!
;; (every 30s, in its own loop: a connect can take 20s) reconnects after a drop.

(def switcher-tag
  "The switcher tag's Bluetooth address (config :switcher-tag), or nil: no tag."
  (some-> (:switcher-tag config) str/upper-case))

(defn tag-run
  "Runs a command, giving up after ms: its output, or nil if it failed or hung."
  [ms & cmd]
  (try (let [pr (apply p/process {:out :string :err :string} cmd)
             r  (deref pr ms nil)]
         (if r
           (when (zero? (:exit r)) (:out r))
           (do (p/destroy-tree pr) nil)))
       (catch Exception _ nil)))

(defn tag-path [] (str "/org/bluez/hci0/dev_" (str/replace switcher-tag ":" "_")))

(defn tag-connected? []
  (= "b true" (some-> (tag-run 5000 "busctl" "get-property" "org.bluez" (tag-path)
                               "org.bluez.Device1" "Connected")
                      str/trim)))

(defn tag-alert-char
  "The D-Bus path of the tag's Alert Level (0x2a06) under Immediate Alert
   (0x1802), found by UUID, or nil while it isn't connected."
  []
  (let [uuid (fn [path iface] (or (some-> (tag-run 5000 "busctl" "get-property" "org.bluez" path iface "UUID")
                                          str/trim)
                                  ""))]
    (->> (some-> (tag-run 5000 "busctl" "tree" "org.bluez" "--list") str/split-lines)
         (filter #(re-find (re-pattern (str (tag-path) "/service[0-9a-f]+/char[0-9a-f]+$")) %))
         (filter #(and (str/includes? (uuid % "org.bluez.GattCharacteristic1") "00002a06")
                       (str/includes? (uuid (str/replace % #"/char[0-9a-f]+$" "") "org.bluez.GattService1")
                                      "00001802")))
         first)))

(def tag-char "The Alert Level's path while connected (tag-alert-char), else nil." (atom nil))
(def tag-up "Whether the last tag-tick! found the tag connected, for logging changes." (atom nil))

(defn tag-tick! []
  (let [up (or (tag-connected?)
               (do (reset! tag-char nil)
                   ;; BlueZ forgets an unpaired device it hasn't heard lately: scan first
                   (tag-run 15000 "bluetoothctl" "--timeout" "10" "scan" "le")
                   (tag-run 30000 "bluetoothctl" "--timeout" "20" "connect" switcher-tag)
                   (Thread/sleep 2000)
                   (tag-connected?)))]
    (when (not= up @tag-up)
      (println "switcher tag:" (if up "connected" "not found"))
      (flush))
    (reset! tag-up up)))

(defn tag-beep!
  "Sets the switcher tag's alert: level 1 beeps, 0 stops."
  [level]
  (cond
    (nil? switcher-tag) {:ok false :error "No switcher tag in config.edn (:switcher-tag)"}
    (not (tag-connected?)) {:ok false :error "The TV computer can't reach the switcher's tag right now"}
    :else
    (let [c (or @tag-char (reset! tag-char (tag-alert-char)))]
      (if (and c (tag-run 10000 "busctl" "call" "org.bluez" c "org.bluez.GattCharacteristic1"
                          "WriteValue" "aya{sv}" "1" (str level) "0"))
        {:ok true}
        (do (reset! tag-char nil)
            {:ok false :error "The switcher's tag didn't take it"})))))

(defn handler-17
  "handler-16, plus /tag?level=1 (beep) or 0 (stop): the switcher's tag,
   through this computer's Bluetooth. Logged like a press."
  [req]
  (if (= "/tag" (:uri req))
    (let [q (query req)
          r (tag-beep! (if (= "0" (:level q)) 0 1))]
      (println (str (or (:u q) "-") " @" (:remote-addr req) " tag level=" (:level q) " "
                    (if (:ok r) "ok" (str "FAILED: " (:error r)))))
      (flush)
      (reply r))
    (handler-16 req)))

(defn kids-add!
  "🧒 under ⋯ More (2026-12-07): what is on now is a children's video. YouTube
   adds its channel, Netflix its show. What is on fades from now (kids-fade),
   whatever the name; new plays of it follow the children's rules."
  []
  (let [pl (current-player)
        [kind nm] (case @service
                    "yt" ["channel" (some-> pl :t (yt-do "return ok?p.getVideoData().author:null"))]
                    "nf" ["title" (some-> pl :t (#(try (js % nf-meta-js) (catch Exception _ nil))) :show)]
                    [nil nil])]
    (if-let [added (and kind (add-kids! kind nm))]
      (do (println "children: added" kind (pr-str added) "- fading it for" (or @tv-who "-"))
          (start-kids-fade! {:user @tv-who :kind kind :name (str/lower-case added)})
          (try (fade-tick!) (catch Exception _ nil))
          {:ok true :added added :kind kind})
      {:ok false :error "Nothing on Netflix or YouTube to add"})))

(defn handler-18
  "handler-17, plus /act/kids-add: the 🧒 button. Logged like a press."
  [req]
  (if (= "/act/kids-add" (:uri req))
    (let [q (query req)
          r (kids-add!)]
      (println (str (or (:u q) "-") " @" (:remote-addr req) " kids-add "
                    (if (:ok r) (str "ok " (:kind r) " " (pr-str (:added r))) (str "FAILED: " (:error r)))))
      (flush)
      (reply r))
    (handler-17 req)))

;; ---------------------------------------------------------------- keep awake
;; The real cause of the "HDMI drops" (2026-10-22): GNOME blanks the screen
;; after 15 idle minutes, and phone presses aren't user input, so it blanked
;; mid-show (drops 15.2 min after the last press) and, once a press had woken
;; it, blanked again 15s later. A blank turns HDMI off: blue screen, the sound
;; output goes, the video pauses. Now GNOME is told the session isn't idle
;; (gnome-session-inhibit, held while it runs) while a video plays or within
;; 15 min of a press; otherwise it blanks as before.

;; The remote blanks the screen itself (2026-10-26). The inhibitor alone didn't
;; stop GNOME re-blanking 16s after a press woke the screen: with nobody at the
;; laptop's keyboard GNOME counts it idle for hours, and only real input resets
;; that (Mutter's ResetIdletime is testing-only). So GNOME's own blank is off
;; (org.gnome.desktop.session idle-delay 0, set on the TV) and this blanks the
;; screen after 15 min with nothing playing and no press; a press wakes it.

(def started-ms (System/currentTimeMillis))
(def blanked? "The remote blanked the screen and nothing has woken it since." (atom false))

(defn awake-tick! []
  (let [awake? (or (some-> (or @last-press started-ms) (> (- (System/currentTimeMillis) (* 15 60 1000))))
                   (boolean (some-> (current-player) player-playing?)))]
    (keep-awake! awake?)
    ;; Blanking is back since 2026-11-06: without it the signal never stopped,
    ;; so the TV never went to its own sleep (off 2026-10-27 to 11-06, after
    ;; the power-off blank lost the HDMI sound; wake-screen! now repairs that).
    (cond
      awake? (reset! blanked? false)
      (not @blanked?)
      (do (reset! blanked? true)
          (display-power! 3)
          (println "screen: blanked (15 min, nothing playing, no press)")))))

(defn -main []
  (server/run-server handler-18 {:port port :ip "0.0.0.0" :thread 8})
  (println "tvremote on port" port)
  (reset! last-saved (:watched (load-state) {}))
  (reset! last-saved-2 (into {} (for [[user m] (:watched-by (load-state))
                                      [svc w] m]
                                  [[user svc] w])))
  (reset! owner (:owner (load-state) {}))
  (reset! opened (:opened (load-state) {}))
  (reset! rv-id (:rv-id (load-state)))
  (reset! rl-id (:rl-id (load-state)))
  (reset! page-id (:page-id (load-state)))
  (reset! ph-id (:ph-id (load-state)))
  (reset! ph-at (:ph-at (load-state)))
  (reset! tv-who (:tv-who (load-state)))
  ;; a held 🧒 fade survives a restart, with how far it had got (2026-12-16)
  (when-let [c (and @kids-fade (:kids-fade-clock (load-state)))]
    (swap! fade-clock assoc (:user @kids-fade) (assoc c :last (System/currentTimeMillis))))
  (reset! convert-off-until (or (:convert-off-until (load-state)) 0))
  (reset! person-volume (or (:volume (load-state)) {}))
  (when (and input-lock? (:input-locked (load-state))) (lock-input!))
  (when input-lock? (watch-input!))
  (convert-videos!)
  (try (adopt-front-tab!) (catch Exception e (println "adopt-front-tab:" (ex-message e))))
  ;; no current person yet: the owner of what's showing
  (when-not @tv-who (reset! tv-who (get @owner (get {"rv" "page" "rl" "page"} @service @service))))
  ;; The one tick (2026-10-15): every 3s close YouTube's chat replay and deal
  ;; with Netflix's Still watching?, and every 5th tick (15s) save everyone's
  ;; place. One loop, not one per job.
  (future (loop [n 1]
            (Thread/sleep 3000)
            ;; Chrome or not: after a power cut it may not be started yet
            (try (overview-tick!) (catch Exception e (println "overview:" (ex-message e))))
            (when (chrome-up?)
              (try (hide-yt-chat!) (catch Exception _ nil))
              (try (hide-cursor-2!) (catch Exception _ nil))
              (try (idle-cursor!) (catch Exception _ nil))
              (try (code-tabs!) (catch Exception _ nil))
              (try (pv-guard!) (catch Exception _ nil))
              (try (photos-guard!) (catch Exception e (println "photos-guard:" (ex-message e))))
              (try (nf-dialog-tick!) (catch Exception e (println "nf-dialog:" (ex-message e))))
              (try (nf-still-watching!) (catch Exception e (println "nf-still-watching:" (ex-message e))))
              (try (hdmi-tick!) (catch Exception e (println "hdmi:" (ex-message e))))
              (try (awake-tick!) (catch Exception e (println "keep-awake:" (ex-message e))))
              (try (music-tick!) (catch Exception e (println "music:" (ex-message e))))
              (try (fade-tick!) (catch Exception e (println "fade:" (ex-message e))))
              (try (kids-tick!) (catch Exception e (println "children:" (ex-message e))))
              (when (zero? (mod n 5))
                (try (record-watching-2!)
                     (catch Exception e (println "record-watching:" (ex-message e))))
                (try (record-page-video!)
                     (catch Exception e (println "record-page-video:" (ex-message e))))))
            (recur (inc n))))
  ;; Lost Switcher: its own loop, since a connect can take 20s
  (when switcher-tag
    (future (loop []
              (try (tag-tick!) (catch Exception e (println "switcher tag:" (ex-message e))))
              (Thread/sleep 30000)
              (recur))))
  @(promise))

(when (= *file* (System/getProperty "babashka.file")) (-main))
