package br.com.dataevo.familychat;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import android.util.Base64;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONArray;
import org.json.JSONObject;

/** Device E2EE key storage wrapped with AndroidKeyStore and message encrypt/decrypt helpers. */
final class E2eeStore {
    static final String UNAVAILABLE_TEXT = "🔒 Mensagem protegida em outro aparelho";
    private static final String WRAP_ALIAS = "family_e2ee_wrap";
    private static final int CACHE_MAX = 1000;
    private static final Map<String, DecryptedEntry> CACHE = Collections.synchronizedMap(
            new LinkedHashMap<String, DecryptedEntry>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, DecryptedEntry> eldest) {
                    return size() > CACHE_MAX;
                }
            });

    static final class DecryptedEntry {
        final String text;
        final boolean unavailable;

        DecryptedEntry(String text, boolean unavailable) {
            this.text = text;
            this.unavailable = unavailable;
        }
    }

    static final class PreparedPayload {
        final JSONObject wirePayload;
        final boolean encrypted;
        final String notice;

        PreparedPayload(JSONObject wirePayload, boolean encrypted, String notice) {
            this.wirePayload = wirePayload;
            this.encrypted = encrypted;
            this.notice = notice;
        }
    }

    private E2eeStore() {}

    private static synchronized SecretKey wrapKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(WRAP_ALIAS)) {
            KeyGenerator g = KeyGenerator.getInstance("AES", "AndroidKeyStore");
            g.init(new KeyGenParameterSpec.Builder(
                    WRAP_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
            )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            g.generateKey();
        }
        return (SecretKey) ks.getKey(WRAP_ALIAS, null);
    }

    private static File keyDir(Context c) throws IOException {
        File dir = new File(c.getNoBackupFilesDir(), "e2ee");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Não foi possível criar pasta de chaves E2EE");
        }
        return dir;
    }

    private static File keyFile(Context c, long uid, long sid) throws IOException {
        return new File(keyDir(c), uid + "_" + sid + ".key");
    }

    static synchronized E2eeCrypto.DeviceKeyPair loadOrCreate(Context c, long uid, long sid) throws Exception {
        if (uid <= 0 || sid <= 0) return null;
        File f = keyFile(c, uid, sid);
        if (f.isFile()) {
            try {
                byte[] blob = new AtomicFile(f).readFully();
                if (blob.length > 28 && blob.length < 16384) {
                    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                    cipher.init(Cipher.DECRYPT_MODE, wrapKey(), new GCMParameterSpec(128, blob, 0, 12));
                    String jsonStr = new String(cipher.doFinal(blob, 12, blob.length - 12), StandardCharsets.UTF_8);
                    JSONObject j = new JSONObject(jsonStr);
                    byte[] pkcs8 = Base64.decode(j.getString("priv"), Base64.NO_WRAP);
                    String pubB64Url = j.getString("pub");
                    byte[] spki = E2eeCrypto.fromB64Url(pubB64Url);
                    String kid = j.getString("kid");
                    return new E2eeCrypto.DeviceKeyPair(pkcs8, spki, pubB64Url, kid);
                }
            } catch (Exception ignored) {
                // Regenerate corrupted key file
            }
        }
        E2eeCrypto.DeviceKeyPair kp = E2eeCrypto.generateDeviceKeyPair();
        JSONObject j = Api.obj(
                "priv", Base64.encodeToString(kp.privatePkcs8, Base64.NO_WRAP),
                "pub", kp.pubSpkiB64Url,
                "kid", kp.kid
        );
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey());
        byte[] ct = cipher.doFinal(j.toString().getBytes(StandardCharsets.UTF_8));
        AtomicFile atomic = new AtomicFile(f);
        FileOutputStream out = atomic.startWrite();
        try {
            out.write(cipher.getIV());
            out.write(ct);
            atomic.finishWrite(out);
        } catch (Exception e) {
            atomic.failWrite(out);
            throw e;
        }
        return kp;
    }

    static synchronized void clearAll(Context c) {
        CACHE.clear();
        Api.prefs(c).edit().remove("e2ee_sid").remove("e2ee_kid").remove("e2ee_supported").apply();
        try {
            File dir = new File(c.getNoBackupFilesDir(), "e2ee");
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    new AtomicFile(f).delete();
                }
            }
        } catch (Exception ignored) {}
    }

    static void ensurePublished(Context c, String session, JSONObject me) {
        if (me == null || session == null || session.isEmpty()) return;
        long uid = me.optLong("uid", 0);
        long sid = me.optLong("sid", 0);
        boolean supported = me.optBoolean("e2ee_supported", false);
        Api.prefs(c).edit()
                .putLong("e2ee_sid", sid)
                .putBoolean("e2ee_supported", supported)
                .apply();
        if (!supported || uid <= 0 || sid <= 0) return;
        try {
            E2eeCrypto.DeviceKeyPair kp = loadOrCreate(c, uid, sid);
            if (kp == null) return;
            boolean hasKey = me.optBoolean("has_device_key", false);
            String serverKid = me.optString("kid", "");
            if (!hasKey || !kp.kid.equals(serverKid)) {
                Api.callSession(c, "/v1/keys/publish", Api.obj("pub_spki", kp.pubSpkiB64Url), session);
            }
            Api.prefs(c).edit().putString("e2ee_kid", kp.kid).apply();
        } catch (Exception ignored) {}
    }

    static E2eeCrypto.DeviceKeyPair currentKey(Context c) {
        long uid = Api.prefs(c).getLong("uid", 0);
        long sid = Api.prefs(c).getLong("e2ee_sid", 0);
        if (uid <= 0 || sid <= 0) return null;
        try {
            return loadOrCreate(c, uid, sid);
        } catch (Exception e) {
            return null;
        }
    }

    static long currentSid(Context c) {
        return Api.prefs(c).getLong("e2ee_sid", 0);
    }

    static boolean isSupported(Context c) {
        return Api.prefs(c).getBoolean("e2ee_supported", false);
    }

    static String myDeviceFingerprint(Context c) {
        long uid = Api.prefs(c).getLong("uid", 0);
        E2eeCrypto.DeviceKeyPair kp = currentKey(c);
        if (uid <= 0 || kp == null) return "";
        try {
            return E2eeCrypto.deviceFingerprint(uid, kp.kid, kp.publicSpki);
        } catch (Exception e) {
            return "";
        }
    }

    static List<E2eeCrypto.RecipientDevice> parseDevices(JSONObject keysResp) {
        List<E2eeCrypto.RecipientDevice> list = new ArrayList<>();
        if (keysResp == null) return list;
        JSONArray arr = keysResp.optJSONArray("devices");
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject d = arr.optJSONObject(i);
            if (d == null) continue;
            long sid = d.optLong("sid", 0);
            String kid = d.optString("kid", "");
            String pub = d.optString("pub_spki", "");
            if (sid > 0 && !kid.isEmpty() && !pub.isEmpty()) {
                list.add(new E2eeCrypto.RecipientDevice(sid, kid, pub));
            }
        }
        return list;
    }

    static JSONObject toWireE2ee(E2eeCrypto.EncryptedMessage enc) throws Exception {
        JSONObject envs = new JSONObject();
        for (Map.Entry<Long, E2eeCrypto.EnvelopeItem> entry : enc.envelopes.entrySet()) {
            envs.put(String.valueOf(entry.getKey()), Api.obj("kid", entry.getValue().kid, "w", entry.getValue().wrappedB64Url));
        }
        return Api.obj("v", 1, "epk", enc.epkB64Url, "envelopes", envs);
    }

    static PreparedPayload prepareSendPayload(Context c, String session, long uid, JSONObject payload) {
        if (!isSupported(c) || uid <= 0 || session == null || session.isEmpty()) {
            return new PreparedPayload(payload, false, "");
        }
        long mySid = currentSid(c);
        if (mySid <= 0 || currentKey(c) == null) {
            return new PreparedPayload(payload, false, "");
        }
        try {
            long target = payload.getLong("target");
            JSONObject kd = Api.callSession(c, "/v1/keys?target=" + target, null, session);
            JSONArray unenc = kd.optJSONArray("unencrypted_members");
            List<E2eeCrypto.RecipientDevice> devices = parseDevices(kd);
            boolean hasSelf = false;
            for (E2eeCrypto.RecipientDevice d : devices) {
                if (d.sid == mySid) {
                    hasSelf = true;
                    break;
                }
            }
            if ((unenc == null || unenc.length() == 0) && hasSelf && !devices.isEmpty()) {
                String clientId = payload.getString("client_id");
                String mediaKind = payload.optString("media_kind", "");
                String text;
                if ("image".equals(mediaKind)) {
                    text = payload.has("caption") ? payload.optString("caption", "") : ChatPresentation.imageCaption(payload.optString("body", ""));
                } else if ("audio".equals(mediaKind)) {
                    text = "";
                } else {
                    text = payload.optString("body", "");
                }
                byte[] mediaBytes = null;
                if (!mediaKind.isEmpty() && payload.has("media")) {
                    mediaBytes = Base64.decode(payload.getString("media"), Base64.DEFAULT);
                }
                E2eeCrypto.EncryptedMessage enc = E2eeCrypto.encryptMessage(
                        uid, target, clientId, mediaKind.isEmpty() ? null : mediaKind, text, mediaBytes, devices
                );
                JSONObject wire = new JSONObject(payload.toString());
                wire.remove("caption");
                wire.put("body", enc.body);
                wire.put("e2ee", toWireE2ee(enc));
                if (enc.mediaEnvelope != null) {
                    wire.put("media", Base64.encodeToString(enc.mediaEnvelope, Base64.NO_WRAP));
                }
                return new PreparedPayload(wire, true, "");
            }
            StringBuilder names = new StringBuilder();
            if (unenc != null) {
                for (int i = 0; i < unenc.length(); i++) {
                    JSONObject u = unenc.optJSONObject(i);
                    if (u != null && !u.optString("name").isEmpty()) {
                        if (names.length() > 0) names.append(", ");
                        names.append(u.optString("name"));
                    }
                }
            }
            String notice = names.length() > 0
                    ? "Enviada com proteção do servidor: " + names + " ainda não atualizou para E2EE."
                    : "";
            return new PreparedPayload(payload, false, notice);
        } catch (Exception ignored) {
            return new PreparedPayload(payload, false, "");
        }
    }

    static void decryptMessageInPlace(Context c, JSONObject m) {
        if (m == null || m.optBoolean("deleted", false)) return;
        String body = m.optString("body", "");
        if (E2eeCrypto.isEncryptedBody(body)) {
            long uid = Api.prefs(c).getLong("uid", 0);
            E2eeCrypto.DeviceKeyPair kp = currentKey(c);
            JSONObject e2ee = m.optJSONObject("e2ee");
            if (kp == null || e2ee == null || e2ee.optBoolean("missing_key", false) || !kp.kid.equals(e2ee.optString("kid", ""))) {
                try {
                    m.put("e2ee_active", true);
                    m.put("e2ee_unavailable", true);
                    m.put("body", UNAVAILABLE_TEXT);
                } catch (Exception ignored) {}
            } else {
                String ck = uid + ":" + m.optLong("id") + ":" + body + ":" + kp.kid;
                DecryptedEntry hit = CACHE.get(ck);
                if (hit == null) {
                    try {
                        String mk = m.isNull("media_kind") ? null : m.optString("media_kind", null);
                        E2eeCrypto.DecryptedPayload dec = E2eeCrypto.decryptMessage(
                                kp.privatePkcs8,
                                kp.publicSpki,
                                kp.kid,
                                m.optLong("sender"),
                                m.optLong("target"),
                                m.optString("client_id", ""),
                                mk,
                                body,
                                e2ee.optString("epk", ""),
                                e2ee.optString("kid", ""),
                                e2ee.optString("w", "")
                        );
                        String text = "image".equals(dec.type)
                                ? (dec.body.isEmpty() ? "📷 Imagem" : dec.body)
                                : "audio".equals(dec.type) ? "🎤 Mensagem de voz" : dec.body;
                        hit = new DecryptedEntry(text, false);
                    } catch (Exception ex) {
                        hit = new DecryptedEntry(UNAVAILABLE_TEXT, true);
                    }
                    CACHE.put(ck, hit);
                }
                try {
                    m.put("e2ee_active", true);
                    m.put("e2ee_unavailable", hit.unavailable);
                    m.put("body", hit.text);
                } catch (Exception ignored) {}
            }
        }
        JSONObject replyE2ee = m.optJSONObject("reply_e2ee");
        String rp = m.optString("reply_preview", "");
        if (replyE2ee != null && E2eeCrypto.isEncryptedBody(rp)) {
            try {
                JSONObject parent = new JSONObject();
                parent.put("id", replyE2ee.optLong("id"));
                parent.put("sender", replyE2ee.optLong("sender"));
                parent.put("target", replyE2ee.optLong("target"));
                parent.put("client_id", replyE2ee.optString("client_id", ""));
                if (!replyE2ee.isNull("media_kind")) parent.put("media_kind", replyE2ee.optString("media_kind"));
                parent.put("body", rp);
                parent.put("e2ee", replyE2ee.optJSONObject("e2ee"));
                decryptMessageInPlace(c, parent);
                String kind = parent.isNull("media_kind") ? null : parent.optString("media_kind", null);
                String preview = parent.optBoolean("e2ee_unavailable", false)
                        ? UNAVAILABLE_TEXT
                        : ChatPresentation.replySnippet(kind, parent.optString("body", ""));
                m.put("reply_preview", preview);
            } catch (Exception ignored) {}
        }
    }

    static void decryptPinnedInPlace(Context c, JSONObject pinned) {
        if (pinned == null) return;
        decryptMessageInPlace(c, pinned);
        if (pinned.optBoolean("e2ee_active", false)) {
            try {
                String kind = pinned.isNull("media_kind") ? null : pinned.optString("media_kind", null);
                String preview = pinned.optBoolean("e2ee_unavailable", false)
                        ? UNAVAILABLE_TEXT
                        : ChatPresentation.replySnippet(kind, pinned.optString("body", ""));
                pinned.put("preview", preview);
            } catch (Exception ignored) {}
        }
    }

    static void decryptArrayInPlace(Context c, JSONArray arr) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            decryptMessageInPlace(c, arr.optJSONObject(i));
        }
    }

    static byte[] decryptMediaResponse(Context c, JSONObject mediaResp, byte[] rawBytes) throws Exception {
        JSONObject e2ee = mediaResp.optJSONObject("e2ee");
        if (e2ee == null && !E2eeCrypto.isEncryptedMedia(rawBytes)) {
            return rawBytes;
        }
        E2eeCrypto.DeviceKeyPair kp = currentKey(c);
        if (kp == null || e2ee == null || e2ee.optBoolean("missing_key", false) || !kp.kid.equals(e2ee.optString("kid", ""))) {
            throw new IOException("Mídia protegida em outro aparelho.");
        }
        return E2eeCrypto.decryptMedia(
                kp.privatePkcs8,
                kp.publicSpki,
                kp.kid,
                mediaResp.optLong("sender"),
                mediaResp.optLong("target"),
                mediaResp.optString("client_id", ""),
                mediaResp.optString("kind", ""),
                rawBytes,
                e2ee.optString("epk", ""),
                e2ee.optString("kid", ""),
                e2ee.optString("w", "")
        );
    }
}
