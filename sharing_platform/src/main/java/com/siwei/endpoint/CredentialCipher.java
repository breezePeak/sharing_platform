package com.siwei.endpoint;

import com.siwei.config.DatabaseProperties;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

@Component
public class CredentialCipher {
    private final String databasePassword;
    public CredentialCipher(DatabaseProperties database) { this.databasePassword = database.getPassword(); }

    public String encrypt(String value, String revisionId) {
        byte[] nonce = new byte[12]; new SecureRandom().nextBytes(nonce);
        try {
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, nonce, revisionId);
            return Base64.getEncoder().encodeToString(nonce) + ":"
                    + Base64.getEncoder().encodeToString(cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) { throw new IllegalStateException("凭据加密失败"); }
    }

    public String decrypt(EndpointRevision revision) {
        if (revision.secret == null) return "";
        try {
            String[] parts = revision.secret.split(":", -1);
            return new String(cipher(Cipher.DECRYPT_MODE, Base64.getDecoder().decode(parts[0]), revision.id)
                    .doFinal(Base64.getDecoder().decode(parts[1])), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException | IndexOutOfBoundsException e) {
            throw new IllegalStateException("连接密码无法读取，请重新保存连接密码");
        }
    }

    private Cipher cipher(int mode, byte[] nonce, String revisionId) throws GeneralSecurityException {
        if (databasePassword == null || databasePassword.isBlank()) throw new IllegalArgumentException("数据库密码未配置");
        var spec = new PBEKeySpec(databasePassword.toCharArray(), nonce, 100_000, 256);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        try {
            byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            try { cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce)); }
            finally { java.util.Arrays.fill(key, (byte) 0); }
        } finally { spec.clearPassword(); }
        cipher.updateAAD(revisionId.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
