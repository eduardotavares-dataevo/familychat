const CACHE='familychat-shell-190';
const SHELL=['/app/','/app/e2ee.js','/app/app.js','/app/style.css','/app/manifest.webmanifest','/app/icon-180.png','/app/icon-192.png','/app/icon-512.png'];
self.addEventListener('install',e=>e.waitUntil(caches.open(CACHE).then(c=>c.addAll(SHELL)).then(()=>self.skipWaiting())));
self.addEventListener('activate',e=>e.waitUntil(caches.keys().then(keys=>Promise.all(keys.filter(k=>k.startsWith('familychat-shell-')&&k!==CACHE).map(k=>caches.delete(k)))).then(()=>self.clients.claim())));
self.addEventListener('fetch',e=>{const u=new URL(e.request.url);if(e.request.method!=='GET'||u.origin!==self.location.origin||u.search||!SHELL.includes(u.pathname))return;e.respondWith(fetch(e.request).catch(()=>caches.match(u.pathname)))});
async function updateBadge(data){
  let count=data.unread;
  const controller=new AbortController();
  const timeout=setTimeout(()=>controller.abort(),2500);
  try {
    const res=await fetch('/v1/unread',{signal:controller.signal,credentials:'same-origin',cache:'no-store',headers:{'X-FamilyChat-Web':'1',...(Number.isSafeInteger(data.uid)?{'X-FamilyChat-Uid':String(data.uid)}:{})}});
    if(res.status===401||res.status===403)return;
    if(res.ok)count=(await res.json()).unread;
  }catch{}finally{clearTimeout(timeout)}
  if(!Number.isSafeInteger(count)||count<0)return;
  try{if(count===0&&navigator.clearAppBadge)await navigator.clearAppBadge();else if(navigator.setAppBadge)await navigator.setAppBadge(count)}catch{}
}
self.addEventListener('push',e=>{
  let data={};try{data=e.data?.json()||{}}catch{}
  e.waitUntil((async()=>{
    const mid=Number.isSafeInteger(data.mid)?data.mid:null;
    await self.registration.showNotification(data.important?'FamilyChat — Resposta solicitada':'FamilyChat',{
      body:data.important?'Você recebeu uma solicitação de resposta.':'Você recebeu uma nova mensagem.',
      icon:'/app/icon-192.png',badge:'/app/icon-192.png',
      tag:mid===null?'familychat-message':'familychat-message-'+mid,
      data:{url:'/app/',mid}
    });
    await updateBadge(data);
    const windows=await clients.matchAll({type:'window',includeUncontrolled:true});
    for(const w of windows)if(new URL(w.url).pathname.startsWith('/app/'))w.postMessage({type:'familychat-push'});
  })());
});
self.addEventListener('notificationclick',e=>{e.notification.close();e.waitUntil((async()=>{const windows=await clients.matchAll({type:'window',includeUncontrolled:true});const w=windows.find(x=>new URL(x.url).pathname.startsWith('/app/'));if(w){await w.focus();w.postMessage({type:'familychat-push'})}else await clients.openWindow('/app/')})())});
