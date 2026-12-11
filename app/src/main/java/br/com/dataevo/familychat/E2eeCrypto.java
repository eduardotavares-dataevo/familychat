package br.com.dataevo.familychat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Pure Java (API 26+) implementation of FamilyChat e2ee1 protocol. */
public final class E2eeCrypto {
    public static final String PREFIX = "e2ee1:";
    public static final byte[] MEDIA_MAGIC = new byte[]{0x45, 0x32, 0x45, 0x31}; // "E2E1"
    private static final byte[] P256_SPKI_PREFIX = hexToBytes(
            "3059301306072a8648ce3d020106082a8648ce3d030107034200");
    private static final SecureRandom RNG = new SecureRandom();
    private static final Base64.Encoder B64URL_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64URL_DEC = Base64.getUrlDecoder();

    private E2eeCrypto() {}

    public static final class DeviceKeyPair {
        public final byte[] privatePkcs8;
        public final byte[] publicSpki;
        public final String pubSpkiB64Url;
        public final String kid;

        public DeviceKeyPair(byte[] privatePkcs8, byte[] publicSpki, String pubSpkiB64Url, String kid) {
            this.privatePkcs8 = privatePkcs8;
            this.publicSpki = publicSpki;
            this.pubSpkiB64Url = pubSpkiB64Url;
            this.kid = kid;
        }
    }

    public static final class RecipientDevice {
        public final long sid;
        public final String kid;
        public final String pubSpkiB64Url;

        public RecipientDevice(long sid, String kid, String pubSpkiB64Url) {
            this.sid = sid;
            this.kid = kid;
            this.pubSpkiB64Url = pubSpkiB64Url;
        }
    }

    public static final class EnvelopeItem {
        public final String kid;
        public final String wrappedB64Url;

        public EnvelopeItem(String kid, String wrappedB64Url) {
            this.kid = kid;
            this.wrappedB64Url = wrappedB64Url;
        }
    }

    public static final class EncryptedMessage {
        public final String body;
        public final String epkB64Url;
        public final Map<Long, EnvelopeItem> envelopes;
        public final byte[] mediaEnvelope;

        public EncryptedMessage(String body, String epkB64Url, Map<Long, EnvelopeItem> envelopes, byte[] mediaEnvelope) {
            this.body = body;
            this.epkB64Url = epkB64Url;
            this.envelopes = envelopes;
            this.mediaEnvelope = mediaEnvelope;
        }
    }

    public static final class DecryptedPayload {
        public final int version;
        public final String type;
        public final String body;
        public final String mime;
        public final byte[] dek;

        public DecryptedPayload(int version, String type, String body, String mime, byte[] dek) {
            this.version = version;
            this.type = type;
            this.body = body;
            this.mime = mime;
            this.dek = dek;
        }
    }

    public static boolean isEncryptedBody(String body) {
        return body != null && body.startsWith(PREFIX);
    }

    public static boolean isEncryptedMedia(byte[] data) {
        return data != null && data.length >= 33
                && data[0] == MEDIA_MAGIC[0]
                && data[1] == MEDIA_MAGIC[1]
                && data[2] == MEDIA_MAGIC[2]
                && data[3] == MEDIA_MAGIC[3];
    }

    public static DeviceKeyPair generateDeviceKeyPair() throws GeneralSecurityException {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"), RNG);
        KeyPair kp = kpg.generateKeyPair();
        byte[] spki = kp.getPublic().getEncoded();
        validateSpki(spki);
        byte[] pkcs8 = kp.getPrivate().getEncoded();
        return new DeviceKeyPair(pkcs8, spki, toB64Url(spki), computeKid(spki));
    }

