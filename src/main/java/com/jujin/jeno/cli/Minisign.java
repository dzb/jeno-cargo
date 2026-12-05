package com.jujin.jeno.cli;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * Minimal minisign verification for upgrade and tests (no signing).
 *
 * <p>Only the file's primary signature is verified. A trusted comment's global
 * signature is parsed past but does not participate in any decision.
 */
final class Minisign {

    private static final byte[] ED25519_SPKI_PREFIX = {
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };

    private Minisign() {}

    record PublicKeyValue(byte[] keyId, byte[] key) {
        boolean sameAs(PublicKeyValue other) {
            return other != null
                    && Arrays.equals(keyId, other.keyId)
                    && Arrays.equals(key, other.key);
        }
    }

    static PublicKeyValue parsePublicKey(String text) {
        String encoded = firstBase64(text);
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (bytes.length != 42) {
            throw new IllegalArgumentException("minisign public key is not 42 bytes");
        }
        String algorithm = new String(bytes, 0, 2, StandardCharsets.US_ASCII);
        if (!algorithm.equals("Ed")) {
            throw new IllegalArgumentException("unsupported minisign public key algorithm '"
                    + algorithm + "'");
        }
        return new PublicKeyValue(Arrays.copyOfRange(bytes, 2, 10),
                Arrays.copyOfRange(bytes, 10, 42));
    }

    static boolean verify(byte[] data, String signatureText, PublicKeyValue publicKey) {
        String encoded = signatureBase64(signatureText);
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (bytes.length != 74) {
            throw new IllegalArgumentException("minisign signature is not 74 bytes");
        }
        String algorithm = new String(bytes, 0, 2, StandardCharsets.US_ASCII);
        if (!algorithm.equals("ED") && !algorithm.equals("Ed")) {
            throw new IllegalArgumentException("unsupported minisign signature algorithm '"
                    + algorithm + "'");
        }
        if (!Arrays.equals(publicKey.keyId(), Arrays.copyOfRange(bytes, 2, 10))) {
            return false;
        }
        byte[] message = algorithm.equals("ED") ? Blake2b.hash512(data) : data;
        try {
            byte[] spki = new byte[ED25519_SPKI_PREFIX.length + 32];
            System.arraycopy(ED25519_SPKI_PREFIX, 0, spki, 0, ED25519_SPKI_PREFIX.length);
            System.arraycopy(publicKey.key(), 0, spki, ED25519_SPKI_PREFIX.length, 32);
            PublicKey key;
            try {
                key = KeyFactory.getInstance("Ed25519")
                        .generatePublic(new X509EncodedKeySpec(spki));
            } catch (InvalidKeySpecException e) {
                return false;  // not a valid Ed25519 point
            }
            Signature verifier = Signature.getInstance("Ed25519");
            try {
                verifier.initVerify(key);
                verifier.update(message);
                return verifier.verify(Arrays.copyOfRange(bytes, 10, 74));
            } catch (InvalidKeyException | SignatureException e) {
                return false;
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("cannot verify minisign signature: "
                    + e.getMessage(), e);
        }
    }

    private static String firstBase64(String text) {
        for (String line : text.split("\\R")) {
            String stripped = line.strip();
            if (!stripped.isEmpty() && !stripped.startsWith("untrusted comment:")) {
                return stripped;
            }
        }
        throw new IllegalArgumentException("no minisign public key data");
    }

    private static String signatureBase64(String text) {
        for (String line : text.split("\\R")) {
            String stripped = line.strip();
            if (!stripped.isEmpty() && !stripped.startsWith("untrusted comment:")
                    && !stripped.startsWith("trusted comment:")) {
                return stripped;
            }
        }
        throw new IllegalArgumentException("no minisign signature data");
    }
}
