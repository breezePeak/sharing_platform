package com.siwei.endpoint;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import com.siwei.ProtocolServers;
import com.siwei.protocol.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.*;

class ProtocolTest {
    @TempDir Path root;

    private EndpointRevision revision(ProtocolServers server, EndpointRevision.Protocol protocol, CredentialCipher cipher) {
        EndpointRevision r = new EndpointRevision();
        r.id = UUID.randomUUID().toString(); r.protocol = protocol; r.host = "127.0.0.1"; r.port = server.port;
        r.username = "tester"; r.auth = EndpointRevision.Auth.PASSWORD;
        r.secret = cipher.encrypt(ProtocolServers.PASSWORD, r.id); r.fingerprint = server.fingerprint;
        r.readRoot = "/"; r.writeRoot = "/"; r.probeDirectory = "probe";
        r.timeoutSeconds = 2; r.passive = true; r.isolatedFtpRoot = true; return r;
    }
    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void realProtocolsTransferBinaryRenameAndCleanWithoutDeletingBusinessData(EndpointRevision.Protocol protocol) throws Exception {
        CredentialCipher cipher = com.siwei.TestCredentialKeys.cipher();
        try (ProtocolServers server = new ProtocolServers(root, protocol, ProtocolServers.Mode.NORMAL)) {
            EndpointRevision r = revision(server, protocol, cipher);
            byte[] bytes = new byte[65537]; new Random(42).nextBytes(bytes);
            String directory = "/probe/.sharing-probe-" + UUID.randomUUID().toString().replace("-", "");
            try (RemoteFileClient client = new RemoteFileClientFactory(cipher).connect(r)) {
                assertThat(client.list("/")).anyMatch(e -> e.name.equals("sample.bin"));
                client.mkdir(directory); client.write(directory + "/payload", new ByteArrayInputStream(bytes));
                assertThat(client.lstat(directory + "/payload").size).isEqualTo(bytes.length);
                ByteArrayOutputStream readback = new ByteArrayOutputStream(); client.read(directory + "/payload", readback);
                assertThat(readback.toByteArray()).isEqualTo(bytes);
                client.rename(directory + "/payload", directory + "/renamed");
                client.deleteTemporary(directory + "/renamed", false); client.deleteTemporary(directory, true);
                assertThatThrownBy(() -> client.deleteTemporary("/sample.bin", false)).isInstanceOf(IOException.class);
                assertThatThrownBy(() -> client.read("/../outside", new ByteArrayOutputStream())).isInstanceOf(IllegalArgumentException.class);
            }
            try (var files = Files.list(root.resolve("probe"))) { assertThat(files.count()).isZero(); }
            assertThat(Files.readString(root.resolve("sample.bin"))).contains("non-empty");
        }
    }
    @Test void sftpRejectsUnknownOrWrongHostKeyAndWrongCredentials() throws Exception {
        CredentialCipher cipher = com.siwei.TestCredentialKeys.cipher();
        try (ProtocolServers server = new ProtocolServers(root, EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.NORMAL)) {
            EndpointRevision r = revision(server, EndpointRevision.Protocol.SFTP, cipher);
            RemoteFileClientFactory factory = new RemoteFileClientFactory(cipher);
            assertThat(RemoteFileClientFactory.readSftpHostFingerprint(r.host, r.port)).isEqualTo(server.fingerprint);
            r.fingerprint = null;
            assertThatThrownBy(() -> factory.connect(r)).isInstanceOf(IOException.class).hasMessageContaining("HOST_KEY_REJECTED");
            r.fingerprint = "SHA256:" + "A".repeat(43);
            assertThatThrownBy(() -> factory.connect(r)).isInstanceOf(IOException.class).hasMessageContaining("HOST_KEY_REJECTED");
            r.fingerprint = server.fingerprint; r.secret = cipher.encrypt("wrong", r.id);
            assertThatThrownBy(() -> factory.connect(r)).isInstanceOf(IOException.class).hasMessageContaining("AUTHENTICATION");
        }
    }
    @Test void explicitFtpsRejectsMissingOrWrongCertificatePin() throws Exception {
        CredentialCipher cipher = com.siwei.TestCredentialKeys.cipher();
        try (ProtocolServers server = new ProtocolServers(root, EndpointRevision.Protocol.FTPS, ProtocolServers.Mode.NORMAL)) {
            EndpointRevision revision = revision(server, EndpointRevision.Protocol.FTPS, cipher);
            RemoteFileClientFactory factory = new RemoteFileClientFactory(cipher);
            revision.passive = false;
            try (RemoteFileClient client = factory.connect(revision)) {
                assertThat(client.list("/")).anyMatch(entry -> entry.name.equals("sample.bin"));
            }
            revision.fingerprint = null;
            assertThatThrownBy(() -> factory.connect(revision)).isInstanceOf(IOException.class).hasMessage("FTPS_CERTIFICATE_PIN_REQUIRED");
            revision.fingerprint = "SHA256:" + "A".repeat(43);
            assertThatThrownBy(() -> factory.connect(revision)).isInstanceOf(javax.net.ssl.SSLHandshakeException.class)
                    .hasMessageContaining("FTPS_CERTIFICATE_PIN_MISMATCH");
        }
    }
    @Test void fileZillaPublicationListingIncludesHiddenEntriesWithoutListOptions() throws Exception {
        CredentialCipher cipher = com.siwei.TestCredentialKeys.cipher();
        var protocol = EndpointRevision.Protocol.FTPS;
        var factory = new RemoteFileClientFactory(cipher);
        try (var server = new ProtocolServers(root, protocol, ProtocolServers.Mode.FILEZILLA_LIST);
             var client = factory.connect(revision(server, protocol, cipher))) {
            Files.createDirectory(root.resolve(".hidden"));
            assertThat(client.listForPublication("/")).extracting(entry -> entry.name)
                    .contains(".hidden", "sample.bin");
        } finally { factory.close(); }
    }
    @Test void explicitFtpsTimeoutReportsWhetherAuthTlsWasAccepted() throws Exception {
        CredentialCipher cipher = com.siwei.TestCredentialKeys.cipher();
        try (var listener = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            var fixture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(4000);
                    var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII));
                    var output = new PrintWriter(socket.getOutputStream(), true);
                    output.print("220 Test fixture\r\n"); output.flush();
                    String command = input.readLine();
                    output.print("234 Test fixture accepts AUTH TLS\r\n"); output.flush();
                    try { socket.getInputStream().transferTo(OutputStream.nullOutputStream()); }
                    catch (java.net.SocketException closedByClient) { /* The client closes the stalled handshake. */ }
                    return command;
                } catch (IOException error) { throw new UncheckedIOException(error); }
            });
            var revision = new EndpointRevision();
            revision.id = UUID.randomUUID().toString();
            revision.protocol = EndpointRevision.Protocol.FTPS;
            revision.host = listener.getInetAddress().getHostAddress();
            revision.port = listener.getLocalPort();
            revision.username = "tester"; revision.auth = EndpointRevision.Auth.PASSWORD;
            revision.secret = cipher.encrypt("test-only", revision.id); revision.timeoutSeconds = 1;
            revision.fingerprint = "SHA256:" + "A".repeat(43);
            revision.isolatedFtpRoot = true;
            var factory = new RemoteFileClientFactory(cipher);
            try {
                assertThatThrownBy(() -> factory.connect(revision, created -> {}))
                        .isInstanceOf(java.net.SocketTimeoutException.class).hasMessage("FTPS_TLS_HANDSHAKE_TIMEOUT");
                assertThat(fixture.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("AUTH TLS");
            } finally { factory.close(); }
        }
    }
    @ParameterizedTest @EnumSource(EndpointRevision.Protocol.class)
    void readOnlyConnectionsCanActuallyReadAndBrokenDataDoesNotPass(EndpointRevision.Protocol protocol) throws Exception {
        CredentialCipher cipher = com.siwei.TestCredentialKeys.cipher();
        try (ProtocolServers server = new ProtocolServers(root, protocol, ProtocolServers.Mode.READ_ONLY)) {
            try (RemoteFileClient client = new RemoteFileClientFactory(cipher).connect(revision(server, protocol, cipher))) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream(); client.read("/sample.bin", bytes);
                assertThat(bytes.size()).isGreaterThan(0);
                assertThatThrownBy(() -> client.mkdir("/probe/forbidden")).isInstanceOf(IOException.class);
            }
        }
    }
    @Test void remoteLinkAttributesAreRejectedOverRealSftp() throws Exception {
        CredentialCipher cipher = com.siwei.TestCredentialKeys.cipher();
        try (ProtocolServers server = new ProtocolServers(root, EndpointRevision.Protocol.SFTP, ProtocolServers.Mode.LINK_ATTRIBUTES)) {
            try (RemoteFileClient client = new RemoteFileClientFactory(cipher).connect(revision(server, EndpointRevision.Protocol.SFTP, cipher))) {
                assertThatThrownBy(() -> client.read("/link.bin", new ByteArrayOutputStream())).isInstanceOf(IOException.class).hasMessage("LINK_OR_SPECIAL_FILE");
            }
        }
    }
}