    public static void validateSpki(byte[] spki) throws GeneralSecurityException {
        if (spki == null || spki.length != 91) {
            throw new GeneralSecurityException("SPKI P-256 inválido");
        }
        for (int i = 0; i < P256_SPKI_PREFIX.length; i++) {
            if (spki[i] != P256_SPKI_PREFIX[i]) {
                throw new GeneralSecurityException("Prefixo SPKI P-256 inválido");
            }
        }
        if ((spki[26] & 0xff) != 0x04) {
            throw new GeneralSecurityException("Ponto EC não comprimido obrigatório");
        }
    }

    public static String computeKid(byte[] spki) throws GeneralSecurityException {
        validateSpki(spki);
        byte[] digest = sha256(spki);
        return toHex(digest, 16);
    }

    public static EncryptedMessage encryptMessage(
            long senderUid,
            long target,
            String clientId,
            String mediaKind,
            String text,
            byte[] mediaBytes,
            List<RecipientDevice> devices
    ) throws GeneralSecurityException {
        if (devices == null || devices.isEmpty()) {
            throw new GeneralSecurityException("Nenhum dispositivo destinatário");
        }
        byte[] dek = randomBytes(32);
        byte[] msgIv = randomBytes(12);
        String payloadJson = buildPayloadJson(mediaKind, text == null ? "" : text);
        String aadKind = (mediaKind == null || mediaKind.isEmpty()) ? "text" : mediaKind;
        byte[] msgAad = utf8("fc-e2ee-v1|msg|" + senderUid + "|" + target + "|" + clientId + "|" + aadKind);
        byte[] ctTag = aesGcmEncrypt(dek, msgIv, utf8(payloadJson), msgAad);
        String body = PREFIX + toB64Url(msgIv) + "." + toB64Url(ctTag);

        byte[] mediaEnvelope = null;
        if (mediaKind != null && !mediaKind.isEmpty() && mediaBytes != null) {
            byte[] mediaIv = randomBytes(12);
            byte[] mediaAad = utf8("fc-e2ee-v1|media|" + senderUid + "|" + target + "|" + clientId + "|" + mediaKind);
            byte[] mediaCtTag = aesGcmEncrypt(dek, mediaIv, mediaBytes, mediaAad);
            mediaEnvelope = concat(MEDIA_MAGIC, mediaIv, mediaCtTag);
        }

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"), RNG);
        KeyPair epk = kpg.generateKeyPair();
        byte[] epkSpki = epk.getPublic().getEncoded();
        validateSpki(epkSpki);

        Map<Long, EnvelopeItem> envelopes = new LinkedHashMap<>();
        for (RecipientDevice dev : devices) {
            byte[] peerSpki = fromB64Url(dev.pubSpkiB64Url);
            validateSpki(peerSpki);
            byte[] shared = ecdh(epk.getPrivate(), importPublicSpki(peerSpki));
            byte[] salt = sha256(concat(epkSpki, peerSpki));
            byte[] info = utf8("fc-e2ee-v1|wrap|" + dev.kid);
            byte[] kek = hkdfSha256(shared, salt, info);
            byte[] wrapIv = randomBytes(12);
            byte[] wrapAad = utf8("fc-e2ee-v1|dek|" + senderUid + "|" + target + "|" + clientId + "|" + dev.kid);
            byte[] wrappedCt = aesGcmEncrypt(kek, wrapIv, dek, wrapAad);
            envelopes.put(dev.sid, new EnvelopeItem(dev.kid, toB64Url(concat(wrapIv, wrappedCt))));
        }

        return new EncryptedMessage(body, toB64Url(epkSpki), envelopes, mediaEnvelope);
    }

