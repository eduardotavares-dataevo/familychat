(function(root,factory){
  const api=factory();
  if(typeof module==='object'&&module.exports)module.exports=api;
  if(root)root.FamilyChatE2EE=api;
})(typeof globalThis!=='undefined'?globalThis:this,function(){
  'use strict';

  const PREFIX='e2ee1:';
  const MEDIA_MAGIC=new Uint8Array([0x45,0x32,0x45,0x31]); // "E2E1"
  const enc=new TextEncoder();
  const dec=new TextDecoder('utf-8',{fatal:true});

  function getCrypto(){
    const c=typeof globalThis!=='undefined'&&globalThis.crypto;
    if(!c||!c.subtle)throw new Error('WebCrypto indisponível');
    return c;
  }

  function concatBytes(){
    let total=0;
    for(let i=0;i<arguments.length;i++)total+=arguments[i].length;
    const out=new Uint8Array(total);
    let offset=0;
    for(let i=0;i<arguments.length;i++){
      out.set(arguments[i],offset);
      offset+=arguments[i].length;
    }
    return out;
  }

  function toB64(bytes){
    if(typeof Buffer!=='undefined'&&typeof btoa!=='function'){
      return Buffer.from(bytes).toString('base64');
    }
    let bin='';
    for(let i=0;i<bytes.length;i+=8192){
      bin+=String.fromCharCode.apply(null,bytes.subarray(i,i+8192));
    }
    return btoa(bin);
  }

  function fromB64(str){
    if(typeof Buffer!=='undefined'&&typeof atob!=='function'){
      return new Uint8Array(Buffer.from(str,'base64'));
    }
    const bin=atob(str);
    const out=new Uint8Array(bin.length);
    for(let i=0;i<bin.length;i++)out[i]=bin.charCodeAt(i);
    return out;
  }

  function toB64Url(bytes){
    return toB64(bytes).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/,'');
  }

  function fromB64Url(str){
    if(typeof str!=='string'||!/^[A-Za-z0-9_-]+$/.test(str))throw new Error('Base64url inválido');
    const pad=(4-(str.length%4))%4;
    const std=str.replace(/-/g,'+').replace(/_/g,'/')+'='.repeat(pad);
    return fromB64(std);
  }

  function toHex(bytes){
    let s='';
    for(let i=0;i<bytes.length;i++)s+=bytes[i].toString(16).padStart(2,'0');
    return s;
  }

  async function sha256(bytes){
    const buf=await getCrypto().subtle.digest('SHA-256',bytes);
    return new Uint8Array(buf);
  }

  async function hmacSha256(keyBytes,dataBytes){
    const subtle=getCrypto().subtle;
    const k=await subtle.importKey('raw',keyBytes,{name:'HMAC',hash:'SHA-256'},false,['sign']);
    return new Uint8Array(await subtle.sign('HMAC',k,dataBytes));
  }

  async function hkdfSha256(ikm,salt,info){
    const prk=await hmacSha256(salt,ikm);
    const t1Input=concatBytes(info,new Uint8Array([1]));
    return hmacSha256(prk,t1Input);
  }

  async function aesGcmEncrypt(keyBytes,iv,plaintext,aad){
    const subtle=getCrypto().subtle;
    const key=await subtle.importKey('raw',keyBytes,{name:'AES-GCM'},false,['encrypt']);
    const ct=await subtle.encrypt({name:'AES-GCM',iv,additionalData:aad,tagLength:128},key,plaintext);
    return new Uint8Array(ct);
  }

  async function aesGcmDecrypt(keyBytes,iv,ciphertext,aad){
    const subtle=getCrypto().subtle;
    const key=await subtle.importKey('raw',keyBytes,{name:'AES-GCM'},false,['decrypt']);
    const pt=await subtle.decrypt({name:'AES-GCM',iv,additionalData:aad,tagLength:128},key,ciphertext);
    return new Uint8Array(pt);
  }

  async function computeKid(spkiBytes){
    const h=await sha256(spkiBytes);
    return toHex(h.subarray(0,16));
  }

  function formatBlocks(hashBytes){
    const view=new DataView(hashBytes.buffer,hashBytes.byteOffset,hashBytes.byteLength);
    const parts=[];
    for(let i=0;i<4;i++){
      const n=view.getUint32(i*4,false)%100000;
      parts.push(String(n).padStart(5,'0'));
    }
    return parts.join(' ');
  }

  async function deviceFingerprint(uid,kid,spkiBytes){
    const spki=typeof spkiBytes==='string'?fromB64Url(spkiBytes):spkiBytes;
    const prefix=enc.encode('fc-device-v1|'+uid+'|'+kid+'|');
    return formatBlocks(await sha256(concatBytes(prefix,spki)));
  }

  async function safetyNumber(uid1,kids1,uid2,kids2){
    const a=Number(uid1)<=Number(uid2)?{uid:Number(uid1),kids:kids1}:{uid:Number(uid2),kids:kids2};
    const b=Number(uid1)<=Number(uid2)?{uid:Number(uid2),kids:kids2}:{uid:Number(uid1),kids:kids1};
    const norm=arr=>Array.from(new Set((arr||[]).filter(Boolean))).sort().join(',');
    const input='fc-safety-v1|'+a.uid+':'+norm(a.kids)+'|'+b.uid+':'+norm(b.kids);
    return formatBlocks(await sha256(enc.encode(input)));
  }

  async function generateDeviceKeyPair(options){
    const extractable=Boolean(options&&options.extractable);
    const subtle=getCrypto().subtle;
    const kp=await subtle.generateKey({name:'ECDH',namedCurve:'P-256'},extractable,['deriveBits']);
    const spkiBytes=new Uint8Array(await subtle.exportKey('spki',kp.publicKey));
    if(spkiBytes.length!==91)throw new Error('SPKI P-256 inválido');
    const pubSpki=toB64Url(spkiBytes);
    const kid=await computeKid(spkiBytes);
    return {privateKey:kp.privateKey,publicKey:kp.publicKey,spkiBytes,pubSpki,kid};
  }

  async function importPrivateKeyPkcs8(pkcs8Bytes,extractable){
    return getCrypto().subtle.importKey('pkcs8',pkcs8Bytes,{name:'ECDH',namedCurve:'P-256'},Boolean(extractable),['deriveBits']);
  }

  async function importPublicKeySpki(spkiBytes){
    const raw=typeof spkiBytes==='string'?fromB64Url(spkiBytes):spkiBytes;
    if(raw.length!==91)throw new Error('SPKI P-256 inválido');
    return getCrypto().subtle.importKey('spki',raw,{name:'ECDH',namedCurve:'P-256'},false,[]);
  }

  function isEncryptedBody(body){
    return typeof body==='string'&&body.startsWith(PREFIX);
  }

  function isEncryptedMedia(bytes){
    return bytes&&bytes.length>=33&&bytes[0]===0x45&&bytes[1]===0x32&&bytes[2]===0x45&&bytes[3]===0x31;
  }

  async function encryptMessage(opts){
    const c=getCrypto();
    const senderUid=Number(opts.senderUid);
    const target=Number(opts.target);
    const clientId=String(opts.clientId);
    const mediaKind=opts.mediaKind||null;
    const devices=opts.devices||[];
    if(!devices.length)throw new Error('Nenhum dispositivo destinatário');

    const dek=new Uint8Array(32);
    const msgIv=new Uint8Array(12);
    c.getRandomValues(dek);
    c.getRandomValues(msgIv);

    let payloadObj;
    if(mediaKind==='image'){
      payloadObj={v:1,t:'image',b:opts.text||'',m:'image/jpeg'};
    }else if(mediaKind==='audio'){
      payloadObj={v:1,t:'audio',b:'',m:'audio/mp4'};
    }else{
      payloadObj={v:1,t:'text',b:String(opts.text||'')};
    }

    const msgAad=enc.encode('fc-e2ee-v1|msg|'+senderUid+'|'+target+'|'+clientId+'|'+(mediaKind||'text'));
    const ctTag=await aesGcmEncrypt(dek,msgIv,enc.encode(JSON.stringify(payloadObj)),msgAad);
    const body=PREFIX+toB64Url(msgIv)+'.'+toB64Url(ctTag);

    let mediaEnvelope=null;
    if(mediaKind&&opts.mediaBytes){
      const mediaIv=new Uint8Array(12);
      c.getRandomValues(mediaIv);
      const mediaAad=enc.encode('fc-e2ee-v1|media|'+senderUid+'|'+target+'|'+clientId+'|'+mediaKind);
      const mediaCtTag=await aesGcmEncrypt(dek,mediaIv,opts.mediaBytes,mediaAad);
      mediaEnvelope=concatBytes(MEDIA_MAGIC,mediaIv,mediaCtTag);
    }

    const epk=await c.subtle.generateKey({name:'ECDH',namedCurve:'P-256'},false,['deriveBits']);
    const epkSpkiBytes=new Uint8Array(await c.subtle.exportKey('spki',epk.publicKey));
    const epkB64=toB64Url(epkSpkiBytes);

    const envelopes={};
    for(const d of devices){
      const peerSpkiBytes=fromB64Url(d.pub_spki);
      if(peerSpkiBytes.length!==91)throw new Error('SPKI do dispositivo inválido');
      const peerPub=await c.subtle.importKey('spki',peerSpkiBytes,{name:'ECDH',namedCurve:'P-256'},false,[]);
      const shared=new Uint8Array(await c.subtle.deriveBits({name:'ECDH',public:peerPub},epk.privateKey,256));
      const salt=await sha256(concatBytes(epkSpkiBytes,peerSpkiBytes));
      const info=enc.encode('fc-e2ee-v1|wrap|'+d.kid);
      const kek=await hkdfSha256(shared,salt,info);
      const wrapIv=new Uint8Array(12);
      c.getRandomValues(wrapIv);
      const wrapAad=enc.encode('fc-e2ee-v1|dek|'+senderUid+'|'+target+'|'+clientId+'|'+d.kid);
      const wrappedCt=await aesGcmEncrypt(kek,wrapIv,dek,wrapAad);
      envelopes[String(d.sid)]={kid:d.kid,w:toB64Url(concatBytes(wrapIv,wrappedCt))};
    }

    return {body,e2ee:{v:1,epk:epkB64,envelopes},mediaEnvelope,mediaB64:mediaEnvelope?toB64(mediaEnvelope):null};
  }

  async function unwrapDek(opts){
    const e2ee=opts.e2ee;
    if(!e2ee||e2ee.v!==1||e2ee.missing_key||!e2ee.epk||!e2ee.w||!e2ee.kid)throw new Error('Envelope ausente');
    if(e2ee.kid!==opts.myKid)throw new Error('Chave do dispositivo divergente');
    const c=getCrypto();
    const epkSpkiBytes=fromB64Url(e2ee.epk);
    if(epkSpkiBytes.length!==91)throw new Error('EPK inválido');
    const mySpkiBytes=typeof opts.myPubSpkiBytes==='string'?fromB64Url(opts.myPubSpkiBytes):opts.myPubSpkiBytes;
    const epkPub=await c.subtle.importKey('spki',epkSpkiBytes,{name:'ECDH',namedCurve:'P-256'},false,[]);
    const shared=new Uint8Array(await c.subtle.deriveBits({name:'ECDH',public:epkPub},opts.privateKey,256));
    const salt=await sha256(concatBytes(epkSpkiBytes,mySpkiBytes));
    const info=enc.encode('fc-e2ee-v1|wrap|'+opts.myKid);
    const kek=await hkdfSha256(shared,salt,info);
    const wBytes=fromB64Url(e2ee.w);
    if(wBytes.length!==60)throw new Error('Envelope DEK inválido');
    const wrapIv=wBytes.subarray(0,12);
    const wrappedCt=wBytes.subarray(12);
    const wrapAad=enc.encode('fc-e2ee-v1|dek|'+Number(opts.senderUid)+'|'+Number(opts.target)+'|'+String(opts.clientId)+'|'+opts.myKid);
    return aesGcmDecrypt(kek,wrapIv,wrappedCt,wrapAad);
  }

  async function decryptMessage(opts){
    if(!isEncryptedBody(opts.body))throw new Error('Corpo não E2EE');
    const parts=opts.body.slice(PREFIX.length).split('.');
    if(parts.length!==2)throw new Error('Corpo E2EE malformado');
    const msgIv=fromB64Url(parts[0]);
    const ctTag=fromB64Url(parts[1]);
    if(msgIv.length!==12||ctTag.length<16)throw new Error('Corpo E2EE inválido');
    const dek=opts.dek||await unwrapDek(opts);
    const msgAad=enc.encode('fc-e2ee-v1|msg|'+Number(opts.senderUid)+'|'+Number(opts.target)+'|'+String(opts.clientId)+'|'+(opts.mediaKind||'text'));
    const ptBytes=await aesGcmDecrypt(dek,msgIv,ctTag,msgAad);
    const payload=JSON.parse(dec.decode(ptBytes));
    if(!payload||payload.v!==1||typeof payload.t!=='string'||typeof payload.b!=='string')throw new Error('Payload E2EE inválido');
    return {payload,dek};
  }

  async function decryptMedia(opts){
    const env=typeof opts.mediaEnvelope==='string'?fromB64(opts.mediaEnvelope):opts.mediaEnvelope;
    if(!isEncryptedMedia(env))throw new Error('Mídia E2EE inválida');
    const dek=opts.dek||await unwrapDek(opts);
    const mediaIv=env.subarray(4,16);
    const ctTag=env.subarray(16);
    const mediaAad=enc.encode('fc-e2ee-v1|media|'+Number(opts.senderUid)+'|'+Number(opts.target)+'|'+String(opts.clientId)+'|'+String(opts.mediaKind));
    return aesGcmDecrypt(dek,mediaIv,ctTag,mediaAad);
  }

  return {
    PREFIX,
    toB64,
    fromB64,
    toB64Url,
    fromB64Url,
    computeKid,
    deviceFingerprint,
    safetyNumber,
    generateDeviceKeyPair,
    importPrivateKeyPkcs8,
    importPublicKeySpki,
    isEncryptedBody,
    isEncryptedMedia,
    encryptMessage,
    unwrapDek,
    decryptMessage,
    decryptMedia
  };
});
