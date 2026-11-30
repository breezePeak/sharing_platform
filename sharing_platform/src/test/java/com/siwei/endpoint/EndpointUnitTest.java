package com.siwei.endpoint;

import java.nio.file.*;
import com.siwei.config.DatabaseProperties;
import com.siwei.protocol.ControlledPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class EndpointUnitTest {
    @TempDir Path directory;
    @Test void encryptionIsRandomizedBoundToRevisionAndFailsClosed() {
        CredentialCipher cipher = new CredentialCipher(new DatabaseProperties(null, null, "database-password"));
        EndpointRevision r = new EndpointRevision(); r.id = "version-one"; r.secret = cipher.encrypt("canary", r.id);
        assertThat(r.secret).doesNotContain("canary").isNotEqualTo(cipher.encrypt("canary", r.id));
        assertThat(cipher.decrypt(r)).isEqualTo("canary");
        r.id = "version-two";
        assertThatThrownBy(() -> cipher.decrypt(r)).isInstanceOf(IllegalStateException.class);
        r.id = "version-one";
        assertThatThrownBy(() -> new CredentialCipher(new DatabaseProperties(null, null, "wrong-password")).decrypt(r))
                .isInstanceOf(IllegalStateException.class);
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
        var cipher = new CredentialCipher(new DatabaseProperties(null, null, "database-password"));
        EndpointRevision r = new EndpointRevision(); r.auth = EndpointRevision.Auth.KEY;
        var clients = new com.siwei.protocol.RemoteFileClientFactory(cipher);
        try {
            assertThatThrownBy(() -> clients.connect(r))
                    .isInstanceOf(java.io.IOException.class).hasMessage("PASSWORD_REENTRY_REQUIRED");
        } finally { clients.close(); }
    }
}