    public static byte[] unwrapDek(
            byte[] myPrivatePkcs8,
            byte[] myPublicSpki,
            String myKid,
            long senderUid,
            long target,
            String clientId,
            String epkB64Url,
            String envKid,
            String wrappedB64Url
    ) throws GeneralSecurityException {
        if (myKid == null || !myKid.equals(envKid)) {
            throw new GeneralSecurityException("Chave do dispositivo divergente");
        }
        byte[] epkSpki = fromB64Url(epkB64Url);
        validateSpki(epkSpki);
        validateSpki(myPublicSpki);
        PrivateKey priv = importPrivatePkcs8(myPrivatePkcs8);
        PublicKey epkPub = importPublicSpki(epkSpki);
        byte[] shared = ecdh(priv, epkPub);
        byte[] salt = sha256(concat(epkSpki, myPublicSpki));
        byte[] info = utf8("fc-e2ee-v1|wrap|" + myKid);
        byte[] kek = hkdfSha256(shared, salt, info);
        byte[] wrapped = fromB64Url(wrappedB64Url);
        if (wrapped.length != 60) {
            throw new GeneralSecurityException("Envelope DEK inválido");
        }
        byte[] wrapIv = Arrays.copyOfRange(wrapped, 0, 12);
        byte[] wrappedCt = Arrays.copyOfRange(wrapped, 12, wrapped.length);
        byte[] wrapAad = utf8("fc-e2ee-v1|dek|" + senderUid + "|" + target + "|" + clientId + "|" + myKid);
        byte[] dek = aesGcmDecrypt(kek, wrapIv, wrappedCt, wrapAad);
        if (dek.length != 32) {
            throw new GeneralSecurityException("DEK inválida");
        }
        return dek;
    }

    public static DecryptedPayload decryptMessage(
            byte[] myPrivatePkcs8,
            byte[] myPublicSpki,
            String myKid,
            long senderUid,
            long target,
            String clientId,
            String mediaKind,
            String body,
            String epkB64Url,
            String envKid,
            String wrappedB64Url
    ) throws GeneralSecurityException {
        if (!isEncryptedBody(body)) {
            throw new GeneralSecurityException("Corpo não E2EE");
        }
        String rest = body.substring(PREFIX.length());
        int dot = rest.indexOf('.');
        if (dot <= 0 || rest.indexOf('.', dot + 1) != -1) {
            throw new GeneralSecurityException("Corpo E2EE malformado");
        }
        byte[] msgIv = fromB64Url(rest.substring(0, dot));
        byte[] ctTag = fromB64Url(rest.substring(dot + 1));
        if (msgIv.length != 12 || ctTag.length < 16) {
            throw new GeneralSecurityException("Corpo E2EE inválido");
        }
        byte[] dek = unwrapDek(myPrivatePkcs8, myPublicSpki, myKid, senderUid, target, clientId, epkB64Url, envKid, wrappedB64Url);
        String aadKind = (mediaKind == null || mediaKind.isEmpty()) ? "text" : mediaKind;
        byte[] msgAad = utf8("fc-e2ee-v1|msg|" + senderUid + "|" + target + "|" + clientId + "|" + aadKind);
        byte[] pt = aesGcmDecrypt(dek, msgIv, ctTag, msgAad);
        return parsePayloadJson(new String(pt, StandardCharsets.UTF_8), dek);
    }

    public static byte[] decryptMedia(
            byte[] myPrivatePkcs8,
            byte[] myPublicSpki,
            String myKid,
            long senderUid,
            long target,
            String clientId,
            String mediaKind,
            byte[] mediaEnvelope,
            String epkB64Url,
            String envKid,
            String wrappedB64Url
    ) throws GeneralSecurityException {
        if (!isEncryptedMedia(mediaEnvelope)) {
            throw new GeneralSecurityException("Mídia E2EE inválida");
        }
        byte[] dek = unwrapDek(myPrivatePkcs8, myPublicSpki, myKid, senderUid, target, clientId, epkB64Url, envKid, wrappedB64Url);
        byte[] mediaIv = Arrays.copyOfRange(mediaEnvelope, 4, 16);
        byte[] ctTag = Arrays.copyOfRange(mediaEnvelope, 16, mediaEnvelope.length);
        byte[] mediaAad = utf8("fc-e2ee-v1|media|" + senderUid + "|" + target + "|" + clientId + "|" + mediaKind);
        return aesGcmDecrypt(dek, mediaIv, ctTag, mediaAad);
    }

