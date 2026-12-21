#!/usr/bin/env node
// Code boxes with language tabs (2026-12-19): code-tabs-js in tvremote.clj
// presses the first preferred language's tab in each box, on a small fake DOM.
// Run: node test/code_tabs.js
const fs=require('fs'),path=require('path');
const clj=fs.readFileSync(path.join(__dirname,'..','tvremote.clj'),'utf8');
const src=JSON.parse('"'+clj.match(/\(def code-tabs-js\n  "[^"]*"\n  "((?:[^"\\]|\\.)*)"\)/)[1].replace(/\n/g,'\\n')+'"');
let tests=0,checks=0,fails=0;
const check=(what,got,exp)=>{checks++;if(got!==exp){fails++;console.log('FAIL',what,'got',got,'want',exp);}};

const TABS=['BUTTON','LI','LABEL','A'];
class El{
  constructor(tag,attrs={},text='',kids=[]){this.tagName=tag;this.attrs=attrs;this.text=text;this.children=[];this.parentElement=null;
    this.dataset={};this.className=attrs.class||'';this.clicks=0;kids.forEach(k=>{k.parentElement=this;this.children.push(k);});}
  getAttribute(a){return a in this.attrs?this.attrs[a]:null;}
  get textContent(){return this.text+this.children.map(c=>c.textContent).join('');}
  matches(sel){return sel.split(',').some(s=>s==='[role=tab]'?this.attrs.role==='tab':s.toUpperCase()===this.tagName);}
  closest(sel){for(let e=this;e;e=e.parentElement)if(e.matches(sel))return e;return null;}
  all(){return this.children.flatMap(c=>[c,...c.all()]);}
  querySelectorAll(sel){return this.all().filter(e=>e.matches(sel));}
  dispatchEvent(){}
  click(){this.clicks++;}
}
const run=(root,prefs)=>{const document={querySelectorAll:s=>root.querySelectorAll(s)};
  return new Function('document','MouseEvent','window','return ('+src+')')(document,function(){},{})(prefs);};
const box=(...tabs)=>{const bs=tabs.map(([t,on])=>new El('BUTTON',on?{'aria-pressed':'true'}:{},t));
  return {bs,el:new El('DIV',{},'',[new El('DIV',{},'',bs),new El('PRE',{},'',[new El('CODE',{},'(+ 1 2)')])])};};

tests++;{const b=box(['Superficie',true],['Clojure']);const root=new El('BODY',{},'',[b.el]);
  check('presses Clojure',run(root,['Clojure','Java','JavaScript']),1);check('Clojure clicked',b.bs[1].clicks,1);
  check('once only',run(root,['Clojure','Java','JavaScript']),0);}
tests++;{const b=box(['JavaScript',true],['Java'],['Python']);const root=new El('BODY',{},'',[b.el]);
  run(root,['Clojure','Java','JavaScript']);check('Java, not JavaScript',b.bs[1].clicks,1);check('JavaScript left',b.bs[0].clicks,0);}
tests++;{const b=box(['Python',true],['JS']);const root=new El('BODY',{},'',[b.el]);
  run(root,['Clojure','Java','JavaScript']);check('JS counts as JavaScript',b.bs[1].clicks,1);}
tests++;{const b=box(['Clojure',true],['Java']);const root=new El('BODY',{},'',[b.el]);
  check('already on Clojure: no press',run(root,['Clojure','Java']),0);check('Java untouched',b.bs[1].clicks,0);}
tests++;{const a=new El('A',{href:'#java'},'Java');const root=new El('BODY',{},'',[new El('DIV',{},'',[new El('P',{},'',[a]),new El('PRE',{},'',[new El('CODE',{},'x')])])]);
  check('a lone Java link is not a box',run(root,['Java']),0);check('link not clicked',a.clicks,0);}
tests++;{const b=box(['Python',true],['Ruby']);const root=new El('BODY',{},'',[b.el]);
  check('no preferred language: left alone',run(root,['Clojure','Java','JavaScript']),0);}
console.log(tests+' tests, '+checks+' checks, '+fails+' failing');
process.exit(fails?1:0);
