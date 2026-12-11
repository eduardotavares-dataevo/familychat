const { test } = require('node:test');
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { webcrypto } = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
if (!globalThis.crypto) globalThis.crypto = webcrypto;
const e2ee = require('../server/web/e2ee.js');

const ROOT = path.resolve(__dirname, '..');
const TMP_CLASSES = fs.mkdtempSync(path.join(os.tmpdir(), 'familychat-e2ee-interop-'));

execFileSync('javac', [
  '-d', TMP_CLASSES,
  path.join(ROOT, 'app/src/main/java/br/com/dataevo/familychat/E2eeCrypto.java'),
  path.join(ROOT, 'tests/E2eeCryptoTest.java'),
], { encoding: 'utf8' });

function runJava(...args) {
  return execFileSync('java', ['-cp', TMP_CLASSES, 'E2eeCryptoTest', ...args], {
    encoding: 'utf8',
  }).trim();
}

test('Java encrypt -> Node WebCrypto decrypt (UTF-8, emojis, binary E2E1 media)', async () => {
  const nodeDev = await e2ee.generateDeviceKeyPair({ extractable: false });
  const text = 'Bom dia família! 🇧🇷☕️ "Teste" & acentuação: çãõé\nSegunda linha';
  const mediaPlain = new Uint8Array([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46, 0x01, 0x02, 0xff, 0xd9]);

  const out = runJava(
    '--encrypt',
    '1', '2', 'cid-java-to-node-01', 'image',
    Buffer.from(text, 'utf8').toString('base64'),
    Buffer.from(mediaPlain).toString('base64'),
    '42', nodeDev.kid, nodeDev.pubSpki
  );
  const [body, epk, envKid, w, mediaEnvB64] = out.split('|');

  assert.equal(e2ee.isEncryptedBody(body), true);
  assert.equal(epk.length, 122);
  assert.equal(w.length, 80);

  const dec = await e2ee.decryptMessage({
    privateKey: nodeDev.privateKey,
    myPubSpkiBytes: nodeDev.spkiBytes,
    myKid: nodeDev.kid,
    senderUid: 1,
    target: 2,
    clientId: 'cid-java-to-node-01',
    mediaKind: 'image',
    body,
    e2ee: { v: 1, epk, kid: envKid, w },
  });
  assert.equal(dec.payload.t, 'image');
  assert.equal(dec.payload.b, text);
  assert.equal(dec.payload.m, 'image/jpeg');

  const decMedia = await e2ee.decryptMedia({
    privateKey: nodeDev.privateKey,
    myPubSpkiBytes: nodeDev.spkiBytes,
    myKid: nodeDev.kid,
    senderUid: 1,
    target: 2,
    clientId: 'cid-java-to-node-01',
    mediaKind: 'image',
    mediaEnvelope: mediaEnvB64,
    e2ee: { v: 1, epk, kid: envKid, w },
  });
  assert.deepEqual(Array.from(decMedia), Array.from(mediaPlain));

  // Negative: tampered target AAD must reject
  await assert.rejects(() => e2ee.decryptMessage({
    privateKey: nodeDev.privateKey,
    myPubSpkiBytes: nodeDev.spkiBytes,
    myKid: nodeDev.kid,
    senderUid: 1,
    target: 99,
    clientId: 'cid-java-to-node-01',
    mediaKind: 'image',
    body,
    e2ee: { v: 1, epk, kid: envKid, w },
  }));

  // Negative: tampered ciphertext byte must reject
  const tamperedBody = body.slice(0, -1) + (body.endsWith('A') ? 'B' : 'A');
  await assert.rejects(() => e2ee.decryptMessage({
    privateKey: nodeDev.privateKey,
    myPubSpkiBytes: nodeDev.spkiBytes,
    myKid: nodeDev.kid,
    senderUid: 1,
    target: 2,
    clientId: 'cid-java-to-node-01',
    mediaKind: 'image',
    body: tamperedBody,
    e2ee: { v: 1, epk, kid: envKid, w },
  }));
});

test('Node WebCrypto encrypt -> Java decrypt (UTF-8, emojis, binary E2E1 audio)', async () => {
  const [javaPrivB64, javaPubSpki, javaKid] = runJava('--gen').split('|');
  const text = 'Áudio e mensagem secreta 🔒🎉 família!';
  const audioPlain = new Uint8Array([0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x4d, 0x34, 0x41, 0x20, 0xde, 0xad, 0xbe, 0xef]);

  const encText = await e2ee.encryptMessage({
    senderUid: 2,
    target: 0,
    clientId: 'cid-node-to-java-01',
    mediaKind: null,
    text,
    mediaBytes: null,
    devices: [{ sid: 77, kid: javaKid, pub_spki: javaPubSpki }],
  });
  const envText = encText.e2ee.envelopes['77'];
  const decOut = runJava(
    '--decrypt',
    javaPrivB64, javaPubSpki, javaKid,
    '2', '0', 'cid-node-to-java-01', 'none',
    encText.body, encText.e2ee.epk, envText.kid, envText.w
  );
  const [decType, decBodyB64] = decOut.split('|');
  assert.equal(decType, 'text');
  assert.equal(Buffer.from(decBodyB64, 'base64').toString('utf8'), text);

  const encAudio = await e2ee.encryptMessage({
    senderUid: 2,
    target: 1,
    clientId: 'cid-node-to-java-02',
    mediaKind: 'audio',
    text: '',
    mediaBytes: audioPlain,
    devices: [{ sid: 77, kid: javaKid, pub_spki: javaPubSpki }],
  });
  const envAudio = encAudio.e2ee.envelopes['77'];
  const decAudioB64 = runJava(
    '--decrypt-media',
    javaPrivB64, javaPubSpki, javaKid,
    '2', '1', 'cid-node-to-java-02', 'audio',
    encAudio.mediaB64, encAudio.e2ee.epk, envAudio.kid, envAudio.w
  );
  assert.deepEqual(Array.from(Buffer.from(decAudioB64, 'base64')), Array.from(audioPlain));

  // Negative: Java rejects wrong clientId AAD
  assert.throws(() => runJava(
    '--decrypt',
    javaPrivB64, javaPubSpki, javaKid,
    '2', '0', 'cid-wrong-aad', 'none',
    encText.body, encText.e2ee.epk, envText.kid, envText.w
  ));
});

test('Java and Node produce identical device fingerprints and 1:1 Safety Numbers', async () => {
  const nodeDev = await e2ee.generateDeviceKeyPair({ extractable: false });
  const [, javaPubSpki, javaKid] = runJava('--gen').split('|');

  const nodeFp = await e2ee.deviceFingerprint(1, nodeDev.kid, nodeDev.spkiBytes);
  const javaFp = runJava('--fingerprint', '1', nodeDev.kid, nodeDev.pubSpki);
  assert.equal(javaFp, nodeFp);
  assert.match(nodeFp, /^\d{5} \d{5} \d{5} \d{5}$/);

  const nodeSafety = await e2ee.safetyNumber(1, [nodeDev.kid], 2, [javaKid]);
  const nodeSafetyRev = await e2ee.safetyNumber(2, [javaKid], 1, [nodeDev.kid]);
  const javaSafety = runJava('--safety', '1', nodeDev.kid, '2', javaKid);
  const javaSafetyRev = runJava('--safety', '2', javaKid, '1', nodeDev.kid);
  assert.equal(nodeSafety, nodeSafetyRev);
  assert.equal(javaSafety, nodeSafety);
  assert.equal(javaSafetyRev, nodeSafety);
});
