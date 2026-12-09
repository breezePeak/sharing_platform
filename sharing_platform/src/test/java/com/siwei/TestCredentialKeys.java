package com.siwei;

import com.siwei.endpoint.CredentialCipher;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.mock.env.MockEnvironment;

public final class TestCredentialKeys {
    private static final SecureRandom RANDOM = new SecureRandom();
    private TestCredentialKeys() {}

    public static CredentialCipher cipher() { return new CredentialCipher(new MockEnvironment()); }

    public static String newKey() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    public static String previousSecret(String password, String revisionId, String keyEntry) throws Exception {
        String[] key = keyEntry.split("=", 2);
        String prefix = "v1:" + key[0] + ":";
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        return prefix + secret(password, prefix + revisionId, nonce, Base64.getDecoder().decode(key[1]));
    }

    static String legacySecret(String password, String revisionId, String oldDatabasePassword) throws Exception {
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        var spec = new PBEKeySpec(oldDatabasePassword.toCharArray(), nonce, 100_000, 256);
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        return secret(password, revisionId, nonce, key);
    }

    private static String secret(String password, String aad, byte[] nonce, byte[] key) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(nonce) + ":"
                + Base64.getEncoder().encodeToString(cipher.doFinal(password.getBytes(StandardCharsets.UTF_8)));
    }
}
