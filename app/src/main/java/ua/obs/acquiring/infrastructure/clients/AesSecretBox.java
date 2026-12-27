package ua.obs.acquiring.infrastructure.clients;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ua.obs.acquiring.application.SecretBox;

/** AES-256-GCM: a 12-byte nonce, then the ciphertext with its tag. */
@Component
class AesSecretBox implements SecretBox {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SecretKeySpec key;

    AesSecretBox(@Value("${acquiring.secret-key}") String encoded) {
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(encoded); } catch (IllegalArgumentException malformed) { bytes = new byte[0]; }
        if (bytes.length != 32) throw new IllegalArgumentException("acquiring.secret-key must be 32 bytes in Base64");
        key = new SecretKeySpec(bytes, "AES");
    }
    @Override public byte[] seal(UUID merchantId, byte[] secret) {
        var nonce = new byte[12]; RANDOM.nextBytes(nonce);
        var sealed = run(Cipher.ENCRYPT_MODE, merchantId, nonce, secret);
        return ByteBuffer.allocate(nonce.length + sealed.length).put(nonce).put(sealed).array();
    }
    @Override public byte[] open(UUID merchantId, byte[] sealed) {
        return run(Cipher.DECRYPT_MODE, merchantId, java.util.Arrays.copyOf(sealed, 12), java.util.Arrays.copyOfRange(sealed, 12, sealed.length));
    }
    private byte[] run(int mode, UUID merchantId, byte[] nonce, byte[] input) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(("obs-acquiring-callback:" + merchantId).getBytes(StandardCharsets.US_ASCII));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException failure) { throw new IllegalStateException("CALLBACK_SECRET_UNREADABLE", failure); }
    }
}
