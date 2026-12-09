package com.siwei.protocol;

import java.io.IOException;
import java.util.function.Consumer;
import java.util.concurrent.*;
import javax.annotation.PreDestroy;
import com.siwei.endpoint.*;
import org.springframework.stereotype.Component;

@Component
public class RemoteFileClientFactory {
    private final CredentialCipher cipher;
    private final java.util.Set<RemoteFileClient> active = ConcurrentHashMap.newKeySet();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, runnable -> {
        Thread thread = new Thread(runnable, "remote-inactivity"); thread.setDaemon(true); return thread;
    });
    public RemoteFileClientFactory(CredentialCipher cipher) {
        this.cipher = cipher; timer.setRemoveOnCancelPolicy(true);
    }

    public static String readSftpHostFingerprint(String host, int port) throws IOException {
        return SftpRemoteFileClient.readHostFingerprint(host, port);
    }

    public RemoteFileClient connect(EndpointRevision config) throws IOException {
        return connect(config, client -> {}, true);
    }

    public RemoteFileClient connect(EndpointRevision config, Consumer<RemoteFileClient> onCreate) throws IOException {
        return connect(config, onCreate, false); // Probes own their existing total deadline and cancellation callback.
    }

    private RemoteFileClient connect(EndpointRevision config, Consumer<RemoteFileClient> onCreate, boolean timed) throws IOException {
        if (config.needsPasswordReentry()) throw new IOException("PASSWORD_REENTRY_REQUIRED");
        if (!config.hasSecret()) throw new IOException("CREDENTIAL_MISSING");
        String password = cipher.decrypt(config);
        if (config.protocol != EndpointRevision.Protocol.SFTP) {
            FtpRemoteFileClient client = new FtpRemoteFileClient(config);
            return connect(client, config.timeoutSeconds, timed, onCreate, () -> client.connect(config, password));
        }
        SftpRemoteFileClient client = new SftpRemoteFileClient(config);
        return connect(client, config.timeoutSeconds, timed, onCreate, () -> client.connect(config, password));
    }

    private RemoteFileClient connect(RemoteFileClient underlying, int timeout, boolean timed, Consumer<RemoteFileClient> onCreate, Connection start) throws IOException {
        TimedRemoteFileClient deadline = timed ? new TimedRemoteFileClient(underlying, timer, timeout, active::remove) : null;
        RemoteFileClient client = timed ? deadline : underlying;
        if (timed) active.add(client);
        try {
            onCreate.accept(client);
            if (timed) deadline.io(() -> { start.connect(); return null; }); else start.connect();
            return client;
        }
        catch (IOException | RuntimeException e) {
            try { client.close(); } catch (IOException closing) { e.addSuppressed(closing); }
            throw e;
        }
    }
    @FunctionalInterface private interface Connection { void connect() throws IOException; }
    @PreDestroy public void close() {
        for (RemoteFileClient client : active) try { client.close(); } catch (IOException ignored) { }
        timer.shutdownNow();
    }
}
