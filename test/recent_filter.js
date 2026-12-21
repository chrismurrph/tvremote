#!/usr/bin/env node
// Recent's control on its own line (2026-12-21): YouTube Off / Music / Other
// (nothing ticked = everything, the default), Netflix Off / On (default On),
// Reading none. The choice comes from /status recent-filter {yt nf}; a change
// is sent to the TV and Recent drawn again. Run: node test/recent_filter.js
const fs=require('fs'),path=require('path');
const html=fs.readFileSync(path.join(__dirname,'..','tvremote.html'),'utf8');
const src=html.match(/var recentKey='',recentSvc=null;[\s\S]*?\n(?=function forget\()/)[0];
let tests=0,checks=0,fails=0;
const check=(what,got,exp)=>{checks++;if(got!==exp){fails++;console.log('FAIL',what,'got',JSON.stringify(got),'want',JSON.stringify(exp));}};
const box={innerHTML:''};const document={getElementById:id=>id==='recent'?box:{style:{}}};
const calls=[];let polled=0;
const call=p=>{calls.push(p);return Promise.resolve({ok:true});};
const poll=()=>{polled++;};
const esc=x=>String(x);
const f=new Function('document','call','poll','esc','msg',
  'var who="rica";'+src+';return {renderRecent:renderRecent,recentPage:recentPage,setRecentFilter:typeof setRecentFilter==="function"?setRecentFilter:null}')
  (document,call,poll,esc,()=>{});
const items=n=>Array.from({length:n},(_,i)=>({title:'Item '+i,key:'k'+i,sub:'x'}));
const radios=()=>(box.innerHTML.match(/<input type="radio" name="rfilter"[^>]*>/g)||[]);
const values=()=>radios().map(r=>r.match(/value="(\w+)"/)[1]).join(',');
const checked=()=>{const r=radios().find(x=>/ checked/.test(x));return r?r.match(/value="(\w+)"/)[1]:null;};
const st=(r,yt,nf)=>({recent:r,'recent-filter':{yt:yt,nf:nf}});

tests++;
f.renderRecent(st(items(3),'music','on'),'yt');
check('YouTube: Off, Music, Other',values(),'off,music,other');
check('YouTube: the choice from status is ticked',checked(),'music');
check('on the same line as Recent',/<h2[^>]*>Recent[\s\S]*?name="rfilter"[\s\S]*?<\/h2>/.test(box.innerHTML),true);
f.renderRecent(st(items(3),'all','on'),'yt');
check('YouTube default: nothing ticked, the list shows',checked(),null);
check('YouTube default: the list shows',/Item 0/.test(box.innerHTML),true);

tests++;
f.renderRecent(st(items(2),'all','on'),'nf');
check('Netflix: Off, On',values(),'off,on');
check('Netflix: On ticked',checked(),'on');
f.renderRecent(st([],'all','off'),'nf');
check('Netflix Off: the line stays, with Off ticked',checked(),'off');
check('Netflix Off: no list',/Item/.test(box.innerHTML),false);

tests++;
f.renderRecent({recent:[{title:'A page',key:'p'}],'recent-filter':{yt:'music',nf:'off'}},'page');
check('Reading: no control',radios().length,0);
check('Reading: list as before',/A page/.test(box.innerHTML),true);

tests++;
f.renderRecent(st([],'music','on'),'yt');
check('YouTube Music with nothing: the line stays',radios().length,3);
check('YouTube Music with nothing: says so',/Nothing here/.test(box.innerHTML),true);
f.renderRecent(st([],'off','on'),'yt');
check('YouTube Off: the line stays, Off ticked',checked(),'off');
check('YouTube Off: no "Nothing here", it is meant',/Nothing here/.test(box.innerHTML),false);
f.renderRecent(st([],'all','on'),'yt');
check('YouTube default with no history: nothing shown, as before',box.innerHTML,'');

tests++;
check('a function changes it',typeof f.setRecentFilter,'function');
if(f.setRecentFilter){
  f.renderRecent(st(items(3),'all','on'),'yt');
  f.setRecentFilter('other');
  check('sent to the TV for YouTube',calls[calls.length-1],'recent-filter?svc=yt&v=other');
  check('ticked at once',checked(),'other');
  f.renderRecent(st(items(3),'other','on'),'nf');
  f.setRecentFilter('off');
  check('sent to the TV for Netflix',calls[calls.length-1],'recent-filter?svc=nf&v=off');
}
f.renderRecent(st(items(9),'music','on'),'yt');f.recentPage(6);
check('Older page: the control is still there and ticked',checked(),'music');

Promise.resolve().then(()=>Promise.resolve()).then(()=>{
  tests++;check('Recent asked for again after the change',polled>0,true);
  console.log(tests+' tests, '+checks+' checks, '+fails+' failing');
  process.exit(fails?1:0);});
