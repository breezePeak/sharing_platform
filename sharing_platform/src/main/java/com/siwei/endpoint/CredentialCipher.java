package com.siwei.endpoint;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

@Component
public class CredentialCipher {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final String activeKey;
    private final Map<String, SecretKeySpec> keys = new HashMap<>();
    private final String legacyPassword;

    @Autowired
    public CredentialCipher(Environment environment) {
        String active = environment.getProperty("ENDPOINT_CREDENTIAL_ACTIVE_KEY", "");
        String keyring = environment.getProperty("ENDPOINT_CREDENTIAL_KEYS", "");
        boolean useLocalKey = active.isBlank() && keyring.isBlank()
                && environment.acceptsProfiles(Profiles.of("(local | default) & !prod & !test"));
        this.activeKey = useLocalKey ? "local" : active;
        this.legacyPassword = environment.getProperty("ENDPOINT_CREDENTIAL_LEGACY_PASSWORD",
                useLocalKey ? environment.getProperty("spring.datasource.password", "") : "");
        if (useLocalKey) {
            Path home = Path.of(environment.getRequiredProperty("user.home"));
            keys.put(activeKey, LocalCredentialKey.load(home, RANDOM));
        } else loadKeyring(keyring);
    }

    public CredentialCipher(String activeKey, String keyring, String legacyPassword) {
        this.activeKey = activeKey;
        this.legacyPassword = legacyPassword;
        loadKeyring(keyring);
    }

    private void loadKeyring(String keyring) {
        if (activeKey.isBlank() || keyring.isBlank())
            throw new IllegalStateException("必须配置 ENDPOINT_CREDENTIAL_ACTIVE_KEY 和 ENDPOINT_CREDENTIAL_KEYS");
        try {
            for (String item : keyring.split(",", -1)) {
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
        if (!keys.containsKey(activeKey)) throw new IllegalStateException("凭据密钥列表缺少当前密钥");
    }

    public String encrypt(String value, String revisionId) {
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        String prefix = "v1:" + activeKey + ":";
        try {
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, keys.get(activeKey), nonce, prefix + revisionId);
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
        String password = decrypt(revision);
        return revision.secret.startsWith("v1:" + activeKey + ":") ? revision.secret : encrypt(password, revision.id);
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
