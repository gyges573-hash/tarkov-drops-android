// Runs the actual embedded campaign participant extractor with a minimal passive DOM fixture.
const fs = require('node:fs');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const source = fs.readFileSync('app/src/main/java/com/tarkovdrops/auto/webview/TwitchScripts.kt','utf8');
const classStart=source.indexOf('private const val CLASSIFY_GAME_FN = """')+'private const val CLASSIFY_GAME_FN = """'.length;
const classEnd=source.indexOf('"""',classStart);
const start=source.indexOf('(function() {',source.indexOf('fun checkTarkovCampaignJs('));
const end=source.indexOf('""".trimIndent()',start);
assert(start>=0&&end>start&&classEnd>classStart);
const template=source.slice(start,end);
const classifier=source.slice(classStart,classEnd);
class Element {
  constructor(tag,text='',attrs={},children=[]) { this.tagName=tag.toUpperCase(); this.text=text; this.attrs=attrs; this.children=children; children.forEach(c=>c.parentElement=this); }
  get innerText(){return [this.text,...this.children.map(x=>x.innerText)].filter(Boolean).join(' ')}
  getAttribute(k){return this.attrs[k]??null}
  click(){this.clicked=(this.clicked||0)+1;if(!this.attrs.noExpand)this.attrs['aria-expanded']='true';}
  querySelector(s){return this.querySelectorAll(s)[0]||null;}
  contains(other){return other===this || this.children.some(c=>c.contains(other))}
  querySelectorAll(sel) {
    const match=(x,s)=>{ if(s==='a[href]')return x.tagName==='A'&&!!x.attrs.href; if(s==='a[href*="/directory/category/"]')return x.tagName==='A'&&x.attrs.href?.includes('/directory/category/');if(s==='a[href*="/drops/campaigns/"]')return x.tagName==='A'&&x.attrs.href?.includes('/drops/campaigns/');if(s==='button[aria-expanded]')return x.tagName==='BUTTON'&&x.attrs['aria-expanded']!==undefined;if(s==='[role="button"][aria-expanded]')return x.attrs.role==='button'&&x.attrs['aria-expanded']!==undefined;if(s==='[role="heading"]')return x.attrs.role==='heading';return x.tagName===s.toUpperCase(); };
    const selectors=sel.split(',').map(x=>x.trim()); const out=[];const walk=x=>x.children.forEach(c=>{if(selectors.some(s=>match(c,s)))out.push(c);walk(c)});walk(this);return out;
  }
}
const a=(text,path)=>new Element('a',text,{href:path});
const gamePath='/directory/category/escape-from-tarkov?filter=drops';
const card=(id,links,{extra='',watch='Watch for 1 hour to earn Common',game='Escape from Tarkov',row='Go to participating live channels'}={})=>{
  const heading=new Element('h3','How to earn Drops');const instruction=new Element('p',row,{},links);
  return {heading,root:new Element('section',extra,id?{'data-campaign-id':id}:{},[new Element('h2',game),heading,instruction,new Element('p',watch)])};
};
function run(cards,state={},mode='eft',expand=false) {
  const main=new Element('main','',{},cards.map(c=>c.root));
  const script=template.replace('$safeMode',JSON.stringify(mode)).replace('$expandMatching',String(expand)).replace('$CLASSIFY_GAME_FN',classifier);
  const ctx={window:state,document:{querySelector:(s)=>s==='main'?main:null,body:main},location:{href:'https://www.twitch.tv/drops/campaigns',pathname:'/drops/campaigns'},URL};
  const result=JSON.parse(vm.runInNewContext(script,ctx));assert.equal(result.scanError,false);
  state.lastScopeUnresolved=result.participantScopeUnresolved;state.lastPageResult=result;return result.participantRules;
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
// Full scanner, rather than only hand-passed heading array: real Korean instruction label as a DIV,
// composite accordion button (title/game/date), two current cards, and paid-only card.
function koreanCard(id,game,links,watch,extra='') {
 const h=new Element('div','드롭 획득 방법:',{role:'heading'});
 const panel=new Element('div','',{role:'region'},[h,new Element('li','참여 중인 생방송 채널로 가세요',{},links),new Element('li',watch)]);
 const button=new Element('button',game+' · '+extra+' · 1월 3일 23:59',{'aria-expanded':'true'});
 return {heading:h,root:new Element('div','',id?{'data-campaign-id':id}:{},[button,panel])};
}
const currentState={__tarkovGqlCampaigns:[{id:'sub',gameKey:'eft',name:'Winter 26/27 Sub Reward',status:'ACTIVE',endAt:'2030-01-01T00:00:00Z'}]};
const paid=koreanCard('sub','Escape from Tarkov',[a('PaidHost','/paidhost')],'구독권 5개를 선물하세요','Winter 26/27 Sub Reward');
const general=koreanCard('daily','Escape from Tarkov',[a('참여 중인 생방송 채널로',gamePath)],'30분 동안 추가로 시청하고 Common 보상을 받으세요','Daily reward');
const named=koreanCard('extra','Escape from Tarkov',[a('BattlestateGames','/battlestategames'),a('HuntPremier','/huntpremier'),a('외 대상','/unlisted')],'1시간 동안 추가로 시청하고 Common 보상을 받으세요','Extra reward');
let current=run([paid,general,named],currentState);
assert.equal(current.length,2);assert.deepEqual(current.find(r=>r.campaignId==='extra').logins,['battlestategames','huntpremier']);
assert.equal(current.find(r=>r.campaignId==='daily').unrestricted,true);assert.equal(currentState.lastPageResult.eftActive,true);assert.equal(currentState.lastPageResult.gqlUnknownCount,1);
assert.notEqual(currentState.lastPageResult.eftTitle,'Winter 26/27 Sub Reward');
const paidState={__tarkovGqlCampaigns:currentState.__tarkovGqlCampaigns};assert.deepEqual(run([paid],paidState),[]);assert.equal(paidState.lastPageResult.active,false);assert.equal(paidState.lastPageResult.domNonWatchCount,1);assert.equal(paidState.lastPageResult.participantScopeUnresolved,false);
const unknownState={};const unknown=koreanCard('unknown','Escape from Tarkov',[a('UnknownHost','/unknownhost')],'보상 정보 불러오는 중','Loading');
assert.deepEqual(run([unknown],unknownState),[]);assert.equal(unknownState.lastPageResult.domNonWatchCount,0);assert.equal(unknownState.lastPageResult.participantScopeUnresolved,true);
// Never borrow Arena/other game's scope or click unrelated folded cards.
const arena=koreanCard('arena','Escape from Tarkov: Arena',[a('ArenaHost','/arenahost')],'1시간 시청하세요','Arena reward');
assert.deepEqual(run([arena,named],{},'eft').flatMap(r=>r.logins),['battlestategames','huntpremier']);
assert.deepEqual(run([arena,named],{},'arena').flatMap(r=>r.logins),['arenahost']);
const foldedTarget=new Element('button','Escape from Tarkov · Daily',{'aria-expanded':'false',noExpand:true});
const foldedForeign=new Element('button','Valorant · reward',{'aria-expanded':'false',noExpand:true});
const foldedState={};const foldedCards=[{root:new Element('div','',{},[foldedTarget])},{root:new Element('div','',{},[foldedForeign])}];
run(foldedCards,foldedState,'eft',true);run(foldedCards,foldedState,'eft',true);assert.equal(foldedTarget.clicked,1);assert.equal(foldedForeign.clicked||0,0);assert.equal(foldedState.lastPageResult.participantScopeUnresolved,true);
// Same-title daily + named cards with independent IDs and a third mixed reward.
const ids={day:'866e604b-c43b-4213-9a9f-3f0290502aa0',named:'a93e191c-b866-427c-8b15-845c82a2501f',sub:'a4acf14d-9ecc-4689-abee-b3eb9601c99e'};
const mix=koreanCard(ids.sub,'Escape from Tarkov',[a('참여 중인 생방송 채널로',gamePath)],'15분 동안 추가로 시청하고 보상을 받으세요 · 구독권 5개 선물','Winter 26/27 Sub Reward');
const daily=koreanCard(ids.day,'Escape from Tarkov',[a('참여 중인 생방송 채널로',gamePath)],'30분 동안 추가로 시청하고 Common 보상을 받으세요','Winter Drops day 7');
const special=koreanCard(ids.named,'Escape from Tarkov',[a('BattlestateGames','/battlestategames'),a('HuntPremier','/huntpremier'),a('and more','/hiddenmore'),a('더보기','/hiddenkr')],'1시간 동안 추가로 시청하고 Common 보상을 받으세요','Winter Drops day 7');
special.heading.text='드롭 받는 방법';special.root.children[0].tagName='DIV';special.root.children[0].attrs.role='button';
const mixedGql={id:ids.sub,gameKey:'eft',name:'Winter 26/27 Sub Reward',status:'ACTIVE',endAt:'2030-01-01T00:00:00Z',timeBasedDrops:[{requiredMinutesWatched:15,requiredSubs:0,self:{currentMinutesWatched:0}},{requiredMinutesWatched:15,requiredSubs:5,self:{currentMinutesWatched:0}}]};
const mixedState={__tarkovGqlCampaigns:[mixedGql]};const three=run([mix,daily,special],mixedState);
assert.equal(three.length,3);assert.deepEqual(three.find(r=>r.campaignId===ids.named).logins,['battlestategames','huntpremier']);assert.equal(mixedState.lastPageResult.gqlWatchableCount,1);
mixedGql.timeBasedDrops[0].self={currentMinutesWatched:15,isClaimed:true};const completeMixed={__tarkovGqlCampaigns:[mixedGql]};run([mix],completeMixed);assert.equal(completeMixed.lastPageResult.active,false);assert.deepEqual(completeMixed.lastPageResult.endTimeTexts,[]);
const singular=card('singular',[a('FutureHost','/futurehost'),a('more','/hidden')],{row:'Go to a participating live channel'});singular.heading.text='How to Earn the Drop:';
assert.deepEqual(run([singular])[0].logins,['futurehost']);
console.log('DOM fixture PASS: independently scoped general/named, ignored others/category/hidden/foreign links, paid/claimed/expired, future/unbound Korean, no watch-time evidence.');
