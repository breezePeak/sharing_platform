package com.siwei.endpoint;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

@Component
public class CredentialCipher {
    private static final Logger LOG = LoggerFactory.getLogger(CredentialCipher.class);
    private static final String BUILT_IN_KEY_ID = "local";
    private static final SecretKeySpec BUILT_IN_KEY = new SecretKeySpec(
            Base64.getDecoder().decode("8o2i6qNYEb4gvelOy6wtpQ9TCIRM+Pa7QttyEU7jG8I="), "AES");
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Map<String, SecretKeySpec> keys = new HashMap<>();
    private final String legacyPassword;

    public CredentialCipher(Environment environment) {
        boolean useDatabasePassword = environment.acceptsProfiles(Profiles.of("(local | default) & !prod & !test"));
        this.legacyPassword = environment.getProperty("ENDPOINT_CREDENTIAL_LEGACY_PASSWORD",
                useDatabasePassword ? environment.getProperty("spring.datasource.password", "") : "");
        keys.put(BUILT_IN_KEY_ID, BUILT_IN_KEY);
        loadKeyring(environment.getProperty("ENDPOINT_CREDENTIAL_KEYS", ""));
    }

    private void loadKeyring(String keyring) {
        if (keyring.isBlank()) return;
        try {
            for (String item : keyring.split(",", -1)) {
                if (item.trim().startsWith(BUILT_IN_KEY_ID + "=")) continue;
                String[] pair = item.trim().split("=", 2);
                if (pair.length != 2 || !pair[0].matches("[A-Za-z0-9_-]{1,40}") || keys.containsKey(pair[0]))
                    throw new IllegalArgumentException();
                byte[] bytes = Base64.getDecoder().decode(pair[1]);
                try {
                    if (bytes.length != 32) throw new IllegalArgumentException();
                    keys.put(pair[0], new SecretKeySpec(bytes, "AES"));
                } finally { Arrays.fill(bytes, (byte) 0); }
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("ENDPOINT_CREDENTIAL_KEYS 格式无效，须为不重复的 ID 和 Base64 编码的 32 字节密钥");
        }
    }

    public String encrypt(String value, String revisionId) {
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        String prefix = "v1:" + BUILT_IN_KEY_ID + ":";
        try {
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, BUILT_IN_KEY, nonce, prefix + revisionId);
            return prefix + Base64.getEncoder().encodeToString(nonce) + ":"
                    + Base64.getEncoder().encodeToString(cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) { throw new IllegalStateException("凭据加密失败"); }
    }

    public String decrypt(EndpointRevision revision) {
        if (revision.secret == null) return "";
        String[] parts = revision.secret.split(":", -1);
        try {
            if (parts.length == 2) {
                if (legacyPassword.isBlank()) throw failure(revision, "缺少 ENDPOINT_CREDENTIAL_LEGACY_PASSWORD");
                byte[] nonce = nonce(parts[0]);
                return decrypt(legacyKey(nonce), nonce, revision.id, parts[1]);
            }
            if (parts.length != 4 || !"v1".equals(parts[0]) || !parts[1].matches("[A-Za-z0-9_-]{1,40}"))
                throw new IllegalArgumentException();
            SecretKeySpec key = keys.get(parts[1]);
            if (key == null) throw failure(revision, "缺少密钥版本 " + parts[1]);
            return decrypt(key, nonce(parts[2]), "v1:" + parts[1] + ":" + revision.id, parts[3]);
        } catch (AEADBadTagException e) {
            throw failure(revision, "认证失败，密钥错误或密文损坏");
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw failure(revision, "密文格式损坏或版本不受支持");
        }
    }

    String rewrap(EndpointRevision revision) {
        boolean usesBuiltInKey = revision.secret.startsWith("v1:" + BUILT_IN_KEY_ID + ":");
        String password;
        try { password = decrypt(revision); }
        catch (IllegalStateException e) {
            if (usesBuiltInKey) throw e;
            LOG.warn("{}。已保留旧密文，请提供原密钥迁移或重新录入当前连接的登录密码。", e.getMessage());
            return revision.secret;
        }
        return usesBuiltInKey ? revision.secret : encrypt(password, revision.id);
    }

    private static IllegalStateException failure(EndpointRevision revision, String reason) {
        return new IllegalStateException("连接修订 " + revision.id + " 凭据无法读取，" + reason);
    }

    private static byte[] nonce(String encoded) {
        byte[] nonce = Base64.getDecoder().decode(encoded);
        if (nonce.length != 12) throw new IllegalArgumentException();
        return nonce;
    }

    private static String decrypt(SecretKeySpec key, byte[] nonce, String aad, String encoded) throws GeneralSecurityException {
        byte[] ciphertext = Base64.getDecoder().decode(encoded);
        if (ciphertext.length < 16) throw new IllegalArgumentException();
        return new String(cipher(Cipher.DECRYPT_MODE, key, nonce, aad).doFinal(ciphertext), StandardCharsets.UTF_8);
    }

    private SecretKeySpec legacyKey(byte[] nonce) throws GeneralSecurityException {
        var spec = new PBEKeySpec(legacyPassword.toCharArray(), nonce, 100_000, 256);
        try {
            byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            try { return new SecretKeySpec(key, "AES"); }
            finally { Arrays.fill(key, (byte) 0); }
        } finally { spec.clearPassword(); }
    }

    private static Cipher cipher(int mode, SecretKeySpec key, byte[] nonce, String aad) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
