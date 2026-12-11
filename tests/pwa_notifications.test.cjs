const {test}=require('node:test');
const assert=require('node:assert/strict');
const vm=require('node:vm');
const fs=require('node:fs');
const source=fs.readFileSync(require('node:path').join(__dirname,'../server/web/sw.js'),'utf8');

function worker({unread=3,offline=false,unauthorized=false,badge=true}={}){
  const handlers={},notifications=[],badges=[],messages=[],requests=[],focused=[];
  const window={url:'https://familychat.test/app/',focus:async()=>focused.push(true),postMessage:m=>messages.push(m.type)};
  const clients={matchAll:async()=>[window],openWindow:async()=>assert.fail('Expected existing window')};
  vm.runInNewContext(source,{
    self:{addEventListener:(name,fn)=>handlers[name]=fn,registration:{showNotification:async(title,options)=>notifications.push({title,...options})}},
    clients, URL, AbortController, setTimeout, clearTimeout,
    navigator:badge?{setAppBadge:async n=>badges.push(n),clearAppBadge:async()=>badges.push(0)}:{},
    fetch:async(path,options)=>{requests.push({path,options});if(offline)throw Error('offline');return {ok:!unauthorized,status:unauthorized?401:200,json:async()=>({unread})}}
  });
  async function dispatch(name,data){let pending;handlers[name]({...data,waitUntil:p=>pending=p});await pending}
  return {notifications,badges,messages,requests,focused,
    push:data=>dispatch('push',{data:{json:()=>data}}),
    click:()=>dispatch('notificationclick',{notification:{close(){}}})};
}

test('push displays native notification, synchronizes exact badge and alerts the open app',async()=>{
  const w=worker({unread:4});
  await w.push({important:true,mid:10,uid:2,unread:3});
  await w.push({important:false,mid:11,uid:2,unread:4});
  assert.deepEqual(w.badges,[4,4]);
  assert.deepEqual(w.notifications.map(n=>n.tag),['familychat-message-10','familychat-message-11']);
  assert.match(w.notifications[0].title,/Resposta solicitada/);
  assert.deepEqual(w.messages,['familychat-push','familychat-push']);
  assert.equal(w.requests[0].path,'/v1/unread');
  assert.equal(w.requests[0].options.headers['X-FamilyChat-Uid'],'2');
  await w.click();
  assert.equal(w.focused.length,1);
  assert.equal(w.messages.length,3);
});

test('read count zero clears the app icon badge',async()=>{
  const w=worker({unread:0});
  await w.push({mid:12,uid:2,unread:1});
  assert.deepEqual(w.badges,[0]);
});

test('network failure uses the server push snapshot, without suppressing notification',async()=>{
  const w=worker({offline:true});
  await w.push({mid:13,uid:2,unread:5});
  assert.deepEqual(w.badges,[5]);
  assert.equal(w.notifications.length,1);
});

test('revoked or changed account does not set badge from an old push',async()=>{
  const w=worker({unauthorized:true});
  await w.push({mid:14,uid:2,unread:7});
  assert.deepEqual(w.badges,[]);
});

test('browsers without Badging API still show the system notification',async()=>{
  const w=worker({badge:false});
  await w.push({mid:15,uid:2,unread:1});
  assert.equal(w.notifications.length,1);
  assert.deepEqual(w.messages,['familychat-push']);
});

test('service worker uses shell cache version 190 and caches e2ee.js',()=>{
  assert.match(source,/const CACHE='familychat-shell-190';/);
  assert.match(source,/'\/app\/e2ee\.js'/);
});

test('PWA mobile layout keeps conversations and 3-dots menu anchored at the top',()=>{
  const path=require('node:path');
  const css=fs.readFileSync(path.join(__dirname,'../server/web/style.css'),'utf8');
  assert.match(css,/#status\{[^}]*margin:0 auto/);
  assert.match(css,/#home\{[^}]*flex:1 0 auto/);
  assert.match(css,/#extra\{[^}]*flex:1 0 auto/);
});

test('PWA assets satisfy strict CSP without inline styles, scripts or unsafe DOM sinks',()=>{
  const path=require('node:path');
  const webDir=path.join(__dirname,'../server/web');
  const appJs=fs.readFileSync(path.join(webDir,'app.js'),'utf8');
  const e2eeJs=fs.readFileSync(path.join(webDir,'e2ee.js'),'utf8');
  const appHtml=fs.readFileSync(path.join(webDir,'app.html'),'utf8');
  const indexHtml=fs.readFileSync(path.join(webDir,'index.html'),'utf8');
  assert.doesNotMatch(appJs,/\.style\b|setAttribute\s*\(\s*['"]style['"]|innerHTML|outerHTML|insertAdjacentHTML|\beval\s*\(|new\s+Function\b/);
  assert.doesNotMatch(e2eeJs,/\.style\b|setAttribute\s*\(\s*['"]style['"]|innerHTML|outerHTML|insertAdjacentHTML|\beval\s*\(|new\s+Function\b/);
  assert.doesNotMatch(appHtml,/\bstyle\s*=|\bon[a-z]+\s*=|<style\b|<script(?![^>]*\bsrc=)/i);
  assert.doesNotMatch(indexHtml,/\bstyle\s*=|\bon[a-z]+\s*=|<style\b|<script(?![^>]*\bsrc=)/i);
});

test('PWA includes skeleton loading, lazy image decoding, auto-growing composer and timeout handling',()=>{
  const path=require('node:path');
  const webDir=path.join(__dirname,'../server/web');
  const appJs=fs.readFileSync(path.join(webDir,'app.js'),'utf8');
  const css=fs.readFileSync(path.join(webDir,'style.css'),'utf8');
  assert.match(css,/\.skeleton-block\{/);
  assert.match(css,/prefers-reduced-motion:reduce/);
  assert.match(appJs,/function renderContactsSkeleton\(/);
  assert.match(appJs,/function renderMessagesSkeleton\(/);
  assert.match(appJs,/loading='lazy'/);
  assert.match(appJs,/decoding='async'/);
  assert.match(appJs,/function resizeComposer\(/);
  assert.match(appJs,/A conexão demorou demais/);
});
