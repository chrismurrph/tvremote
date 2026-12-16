#!/usr/bin/env node
// 🧒 This is a children's video, under ⋯ More (2026-12-07): shown only while
// something is on Netflix or YouTube, and it calls kids-add.
// Run: node test/kids_button.js
const fs=require('fs'),path=require('path');
const html=fs.readFileSync(path.join(__dirname,'..','tvremote.html'),'utf8');
const src=html.match(/function setKidsRow\(s\)\{.*\n/)[0];
let tests=0,checks=0,fails=0;
const check=(what,got,exp)=>{checks++;if(got!==exp){fails++;console.log('FAIL',what,'got',got,'want',exp);}};
const els={};const document={getElementById:id=>els[id]||(els[id]={style:{}})};
const setKidsRow=new Function('document',src+';return setKidsRow')(document);
tests++;
setKidsRow({service:'nf',url:'https://www.netflix.com/watch/82658317'});check('Netflix playing: shown',els.kidsrow.style.display,'');
setKidsRow({service:'yt',url:'https://www.youtube.com/watch?v=abcdefghijk'});check('YouTube playing: shown',els.kidsrow.style.display,'');
setKidsRow({service:'nf',url:'https://www.netflix.com/browse'});check('Netflix browsing: hidden',els.kidsrow.style.display,'none');
setKidsRow({service:'page',url:'https://www.youtube.com/watch?v=abcdefghijk'});check('Reading: hidden',els.kidsrow.style.display,'none');
setKidsRow({});check('nothing said: hidden',els.kidsrow.style.display,'none');
tests++;
const more=html.match(/<details id="more">[\s\S]*?<\/details>/)[0];
check('inside ⋯ More',more.includes('id="kidsrow"'),true);
check('calls kids-add',/call\('kids-add'\)/.test(html.match(/function kidsAdd\(b\)\{[\s\S]*?\n(?=\S)/)[0]),true);
check('called from poll',/setKidsRow\(s\)/.test(html.match(/function poll\(\)\{[\s\S]*?\n(?=\S)/)[0]),true);
tests++;
setKidsRow({service:'yt',url:'https://www.youtube.com/watch?v=abcdefghijk','kids-marked':true});
check('marked: label',els.kidsbtn.textContent,'✓ Marked as children\'s video');check('marked: greyed',els.kidsbtn.disabled,true);
setKidsRow({service:'yt',url:'https://www.youtube.com/watch?v=abcdefghijk'});
check('not marked: label',els.kidsbtn.textContent,'🧒 This is a children\'s video');check('not marked: pressable',els.kidsbtn.disabled,false);
console.log(tests+' tests, '+checks+' checks, '+fails+' failing');
process.exit(fails?1:0);
