# TV Remote: handover (2026-12-01)

From the session "TV Remote" (id 672d725a-6894-4f61-a5fb-f537f3d2e096), started 18 Nov.

## Command

```
cd /home/chris/code/tvremote && claude-edgewood
```

<button data-handover="command" onclick="var b=this,e=b.closest('p')||b;do{e=e.previousElementSibling}while(e&&e.tagName!=='PRE');var t=new Date(),p=function(n){return String(n).padStart(2,'0')},s=t.getFullYear()+'-'+p(t.getMonth()+1)+'-'+p(t.getDate())+' '+p(t.getHours())+':'+p(t.getMinutes());navigator.clipboard.writeText(e.innerText).then(function(){localStorage.setItem('handover-pressed:'+location.pathname+':command',s);b.nextElementSibling.textContent=' pressed '+s})">⧉ Copy command</button><span></span>

## Prompt

```
Carry on with the TV remote (~/code/tvremote). Read /TVREMOTE.md first: it is the record for all of this.

Recent changes, all deployed to the media machine (rica@192.168.0.107):
- Reading: Back to page greyed unless a link shows; ✥ Shift compass; "▶ Play this page's video" for a page's own video (Substack), with sound, place saved; Substack's muted preview paused.
- Pointer: hidden on Netflix, YouTube and Reading, and parked at the top middle (pointernudge.py, an absolute uinput device; /dev/uinput opened to the input group by a udev rule).
- Netflix: M7500 (pause_timeout) shown on the phone, and ⏯ reloads and plays; each person's Netflix profile (config.edn on the TV: Chris, Rica, Jasmine -> Christopher; Zyra -> Kids) switched to before a Netflix action.
- Media machine: kdump on (256 MB, panic=10). Now on the cable only: eno1 fixed at 192.168.0.107, Wi-Fi autoconnect off, wifi-watchdog left on as fallback. The router (TP-Link TL-WR840N, 192.168.0.1, still the factory admin login) reserves 192.168.0.107 for the cable (EC:F4:BB:3B:A5:62).

Still to see on the real TV: the Netflix profile switch for Zyra, a real M7500 recovery, the pointer parking on YouTube and Reading, and the Substack play button. The "Not connected" drops should be gone now the media machine is on the cable: check with Chris.

Helpers for the TV's Chrome over an ssh tunnel (port 9333 -> the TV's 9222): /probes/cdp-tv.cjs (evaluate), /probes/shot.cjs (screenshot), /probes/move.cjs (mouse move).

Handover from session 672d725a-6894-4f61-a5fb-f537f3d2e096.
```

<button data-handover="prompt" onclick="var b=this,e=b.closest('p')||b;do{e=e.previousElementSibling}while(e&&e.tagName!=='PRE');var t=new Date(),p=function(n){return String(n).padStart(2,'0')},s=t.getFullYear()+'-'+p(t.getMonth()+1)+'-'+p(t.getDate())+' '+p(t.getHours())+':'+p(t.getMinutes()),c=localStorage.getItem('handover-pressed:'+location.pathname+':command'),x=e.innerText.replace(/\s+$/,'')+(c?' Command copied '+c+'.':'');navigator.clipboard.writeText(x).then(function(){localStorage.setItem('handover-pressed:'+location.pathname+':prompt',s);b.nextElementSibling.textContent=' pressed '+s})">⧉ Copy prompt</button><span></span>

<script>document.querySelectorAll('button[data-handover]').forEach(function(b){var s=localStorage.getItem('handover-pressed:'+location.pathname+':'+b.dataset.handover);if(s)b.nextElementSibling.textContent=' pressed '+s})</script>
