package kr.nospo.nospo_backend.config;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class PrivateImageCipher {
    private static final byte VERSION = 1;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int HEADER_BYTES = 1 + NONCE_BYTES;
    static final int OVERHEAD_BYTES = HEADER_BYTES + TAG_BITS / Byte.SIZE;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    PrivateImageCipher(String encodedKey) {
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encodedKey);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("R2_PRIVATE_IMAGE_KEY must contain 32 Base64-encoded bytes");
        }
        if (decoded.length != 32) {
            throw new IllegalArgumentException("R2_PRIVATE_IMAGE_KEY must contain 32 Base64-encoded bytes");
        }
        key = new SecretKeySpec(decoded, "AES");
    }

    byte[] encrypt(String objectKey, byte[] png) throws GeneralSecurityException {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        byte[] stored = new byte[png.length + OVERHEAD_BYTES];
        ByteBuffer.wrap(stored).put(VERSION).put(nonce);
        cipher(Cipher.ENCRYPT_MODE, objectKey, nonce).doFinal(png, 0, png.length, stored, HEADER_BYTES);
        return stored;
    }

    byte[] decrypt(String objectKey, byte[] stored) throws GeneralSecurityException {
        if (stored.length <= OVERHEAD_BYTES || stored[0] != VERSION) {
            throw new GeneralSecurityException("Unrecognized encrypted image format");
        }
        byte[] nonce = Arrays.copyOfRange(stored, 1, HEADER_BYTES);
        return cipher(Cipher.DECRYPT_MODE, objectKey, nonce).doFinal(stored, HEADER_BYTES, stored.length - HEADER_BYTES);
    }

    private Cipher cipher(int mode, String objectKey, byte[] nonce) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(objectKey.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
