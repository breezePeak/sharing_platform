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
    @Test void builtInKeyWorksAcrossProfilesWithoutAKeyFile() {
        var environment = new MockEnvironment().withProperty("user.home", directory.toString())
                .withProperty("spring.datasource.password", "original-test-password");
        var revision = new EndpointRevision();
        revision.id = "local-test";
        revision.secret = new CredentialCipher(environment).encrypt("test-credential", revision.id);
        assertThat(revision.secret).startsWith("v1:local:");

        environment.setActiveProfiles("prod");
        environment.setProperty("spring.datasource.password", "changed-test-password");
        environment.setProperty("ENDPOINT_CREDENTIAL_ACTIVE_KEY", "alternate");
        environment.setProperty("ENDPOINT_CREDENTIAL_KEYS", "local=" + TestCredentialKeys.newKey());
        assertThat(new CredentialCipher(environment).decrypt(revision)).isEqualTo("test-credential");
        assertThat(directory.resolve(".sharing-platform")).doesNotExist();
    }

    @Test void oldCiphertextIsPreservedUntilTheOriginalKeyCanMigrateIt() throws Exception {
        var revision = new EndpointRevision();
        revision.id = "old-revision";
        String oldKey = "older=" + TestCredentialKeys.newKey();
        revision.secret = TestCredentialKeys.previousSecret("test-credential", revision.id, oldKey);

        var environment = new MockEnvironment().withProperty("ENDPOINT_CREDENTIAL_KEYS", "older=" + TestCredentialKeys.newKey());
        var wrongKey = new CredentialCipher(environment);
        assertThatThrownBy(() -> wrongKey.decrypt(revision)).isInstanceOf(IllegalStateException.class).hasMessageContaining("认证失败");
        assertThat(wrongKey.rewrap(revision)).isEqualTo(revision.secret);
        assertThatThrownBy(() -> TestCredentialKeys.cipher().decrypt(revision))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("缺少密钥版本 older");

        environment.setProperty("ENDPOINT_CREDENTIAL_KEYS", oldKey);
        revision.secret = new CredentialCipher(environment).rewrap(revision);
        assertThat(revision.secret).startsWith("v1:local:");
        assertThat(TestCredentialKeys.cipher().decrypt(revision)).isEqualTo("test-credential");
    }

    @Test void encryptionIsRandomizedBoundToRevisionAndFailsClosed() {
        CredentialCipher cipher = com.siwei.TestCredentialKeys.cipher();
        EndpointRevision r = new EndpointRevision(); r.id = "version-one"; r.secret = cipher.encrypt("canary", r.id);
        assertThat(r.secret).doesNotContain("canary").isNotEqualTo(cipher.encrypt("canary", r.id));
        assertThat(cipher.decrypt(r)).isEqualTo("canary");
        r.id = "version-two";
        assertThatThrownBy(() -> cipher.decrypt(r)).isInstanceOf(IllegalStateException.class);
        r.id = "version-one";
        assertThatThrownBy(() -> new CredentialCipher(new MockEnvironment().withProperty("ENDPOINT_CREDENTIAL_KEYS", "older=malformed")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("格式无效");
        r.secret = r.secret.substring(0, r.secret.lastIndexOf(':') + 1) + "invalid!";
        assertThatThrownBy(() -> cipher.rewrap(r)).isInstanceOf(IllegalStateException.class).hasMessageContaining("密文格式损坏");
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
