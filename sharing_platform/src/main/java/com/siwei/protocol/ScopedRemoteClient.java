package com.siwei.protocol;

import java.io.IOException;
import com.siwei.endpoint.EndpointRevision;

abstract class ScopedRemoteClient implements RemoteFileClient {
    protected final EndpointRevision config;
    ScopedRemoteClient(EndpointRevision config) { this.config = config; }

    protected void authorize(String path, boolean write, boolean existing) throws IOException {
        String normalized = ControlledPaths.remoteRoot(path);
        if (normalized == null || !normalized.equals(path)
                || !(write ? ControlledPaths.within(config.writeRoot, path)
                : ControlledPaths.within(config.readRoot, path) || ControlledPaths.within(config.writeRoot, path))) {
            throw new IOException("PATH_OUTSIDE_ROOT");
        }
        String checked = existing ? path : path.substring(0, Math.max(1, path.lastIndexOf('/')));
        checkAncestors(checked);
    }

    protected abstract void checkAncestors(String path) throws IOException;

    protected void temporary(String path) throws IOException {
        String base = config.pushProbeRoot();
        String probePrefix = base == null || base.equals("/") ? base : base + "/";
        String suffix = probePrefix != null && path.startsWith(probePrefix) ? path.substring(probePrefix.length()) : "";
        if (!suffix.matches("\\.sharing-probe-[a-f0-9]{32}(/(payload|renamed))?")
                && !(path.matches(".*/([a-f0-9-]{36})/\\.sharing-(file-[a-f0-9]{64}|(?:manifest|ready)-\\1)")
                    && path.startsWith(config.writeRoot.equals("/") ? "/" : config.writeRoot + "/")))
            throw new IOException("NOT_PLATFORM_TEMPORARY");
    }
}
