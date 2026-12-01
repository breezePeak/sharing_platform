package com.siwei.endpoint;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.spec.SecretKeySpec;

final class LocalCredentialKey {
    private LocalCredentialKey() {}

    static SecretKeySpec load(Path home, SecureRandom random) {
        Path directory = home.resolve(".sharing-platform");
        Path file = directory.resolve("endpoint.key");
        try {
            boolean posix = Files.getFileStore(home).supportsFileAttributeView("posix");
            if (posix) Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            else Files.createDirectories(directory);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException();
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                Path temporary = Files.createTempFile(directory, "endpoint-", ".key");
                byte[] generated = new byte[32];
                try {
                    random.nextBytes(generated);
                    Files.write(temporary, generated, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
                    // Publish the complete key once, even when multiple local instances start together.
                    try { Files.createLink(file, temporary); }
                    catch (FileAlreadyExistsException alreadyCreated) { }
                } finally {
                    Arrays.fill(generated, (byte) 0);
                    Files.delete(temporary);
                }
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException();
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(33);
                try {
                    if (bytes.length != 32) throw new IOException();
                    return new SecretKeySpec(bytes, "AES");
                } finally { Arrays.fill(bytes, (byte) 0); }
            }
        } catch (IOException | UnsupportedOperationException error) {
            throw new IllegalStateException("本机凭据密钥无法读取或保存，请检查用户目录下 .sharing-platform/endpoint.key");
        }
    }
}
