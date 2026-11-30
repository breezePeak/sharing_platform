package com.siwei.endpoint;

import java.nio.file.*;
import com.siwei.TestCredentialKeys;
import com.siwei.protocol.ControlledPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.*;

class EndpointUnitTest {
    @TempDir Path directory;
    @Test void localKeyIsGeneratedOnceAndSurvivesDatabasePasswordChange() throws Exception {
        var environment = new MockEnvironment().withProperty("user.home", directory.toString())
                .withProperty("spring.datasource.password", "original-test-password");
        var revision = new EndpointRevision();
        revision.id = "local-test";
        revision.secret = new CredentialCipher(environment).encrypt("test-credential", revision.id);
        Path key = directory.resolve(".sharing-platform/endpoint.key");
        assertThat(Files.size(key)).isEqualTo(32);
        byte[] original = Files.readAllBytes(key);

        environment.setProperty("spring.datasource.password", "changed-test-password");
        assertThat(new CredentialCipher(environment).decrypt(revision)).isEqualTo("test-credential");
        assertThat(Files.readAllBytes(key)).isEqualTo(original);

        Files.write(key, new byte[0]);
        assertThatThrownBy(() -> new CredentialCipher(environment))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("本机凭据密钥");
        assertThat(Files.size(key)).isZero();
    }

    @Test void productionRequiresAnExplicitKeyEvenIfLocalProfileIsAlsoActive() {
        var environment = new MockEnvironment().withProperty("user.home", directory.toString());
        environment.setActiveProfiles("local", "prod");
        assertThatThrownBy(() -> new CredentialCipher(environment))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ENDPOINT_CREDENTIAL_KEYS");
        assertThat(directory.resolve(".sharing-platform")).doesNotExist();
    }

    @Test void encryptionIsRandomizedBoundToRevisionAndFailsClosed() {
        CredentialCipher cipher = com.siwei.TestCredentialKeys.cipher();
        EndpointRevision r = new EndpointRevision(); r.id = "version-one"; r.secret = cipher.encrypt("canary", r.id);
        assertThat(r.secret).doesNotContain("canary").isNotEqualTo(cipher.encrypt("canary", r.id));
        assertThat(cipher.decrypt(r)).isEqualTo("canary");
        r.id = "version-two";
        assertThatThrownBy(() -> cipher.decrypt(r)).isInstanceOf(IllegalStateException.class);
        r.id = "version-one";
        assertThatThrownBy(() -> new CredentialCipher("fixture", "fixture=" + TestCredentialKeys.newKey(), "").decrypt(r))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("认证失败");
        assertThatThrownBy(() -> new CredentialCipher("rotated", TestCredentialKeys.NEXT, "").decrypt(r))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("缺少密钥版本 fixture");
        assertThatThrownBy(() -> new CredentialCipher("", "", ""))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ENDPOINT_CREDENTIAL_KEYS");
        assertThatThrownBy(() -> new CredentialCipher("fixture", "fixture=malformed", ""))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("格式无效");
        r.secret = r.secret.substring(0, r.secret.lastIndexOf(':') + 1) + "invalid!";
        assertThatThrownBy(() -> cipher.decrypt(r)).isInstanceOf(IllegalStateException.class).hasMessageContaining("密文格式损坏");
    }
    @Test void pathsRejectTraversalAndControlCharacters() {
        for (String value : new String[] {"../escape", "x/../escape", "/absolute", "a//b", "a\\b", "a\r\nDELE /", "-option", "."})
            assertThatThrownBy(() -> ControlledPaths.relative(value)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ControlledPaths.resolve("/allowed", "a.bin")).isEqualTo("/allowed/a.bin");
        assertThat(ControlledPaths.within("/allowed", "/allowed-other/a")).isFalse();
    }
    @Test void localDirectoryLinksAreRejected() throws Exception {
        Path target = Files.createDirectory(directory.resolve("target"));
        Path link = directory.resolve("link");
        if (System.getProperty("os.name").startsWith("Windows")) {
            Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", link.toString(), target.toString())
                    .redirectErrorStream(true).start();
            assertThat(process.waitFor()).isZero();
        } else Files.createSymbolicLink(link, target);
        try { assertThatThrownBy(() -> ControlledPaths.localDirectory(link.toString())).isInstanceOf(IllegalArgumentException.class); }
        finally { Files.delete(link); }
    }
    @Test void historicalPrivateKeyConnectionsRequireAPassword() {
        var cipher = com.siwei.TestCredentialKeys.cipher();
        EndpointRevision r = new EndpointRevision(); r.auth = EndpointRevision.Auth.KEY;
        var clients = new com.siwei.protocol.RemoteFileClientFactory(cipher);
        try {
            assertThatThrownBy(() -> clients.connect(r))
                    .isInstanceOf(java.io.IOException.class).hasMessage("PASSWORD_REENTRY_REQUIRED");
        } finally { clients.close(); }
    }
}
