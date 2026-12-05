package com.jujin.jeno.cli;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MinisignTest {

    private static final String EMPTY =
            "786a02f742015903c6c6fd852552d272912f4740e15847618a86e217f71f5419"
                    + "d25e1031afee585313896444934eb04b903a685b1448b755d56f701afe9be2ce";
    private static final String ABC =
            "ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d1"
                    + "7d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923";

    @Test
    void blake2bMatchesTheRfcVectors() {
        assertTrue(EMPTY.equals(HexFormat.of().formatHex(Blake2b.hash512(new byte[0]))));
        assertTrue(ABC.equals(HexFormat.of().formatHex(
                Blake2b.hash512("abc".getBytes(StandardCharsets.US_ASCII)))));
    }

    @Test
    void verifiesAMinisignEdSignature() throws Exception {
        byte[] data = resource("minisign/install.sh");
        String signature = new String(resource("minisign/install.sh.minisig"),
                StandardCharsets.UTF_8);
        String publicKey = new String(resource("minisign/minisign.pub"),
                StandardCharsets.UTF_8);

        Minisign.PublicKeyValue key = Minisign.parsePublicKey(publicKey);
        assertTrue(Minisign.verify(data, signature, key));
        byte[] tampered = data.clone();
        tampered[0] ^= 1;
        assertFalse(Minisign.verify(tampered, signature, key));
        Minisign.PublicKeyValue other = new Minisign.PublicKeyValue(
                key.keyId(), key.key().clone());
        other.key()[0] ^= 1;
        assertFalse(Minisign.verify(data, signature, other));
    }

    @Test
    void verifiesARawEdSignature() throws Exception {
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var pair = generator.generateKeyPair();
        byte[] keyId = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        byte[] rawPublic = java.util.Arrays.copyOfRange(
                pair.getPublic().getEncoded(),
                pair.getPublic().getEncoded().length - 32,
                pair.getPublic().getEncoded().length);
        var signer = java.security.Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        byte[] data = "raw Ed message".getBytes(StandardCharsets.UTF_8);
        signer.update(data);
        byte[] signature = signer.sign();
        byte[] sigBytes = new byte[2 + 8 + 64];
        sigBytes[0] = 'E';
        sigBytes[1] = 'd';
        System.arraycopy(keyId, 0, sigBytes, 2, 8);
        System.arraycopy(signature, 0, sigBytes, 10, 64);
        String signatureText = "untrusted comment: raw\n"
                + java.util.Base64.getEncoder().encodeToString(sigBytes);
        var key = new Minisign.PublicKeyValue(keyId, rawPublic);
        assertTrue(Minisign.verify(data, signatureText, key));
    }

    private static byte[] resource(String path) throws Exception {
        try (InputStream in = MinisignTest.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("missing test resource " + path);
            }
            return in.readAllBytes();
        }
    }
}
