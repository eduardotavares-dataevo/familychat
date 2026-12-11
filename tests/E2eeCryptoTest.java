import br.com.dataevo.familychat.E2eeCrypto;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/** Unit tests + CLI helper for Java <-> Node WebCrypto E2EE interoperability. */
public class E2eeCryptoTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            runCli(args);
            return;
        }
        runUnitTests();
        System.out.println("E2eeCryptoTest OK");
    }

    private static void runUnitTests() throws Exception {
        E2eeCrypto.DeviceKeyPair alice = E2eeCrypto.generateDeviceKeyPair();
        E2eeCrypto.DeviceKeyPair bob = E2eeCrypto.generateDeviceKeyPair();
        check(alice.publicSpki.length == 91, "Alice SPKI must be 91 bytes");
        check(alice.pubSpkiB64Url.length() == 122, "Alice SPKI b64url must be 122 chars");
        check(alice.kid.length() == 32, "Alice kid must be 32 hex chars");
        check(alice.kid.equals(E2eeCrypto.computeKid(alice.publicSpki)), "kid deterministic");

        List<E2eeCrypto.RecipientDevice> devices = Arrays.asList(
                new E2eeCrypto.RecipientDevice(10L, alice.kid, alice.pubSpkiB64Url),
                new E2eeCrypto.RecipientDevice(20L, bob.kid, bob.pubSpkiB64Url)
        );

        String plain = "Olá família! 🏃‍♂️ café & pão de queijo \"100%\"\nlinha 2";
        byte[] fakeJpeg = new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff, 0x11, 0x22, 0x33, (byte) 0xff, (byte) 0xd9};
        E2eeCrypto.EncryptedMessage enc = E2eeCrypto.encryptMessage(1L, 2L, "cid-unit-0001", "image", plain, fakeJpeg, devices);

        check(E2eeCrypto.isEncryptedBody(enc.body), "body must start with e2ee1:");
        check(E2eeCrypto.isEncryptedMedia(enc.mediaEnvelope), "media must start with E2E1");
        check(enc.envelopes.size() == 2, "must have 2 envelopes");
        E2eeCrypto.EnvelopeItem bobEnv = enc.envelopes.get(20L);
        check(bobEnv != null && bobEnv.wrappedB64Url.length() == 80, "wrapped DEK must be 80 b64url chars");

        // Bob decrypts text and media
        E2eeCrypto.DecryptedPayload dec = E2eeCrypto.decryptMessage(
                bob.privatePkcs8, bob.publicSpki, bob.kid,
                1L, 2L, "cid-unit-0001", "image",
                enc.body, enc.epkB64Url, bobEnv.kid, bobEnv.wrappedB64Url
        );
        check("image".equals(dec.type), "type must be image");
        check(plain.equals(dec.body), "decrypted body must match UTF-8/emoji plaintext");
        check("image/jpeg".equals(dec.mime), "mime must be image/jpeg");

        byte[] decMedia = E2eeCrypto.decryptMedia(
                bob.privatePkcs8, bob.publicSpki, bob.kid,
                1L, 2L, "cid-unit-0001", "image",
                enc.mediaEnvelope, enc.epkB64Url, bobEnv.kid, bobEnv.wrappedB64Url
        );
        check(Arrays.equals(fakeJpeg, decMedia), "decrypted media must match original bytes");

        // Negative: tampered target AAD must fail
        boolean failed = false;
        try {
            E2eeCrypto.decryptMessage(
                    bob.privatePkcs8, bob.publicSpki, bob.kid,
                    1L, 99L, "cid-unit-0001", "image",
                    enc.body, enc.epkB64Url, bobEnv.kid, bobEnv.wrappedB64Url
            );
        } catch (GeneralSecurityException expected) {
            failed = true;
        }
        check(failed, "tampered AAD must fail decryption");

        // Safety number symmetry
        String snAB = E2eeCrypto.safetyNumber(1L, Collections.singletonList(alice.kid), 2L, Collections.singletonList(bob.kid));
        String snBA = E2eeCrypto.safetyNumber(2L, Collections.singletonList(bob.kid), 1L, Collections.singletonList(alice.kid));
        check(snAB.equals(snBA) && snAB.matches("\\d{5} \\d{5} \\d{5} \\d{5}"), "safety number symmetric & formatted");

        String fp = E2eeCrypto.deviceFingerprint(1L, alice.kid, alice.publicSpki);
        check(fp.matches("\\d{5} \\d{5} \\d{5} \\d{5}"), "device fingerprint formatted");
    }

    private static void runCli(String[] args) throws Exception {
        String cmd = args[0];
        if ("--gen".equals(cmd)) {
            E2eeCrypto.DeviceKeyPair kp = E2eeCrypto.generateDeviceKeyPair();
            System.out.println(Base64.getEncoder().encodeToString(kp.privatePkcs8) + "|" + kp.pubSpkiB64Url + "|" + kp.kid);
        } else if ("--encrypt".equals(cmd)) {
            // --encrypt senderUid target clientId mediaKind textB64 mediaB64 sid kid pubSpki
            long senderUid = Long.parseLong(args[1]);
            long target = Long.parseLong(args[2]);
            String clientId = args[3];
            String mediaKind = "none".equals(args[4]) ? null : args[4];
            String text = new String(Base64.getDecoder().decode(args[5]), StandardCharsets.UTF_8);
            byte[] media = "none".equals(args[6]) ? null : Base64.getDecoder().decode(args[6]);
            long sid = Long.parseLong(args[7]);
            String kid = args[8];
            String pubSpki = args[9];
            E2eeCrypto.EncryptedMessage enc = E2eeCrypto.encryptMessage(
                    senderUid, target, clientId, mediaKind, text, media,
                    Collections.singletonList(new E2eeCrypto.RecipientDevice(sid, kid, pubSpki))
            );
            E2eeCrypto.EnvelopeItem env = enc.envelopes.get(sid);
            String mediaOut = enc.mediaEnvelope == null ? "none" : Base64.getEncoder().encodeToString(enc.mediaEnvelope);
            System.out.println(enc.body + "|" + enc.epkB64Url + "|" + env.kid + "|" + env.wrappedB64Url + "|" + mediaOut);
        } else if ("--decrypt".equals(cmd)) {
            // --decrypt privPkcs8B64 pubSpkiB64Url myKid senderUid target clientId mediaKind body epk envKid w
            byte[] priv = Base64.getDecoder().decode(args[1]);
            byte[] spki = E2eeCrypto.fromB64Url(args[2]);
            String myKid = args[3];
            long senderUid = Long.parseLong(args[4]);
            long target = Long.parseLong(args[5]);
            String clientId = args[6];
            String mediaKind = "none".equals(args[7]) ? null : args[7];
            E2eeCrypto.DecryptedPayload dec = E2eeCrypto.decryptMessage(
                    priv, spki, myKid, senderUid, target, clientId, mediaKind,
                    args[8], args[9], args[10], args[11]
            );
            System.out.println(dec.type + "|" + Base64.getEncoder().encodeToString(dec.body.getBytes(StandardCharsets.UTF_8)));
        } else if ("--decrypt-media".equals(cmd)) {
            // --decrypt-media privPkcs8B64 pubSpkiB64Url myKid senderUid target clientId mediaKind mediaEnvB64 epk envKid w
            byte[] priv = Base64.getDecoder().decode(args[1]);
            byte[] spki = E2eeCrypto.fromB64Url(args[2]);
            String myKid = args[3];
            long senderUid = Long.parseLong(args[4]);
            long target = Long.parseLong(args[5]);
            String clientId = args[6];
            String mediaKind = args[7];
            byte[] envBytes = Base64.getDecoder().decode(args[8]);
            byte[] plain = E2eeCrypto.decryptMedia(
                    priv, spki, myKid, senderUid, target, clientId, mediaKind,
                    envBytes, args[9], args[10], args[11]
            );
            System.out.println(Base64.getEncoder().encodeToString(plain));
        } else if ("--fingerprint".equals(cmd)) {
            long uid = Long.parseLong(args[1]);
            String kid = args[2];
            byte[] spki = E2eeCrypto.fromB64Url(args[3]);
            System.out.println(E2eeCrypto.deviceFingerprint(uid, kid, spki));
        } else if ("--safety".equals(cmd)) {
            long u1 = Long.parseLong(args[1]);
            List<String> k1 = Arrays.asList(args[2].split(","));
            long u2 = Long.parseLong(args[3]);
            List<String> k2 = Arrays.asList(args[4].split(","));
            System.out.println(E2eeCrypto.safetyNumber(u1, k1, u2, k2));
        } else {
            throw new IllegalArgumentException("Unknown command: " + cmd);
        }
    }
}
