// Runs the actual embedded campaign participant extractor with a minimal passive DOM fixture.
const fs = require('node:fs');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const source = fs.readFileSync('app/src/main/java/com/tarkovdrops/auto/webview/TwitchScripts.kt','utf8');
const start = source.indexOf('            const usedInstructionRows = new Set();');
const end = source.indexOf('            if (targetMode ===', start);
assert(start >= 0 && end > start);
const script = source.slice(start,end);
class Element {
  constructor(tag,text='',attrs={},children=[]) { this.tagName=tag.toUpperCase(); this.text=text; this.attrs=attrs; this.children=children; children.forEach(c=>c.parentElement=this); }
  get innerText(){return [this.text,...this.children.map(x=>x.innerText)].filter(Boolean).join(' ')}
  getAttribute(k){return this.attrs[k]??null}
  contains(other){return other===this || this.children.some(c=>c.contains(other))}
  querySelectorAll(sel) {
    const match=(x,s)=>{ if(s==='a[href]')return x.tagName==='A'&&!!x.attrs.href; if(s==='a[href*="/directory/category/"]')return x.tagName==='A'&&x.attrs.href?.includes('/directory/category/');if(s==='a[href*="/drops/campaigns/"]')return x.tagName==='A'&&x.attrs.href?.includes('/drops/campaigns/');if(s==='button[aria-expanded]')return x.tagName==='BUTTON'&&x.attrs['aria-expanded']!==undefined;if(s==='[role="heading"]')return x.attrs.role==='heading';return x.tagName===s.toUpperCase(); };
    const selectors=sel.split(','); const out=[];const walk=x=>x.children.forEach(c=>{if(selectors.some(s=>match(c,s)))out.push(c);walk(c)});walk(this);return out;
  }
}
const a=(text,path)=>new Element('a',text,{href:path});
const gamePath='/directory/category/escape-from-tarkov?filter=drops';
const card=(id,links,{extra='',watch='Watch for 1 hour to earn Common',game='Escape from Tarkov',row='Go to participating live channels'}={})=>{
  const heading=new Element('h3','How to earn Drops');const instruction=new Element('p',row,{},links);
  return {heading,root:new Element('section',extra,id?{'data-campaign-id':id}:{},[new Element('h2',game),heading,instruction,new Element('p',watch)])};
};
function run(cards, state={}) {
  const main=new Element('main','',{},cards.map(c=>c.root));
  const out={participantRules:[]};
  const ctx={main,participantHeadings:cards.map(c=>c.heading),targetMode:'eft',out,window:state,location:{href:'https://www.twitch.tv/drops/campaigns'},URL,
    matchesMode:(g,m)=>g===m,classifyGame:(href,text)=>/escape.from.tarkov/i.test(href+' '+text)?'eft':'other'};
  vm.runInNewContext(script,ctx);state.lastScopeUnresolved=out.participantScopeUnresolved;return JSON.parse(JSON.stringify(out.participantRules));
}
let rules=run([card('general',[a('participating live channels',gamePath)]),card('extra',[a('BattlestateGames','/battlestategames'),a('HuntPremier','/huntpremier'),a('and others','/unlisted'),a('other category',gamePath),a('','/hidden'),a('External','https://elsewhere.example/external')]),card('paid',[a('PaidHost','/paidhost')],{extra:'Gift 5 subscriptions',watch:'Gift subscriptions to earn a reward'}),card('expired',[a('ExpiredHost','/expiredhost')],{extra:'Campaign ended'}),card('claimed',[a('ClaimedHost','/claimedhost')],{extra:'All rewards claimed'})]);
assert.equal(rules.length,2);assert.deepEqual(rules.find(r=>r.campaignId==='general').logins,[]);assert.equal(rules.find(r=>r.campaignId==='general').unrestricted,true);
assert.deepEqual(rules.find(r=>r.campaignId==='extra').logins,['battlestategames','huntpremier']);assert.equal(rules.find(r=>r.campaignId==='extra').unrestricted,false);
rules=run([card('',[a('FutureHost \uc678 \ub300\uc0c1','/futurehost'),a('\uc678 \ub300\uc0c1','/hidden'),a('Wrong Label','/wronglogin')],{watch:'1\uc2dc\uac04 \ub3d9\uc548 \ucd94\uac00\ub85c \uc2dc\uccad',row:'\ucc38\uc5ec \uc911\uc778'})]);
assert.equal(rules.length,1);assert.deepEqual(rules[0].logins,['futurehost']);assert.equal(rules[0].campaignId,'');assert.match(rules[0].scopeKey,/^row:/);
assert.deepEqual(run([card('generic',[a('and others',gamePath)],{row:'Go to participating live channels and others'})]),[]);
assert.deepEqual(run([card('notwatchable',[a('Nobody','/nobody')],{watch:'Collect item'})]),[]);
const state={}; const dynamic=card('',[a('OldHost','/oldhost')]);
assert.deepEqual(run([dynamic],state)[0].logins,['oldhost']);
const instruction=dynamic.root.children[2]; instruction.children=[a('NewHost','/newhost')];instruction.children[0].parentElement=instruction;
assert.deepEqual(run([dynamic],state)[0].logins,['newhost']);
assert.equal(run([dynamic],state).length,1);

