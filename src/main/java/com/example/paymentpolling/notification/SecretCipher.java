package com.example.paymentpolling.notification;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts webhook secrets at rest: AES-256-GCM with a random 96-bit nonce, stored as {@code v1:<base64(nonce|ct|tag)>}.
 * The secret is bound to its merchant (as associated data), so a ciphertext copied to another merchant's row doesn't
 * decrypt. In production the key comes from a secret manager (or the encryption is done by a KMS).
 */
public final class SecretCipher {

    private static final String PREFIX = "v1:";
    private static final int NONCE = 12;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;

    /** @param base64Key 32 bytes, base64 */
    public SecretCipher(String base64Key) {
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64Key == null ? "" : base64Key.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("demo.merchant.secret-encryption-key must be base64");
        }
        if (raw.length != 32) {
            throw new IllegalArgumentException("demo.merchant.secret-encryption-key must be 32 bytes (base64), not " + raw.length);
        }
        this.key = new SecretKeySpec(raw, "AES");
    }

    public String encrypt(String merchantId, String secret) {
        byte[] nonce = new byte[NONCE];
        RANDOM.nextBytes(nonce);
        byte[] ct = run(Cipher.ENCRYPT_MODE, nonce, merchantId, secret.getBytes(StandardCharsets.UTF_8));
        byte[] out = Arrays.copyOf(nonce, NONCE + ct.length);
        System.arraycopy(ct, 0, out, NONCE, ct.length);
        return PREFIX + Base64.getEncoder().encodeToString(out);
    }

    public String decrypt(String merchantId, String stored) {
        if (!stored.startsWith(PREFIX)) {
            throw new IllegalStateException("Unknown webhook secret format");
        }
        byte[] in = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
        byte[] pt = run(Cipher.DECRYPT_MODE, Arrays.copyOf(in, NONCE), merchantId, Arrays.copyOfRange(in, NONCE, in.length));
        return new String(pt, StandardCharsets.UTF_8);
    }

    private byte[] run(int mode, byte[] nonce, String merchantId, byte[] data) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, key, new GCMParameterSpec(128, nonce));
            c.updateAAD(merchantId.getBytes(StandardCharsets.UTF_8));
            return c.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Webhook secret could not be " + (mode == Cipher.ENCRYPT_MODE ? "encrypted" : "decrypted")
                    + " (wrong demo.merchant.secret-encryption-key?)", e);
        }
    }
}
