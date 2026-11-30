package com.siwei;

import com.siwei.endpoint.CredentialCipher;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.test.context.DynamicPropertyRegistry;

public final class TestCredentialKeys {
    private static final SecureRandom RANDOM = new SecureRandom();
    public static final String FIRST = "fixture=" + newKey();
    public static final String NEXT = "rotated=" + newKey();

    private TestCredentialKeys() {}

    public static CredentialCipher cipher() { return new CredentialCipher("fixture", FIRST, ""); }

    public static Map<String, Object> properties() {
        return Map.of("ENDPOINT_CREDENTIAL_ACTIVE_KEY", "fixture", "ENDPOINT_CREDENTIAL_KEYS", FIRST);
    }

    public static void register(DynamicPropertyRegistry registry) {
        properties().forEach((name, value) -> registry.add(name, () -> value));
    }

    public static String newKey() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    static String legacySecret(String password, String revisionId, String oldDatabasePassword) throws Exception {
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        var spec = new PBEKeySpec(oldDatabasePassword.toCharArray(), nonce, 100_000, 256);
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(revisionId.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(nonce) + ":"
                + Base64.getEncoder().encodeToString(cipher.doFinal(password.getBytes(StandardCharsets.UTF_8)));
    }
}