// Mixed watch/subscription rewards remain watchable; only explicit named links qualify.
rules=run([card('mixed',[a('MixedHost','/mixedhost')],{extra:'Gift 2 subscriptions'})]);
assert.deepEqual(rules[0].logins,['mixedhost']);
rules=run([card('localized',[a('\ud55c\uae00\ub2c9\ub124\uc784','/korean_login'),a('participating live channels',gamePath)])]);
assert.deepEqual(rules[0].logins,['korean_login']);assert.equal(rules[0].unrestricted,false);
const unresolvedState={};
assert.deepEqual(run([card('unverified',[a('Wrong Label','/wronglogin'),a('participating live channels',gamePath)])],unresolvedState),[]);
assert.equal(unresolvedState.lastScopeUnresolved,true);
assert.deepEqual(run([card('genericKr',[a('\uc5ec\uae30','/hidden'),a('participating live channels',gamePath)])],{}),[]);
const multi=card('multi',[a('HostOne','/hostone')]);
multi.root.children.splice(3,0,new Element('p','Go to participating live channels',{},[a('HostTwo','/hosttwo')]));
multi.root.children[3].parentElement=multi.root;
assert.deepEqual(run([multi])[0].logins,['hostone','hosttwo']);
const foreign=card('foreign',[a('ForeignHost','/foreignhost'),a('Valorant','/directory/category/valorant')],{game:'Valorant'});
const folded=new Element('section','',{'data-campaign-id':'eftfolded'},[new Element('h2','Escape from Tarkov'),a('Tarkov',gamePath)]);
const wrapper=new Element('div','',{},[foreign.root,folded]);
assert.deepEqual(run([{heading:foreign.heading,root:wrapper}]),[]);
const foreignNoCategory=card('foreign2',[a('ForeignHost','/foreignhost')],{game:'Valorant'});
assert.deepEqual(run([{heading:foreignNoCategory.heading,root:new Element('div','',{},[foreignNoCategory.root,folded])}]),[]);
// An ARIA region is the body, not the enclosing campaign card. Header may be a sibling.
const ariaHeading=new Element('h3','How to earn Drops');
const ariaPanel=new Element('section','',{role:'region'},[ariaHeading,new Element('p','Go to participating live channels',{},[a('AriaHost','/ariahost')]),new Element('p','Watch for 1 hour to earn Common')]);
const ariaCard=new Element('div','',{},[new Element('button','Escape from Tarkov',{'aria-expanded':'true'}),ariaPanel]);
assert.deepEqual(run([{heading:ariaHeading,root:ariaCard}])[0].logins,['ariahost']);
// A plain foreign card cannot inherit the category of its collapsed sibling.
const foreignHeading=new Element('h3','How to earn Drops');
const foreignPanel=new Element('div','',{},[foreignHeading,new Element('p','Go to participating live channels',{},[a('AlienHost','/alienhost')]),new Element('p','Watch for 1 hour to earn Common')]);
const foldedEft=new Element('div','',{},[new Element('button','Escape from Tarkov',{'aria-expanded':'false'}),a('Tarkov',gamePath)]);
const mixedWrapper=new Element('div','',{},[foreignPanel,foldedEft]);
const unknownMixed={};
assert.deepEqual(run([{heading:foreignHeading,root:mixedWrapper}],unknownMixed),[]);
assert.equal(unknownMixed.lastScopeUnresolved,true);
const foreignCard=new Element('div','',{},[new Element('button','Valorant',{'aria-expanded':'true'}),foreignPanel]);
assert.deepEqual(run([{heading:foreignHeading,root:new Element('div','',{},[foreignCard,foldedEft])}]),[]);
console.log('DOM fixture PASS: independently scoped general/named, ignored others/category/hidden/foreign links, paid/claimed/expired, future/unbound Korean, no watch-time evidence.');