    public static String deviceFingerprint(long uid, String kid, byte[] spki) throws GeneralSecurityException {
        validateSpki(spki);
        byte[] prefix = utf8("fc-device-v1|" + uid + "|" + kid + "|");
        return formatBlocks(sha256(concat(prefix, spki)));
    }

    public static String safetyNumber(long uid1, List<String> kids1, long uid2, List<String> kids2)
            throws GeneralSecurityException {
        long aUid;
        List<String> aKids;
        long bUid;
        List<String> bKids;
        if (uid1 <= uid2) {
            aUid = uid1; aKids = kids1; bUid = uid2; bKids = kids2;
        } else {
            aUid = uid2; aKids = kids2; bUid = uid1; bKids = kids1;
        }
        String input = "fc-safety-v1|" + aUid + ":" + joinSortedUnique(aKids) + "|" + bUid + ":" + joinSortedUnique(bKids);
        return formatBlocks(sha256(utf8(input)));
    }

    private static String joinSortedUnique(List<String> items) {
        if (items == null || items.isEmpty()) return "";
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String s : items) {
            if (s != null && !s.isEmpty()) set.add(s);
        }
        List<String> sorted = new ArrayList<>(set);
        Collections.sort(sorted);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(sorted.get(i));
        }
        return sb.toString();
    }

    private static String formatBlocks(byte[] hash) {
        ByteBuffer bb = ByteBuffer.wrap(hash);
        StringBuilder sb = new StringBuilder(23);
        for (int i = 0; i < 4; i++) {
            if (i > 0) sb.append(' ');
            long u32 = Integer.toUnsignedLong(bb.getInt(i * 4));
            sb.append(String.format(Locale.ROOT, "%05d", u32 % 100000L));
        }
        return sb.toString();
    }

    private static PublicKey importPublicSpki(byte[] spki) throws GeneralSecurityException {
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spki));
    }

    private static PrivateKey importPrivatePkcs8(byte[] pkcs8) throws GeneralSecurityException {
        return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
    }

    private static byte[] ecdh(PrivateKey priv, PublicKey pub) throws GeneralSecurityException {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(priv);
        ka.doPhase(pub, true);
        byte[] secret = ka.generateSecret();
        if (secret.length == 32) return secret;
        byte[] out = new byte[32];
        if (secret.length > 32) {
            System.arraycopy(secret, secret.length - 32, out, 0, 32);
        } else {
            System.arraycopy(secret, 0, out, 32 - secret.length, secret.length);
        }
        return out;
    }

    private static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update(info);
        mac.update((byte) 1);
        return mac.doFinal();
    }

    private static byte[] aesGcmEncrypt(byte[] key, byte[] iv, byte[] pt, byte[] aad) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        c.updateAAD(aad);
        return c.doFinal(pt);
    }

    private static byte[] aesGcmDecrypt(byte[] key, byte[] iv, byte[] ct, byte[] aad) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        c.updateAAD(aad);
        return c.doFinal(ct);
    }

    private static byte[] sha256(byte[] data) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static byte[] randomBytes(int len) {
        byte[] b = new byte[len];
        RNG.nextBytes(b);
        return b;
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] concat(byte[]... arrays) {
        int total = 0;
        for (byte[] a : arrays) total += a.length;
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] a : arrays) {
            System.arraycopy(a, 0, out, pos, a.length);
            pos += a.length;
        }
        return out;
    }

    public static String toB64Url(byte[] bytes) {
        return B64URL_ENC.encodeToString(bytes);
    }

    public static byte[] fromB64Url(String s) throws GeneralSecurityException {
        if (s == null || s.isEmpty()) throw new GeneralSecurityException("Base64url vazio");
        try {
            return B64URL_DEC.decode(s);
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("Base64url inválido", e);
        }
    }

    private static String toHex(byte[] bytes, int count) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[count * 2];
        for (int i = 0; i < count; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(out);
    }

    private static byte[] hexToBytes(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }

    static String buildPayloadJson(String mediaKind, String text) {
        if ("image".equals(mediaKind)) {
            return "{\"v\":1,\"t\":\"image\",\"b\":\"" + escapeJson(text) + "\",\"m\":\"image/jpeg\"}";
        }
        if ("audio".equals(mediaKind)) {
            return "{\"v\":1,\"t\":\"audio\",\"b\":\"\",\"m\":\"audio/mp4\"}";
        }
        return "{\"v\":1,\"t\":\"text\",\"b\":\"" + escapeJson(text) + "\"}";
    }

    private static String escapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
            }
        }
        return sb.toString();
    }

    static DecryptedPayload parsePayloadJson(String json, byte[] dek) throws GeneralSecurityException {
        JsonCursor cur = new JsonCursor(json);
        cur.skipWs();
        cur.expect('{');
        int v = -1;
        String t = null;
        String b = null;
        String m = "";
        boolean first = true;
        while (true) {
            cur.skipWs();
            if (cur.peek() == '}') {
                cur.pos++;
                break;
            }
            if (!first) cur.expect(',');
            first = false;
            cur.skipWs();
            String key = cur.readString();
            cur.skipWs();
            cur.expect(':');
            cur.skipWs();
            if ("v".equals(key)) {
                v = cur.readInt();
            } else if ("t".equals(key)) {
                t = cur.readString();
            } else if ("b".equals(key)) {
                b = cur.readString();
            } else if ("m".equals(key)) {
                m = cur.readString();
            } else {
                cur.skipValue();
            }
        }
        cur.skipWs();
        if (cur.pos != cur.s.length() || v != 1 || t == null || b == null) {
            throw new GeneralSecurityException("Payload JSON E2EE inválido");
        }
        return new DecryptedPayload(v, t, b, m, dek);
    }

    private static final class JsonCursor {
        final String s;
        int pos;

        JsonCursor(String s) { this.s = s; }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        char peek() throws GeneralSecurityException {
            if (pos >= s.length()) throw new GeneralSecurityException("JSON truncado");
            return s.charAt(pos);
        }

        void expect(char ch) throws GeneralSecurityException {
            if (peek() != ch) throw new GeneralSecurityException("JSON inesperado");
            pos++;
        }

        String readString() throws GeneralSecurityException {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= s.length()) throw new GeneralSecurityException("Escape truncado");
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) throw new GeneralSecurityException("Unicode truncado");
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default:
                            throw new GeneralSecurityException("Escape JSON inválido");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new GeneralSecurityException("String JSON sem fechamento");
        }

        int readInt() throws GeneralSecurityException {
            int start = pos;
            if (pos < s.length() && s.charAt(pos) == '-') pos++;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            if (pos == start) throw new GeneralSecurityException("Inteiro JSON inválido");
            try {
                return Integer.parseInt(s.substring(start, pos));
            } catch (NumberFormatException e) {
                throw new GeneralSecurityException("Inteiro JSON inválido", e);
            }
        }

        void skipValue() throws GeneralSecurityException {
            skipWs();
            char c = peek();
            if (c == '"') {
                readString();
            } else if (c == '{') {
                pos++;
                boolean first = true;
                while (true) {
                    skipWs();
                    if (peek() == '}') { pos++; return; }
                    if (!first) expect(',');
                    first = false;
                    skipWs();
                    readString();
                    skipWs();
                    expect(':');
                    skipValue();
                }
            } else if (c == '[') {
                pos++;
                boolean first = true;
                while (true) {
                    skipWs();
                    if (peek() == ']') { pos++; return; }
                    if (!first) expect(',');
                    first = false;
                    skipValue();
                }
            } else {
                while (pos < s.length()) {
                    char ch = s.charAt(pos);
                    if (ch == ',' || ch == '}' || ch == ']' || Character.isWhitespace(ch)) break;
                    pos++;
                }
            }
        }
    }
}
