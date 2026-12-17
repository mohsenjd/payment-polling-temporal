package com.example.paymentpolling.notification;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts webhook secrets at rest with AES-256-GCM and a random 96-bit nonce, under a ring of keys with ids, so the
 * key can be rotated: new secrets use the current key, any configured key decrypts, and re-encryption moves old rows
 * to the current key (see {@code SecretKeyRotation}).
 * <ul>
 *   <li>{@code v2:<keyId>:<base64(nonce|ct|tag)>}, written now. The associated data is the key id and the merchant,
 *       so a ciphertext copied to another merchant's row, or relabelled with another key id, doesn't decrypt.</li>
 *   <li>{@code v1:<base64(...)>}, written before key ids existed, under the key with id {@value #DEFAULT_KEY_ID};
 *       still read.</li>
 * </ul>
 * In production the keys come from a secret manager (or the encryption is done by a KMS).
 */
public final class SecretCipher {

    /** The id of the single {@code demo.merchant.secret-encryption-key}, and of {@code v1:} ciphertexts. */
    public static final String DEFAULT_KEY_ID = "default";

    private static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final String V1 = "v1:";
    private static final String V2 = "v2:";
    private static final int NONCE = 12;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, SecretKeySpec> keys;
    private final String currentKeyId;

    /** One key, id {@value #DEFAULT_KEY_ID}. @param base64Key 32 bytes, base64 */
    public SecretCipher(String base64Key) {
        this(Map.of(DEFAULT_KEY_ID, base64Key == null ? "" : base64Key), DEFAULT_KEY_ID);
    }

    /**
     * @param base64Keys   key id → 32 bytes, base64
     * @param currentKeyId the key new secrets are encrypted with; must be one of them
     */
    public SecretCipher(Map<String, String> base64Keys, String currentKeyId) {
        if (base64Keys == null || base64Keys.isEmpty()) {
            throw new IllegalArgumentException("demo.merchant.secret-encryption-keys must have at least one key");
        }
        var ring = new LinkedHashMap<String, SecretKeySpec>();
        base64Keys.forEach((id, value) -> {
            if (id == null || !KEY_ID.matcher(id).matches()) {
                throw new IllegalArgumentException("Webhook secret encryption key id '" + id
                        + "' must be 1-32 letters, digits, '-' or '_'");
            }
            ring.put(id, key(id, value));
        });
        if (currentKeyId == null || !ring.containsKey(currentKeyId)) {
            throw new IllegalArgumentException("demo.merchant.secret-encryption-key-id is '" + currentKeyId
                    + "', which is not one of the configured keys " + ring.keySet());
        }
        this.keys = Map.copyOf(ring);
        this.currentKeyId = currentKeyId;
    }

    private static SecretKeySpec key(String id, String base64Key) {
        String name = DEFAULT_KEY_ID.equals(id) ? "demo.merchant.secret-encryption-key"
                : "demo.merchant.secret-encryption-keys." + id;
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64Key == null ? "" : base64Key.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(name + " must be base64");
        }
        if (raw.length != 32) {
            throw new IllegalArgumentException(name + " must be 32 bytes (base64), not " + raw.length);
        }
        return new SecretKeySpec(raw, "AES");
    }

    public String currentKeyId() {
        return currentKeyId;
    }

    public Set<String> keyIds() {
        return keys.keySet();
    }

    /** The id of the key a stored ciphertext was written with (configured or not). */
    public static String keyIdOf(String stored) {
        if (stored.startsWith(V1)) {
            return DEFAULT_KEY_ID;
        }
        if (stored.startsWith(V2)) {
            int end = stored.indexOf(':', V2.length());
            if (end > V2.length()) {
                return stored.substring(V2.length(), end);
            }
        }
        throw new IllegalStateException("Unknown webhook secret format");
    }

    /** True if it isn't in the current format under the current key. */
    public boolean needsReEncryption(String stored) {
        return !stored.startsWith(V2 + currentKeyId + ":");
    }

    public String encrypt(String merchantId, String secret) {
        byte[] nonce = new byte[NONCE];
        RANDOM.nextBytes(nonce);
        byte[] ct = run(Cipher.ENCRYPT_MODE, keys.get(currentKeyId), nonce, aad(currentKeyId, merchantId),
                secret.getBytes(StandardCharsets.UTF_8));
        byte[] out = Arrays.copyOf(nonce, NONCE + ct.length);
        System.arraycopy(ct, 0, out, NONCE, ct.length);
        return V2 + currentKeyId + ":" + Base64.getEncoder().encodeToString(out);
    }

    public String decrypt(String merchantId, String stored) {
        String keyId = keyIdOf(stored);
        SecretKeySpec key = keys.get(keyId);
        if (key == null) {
            throw new IllegalStateException("Webhook secret is encrypted with key '" + keyId
                    + "', which is not configured (demo.merchant.secret-encryption-keys)");
        }
        boolean v1 = stored.startsWith(V1);
        byte[] in = Base64.getDecoder().decode(stored.substring(v1 ? V1.length() : V2.length() + keyId.length() + 1));
        byte[] pt = run(Cipher.DECRYPT_MODE, key, Arrays.copyOf(in, NONCE),
                v1 ? merchantId.getBytes(StandardCharsets.UTF_8) : aad(keyId, merchantId),
                Arrays.copyOfRange(in, NONCE, in.length));
        return new String(pt, StandardCharsets.UTF_8);
    }

    private static byte[] aad(String keyId, String merchantId) {
        return ("v2:" + keyId + ":" + merchantId).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] run(int mode, SecretKeySpec key, byte[] nonce, byte[] aad, byte[] data) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, key, new GCMParameterSpec(128, nonce));
            c.updateAAD(aad);
            return c.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Webhook secret could not be " + (mode == Cipher.ENCRYPT_MODE ? "encrypted" : "decrypted")
                    + " (wrong demo.merchant.secret-encryption-key?)", e);
        }
    }
}
