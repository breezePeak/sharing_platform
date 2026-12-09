package com.siwei.endpoint;

import java.io.IOException;
import java.time.Instant;
import java.util.*;
import javax.validation.Validator;
import com.siwei.protocol.ControlledPaths;
import com.siwei.protocol.RemoteFileClientFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class EndpointService {
    private final EndpointRepository endpoints;
    private final EndpointRevisionRepository revisions;
    private final EndpointOperationRepository operations;
    private final CredentialCipher cipher;
    private final Validator validator;
    private final RemoteFileClientFactory clients;

    public EndpointService(EndpointRepository endpoints, EndpointRevisionRepository revisions,
                           EndpointOperationRepository operations,
                           CredentialCipher cipher, Validator validator, RemoteFileClientFactory clients) {
        this.endpoints = endpoints; this.revisions = revisions; this.operations = operations;
        this.cipher = cipher; this.validator = validator; this.clients = clients;
    }

    @Transactional(readOnly = true)
    public List<Endpoint> list() { return endpoints.findAll(org.springframework.data.domain.Sort.by("id")); }

    @Transactional
    public void rewrapCredentials() {
        for (EndpointRevision revision : revisions.findBySecretIsNotNull()) {
            String replacement = cipher.rewrap(revision);
            if (!revision.secret.equals(replacement) && revisions.replaceSecret(revision.id, revision.secret, replacement) != 1)
                throw new IllegalStateException("连接修订 " + revision.id + " 凭据迁移发生并发修改");
        }
    }

    @Transactional(readOnly = true)
    public EndpointRevision current(String id) {
        Endpoint endpoint = endpoints.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return revisions.findByEndpointIdAndRevision(id, endpoint.revision).orElseThrow();
    }

    public Map<String, Object> routeDirectories(String endpointId, String requestedPath, boolean push) throws IOException {
        Endpoint endpoint = endpoints.findById(endpointId).filter(value -> value.enabled)
                .orElseThrow(IllegalArgumentException::new);
        EndpointRevision revision = revisions.findByEndpointIdAndRevision(endpointId, endpoint.revision).orElseThrow();
        String configuredRoot = push ? revision.writeRoot : revision.readRoot;
        String root = configuredRoot == null ? "/" : configuredRoot;
        String requested = ControlledPaths.remoteRoot(requestedPath);
        String path = requested == null ? root : requested;
        if (!ControlledPaths.within(root, path)) throw new IllegalArgumentException();

        List<String> directories = new ArrayList<>();
        try (var remote = clients.connect(revision.forPullRoute(root))) {
            if (!"/".equals(path) && !remote.lstat(path).directory) throw new IOException("NOT_A_DIRECTORY");
            for (var entry : remote.list(path)) {
                if (!entry.directory || entry.link || entry.name.contains("/")) continue;
                try {
                    String child = ControlledPaths.resolve(path, entry.name);
                    if (child.length() <= 1000) directories.add(entry.name);
                } catch (IllegalArgumentException ignored) {
                    // Some FTP servers return dot entries in directory listings.
                }
            }
        }
        Collections.sort(directories);
        Map<String, Object> listing = new LinkedHashMap<>();
        listing.put("path", path);
        listing.put("parent", path.equals(root) ? null : path.substring(0, Math.max(1, path.lastIndexOf('/'))));
        listing.put("directories", directories);
        return listing;
    }

    @Transactional(readOnly = true)
    public EndpointForm form(String id) {
        EndpointRevision r = current(id);
        EndpointForm f = form(r);
        f.enabled = endpoints.findById(id).orElseThrow().enabled;
        return f;
    }

    @Transactional
    public String save(String id, EndpointForm f) { return save(id, f, false, "SAVE"); }

    @Transactional
    public String saveConnection(String id, EndpointForm f) {
        if (id != null) {
            var current = form(id);
            f.readRoot = current.readRoot; f.readTestFile = current.readTestFile;
            f.writeRoot = current.writeRoot; f.probeDirectory = current.probeDirectory;
        }
        return save(id, f, false, "SAVE_CONNECTION");
    }

    @Transactional
    public void savePullDirectories(String id, long revision, String remoteRoot, String probePath) {
        EndpointForm f = form(id);
        f.revision = revision;
        String remote = ControlledPaths.remoteRoot(remoteRoot);
        String probe = blank(probePath);
        if (remote == null) throw new IllegalArgumentException("请填写远端读取根");
        if (probe != null) ControlledPaths.resolve(remote, probe);
        f.readRoot = remote; f.readTestFile = probe;
        save(id, f, false, "SAVE_PULL_DIRECTORIES");
    }

    @Transactional
    public void toggle(String id, long revision) {
        EndpointForm f = form(id); f.revision = revision; f.enabled = !f.enabled;
        save(id, f, false, f.enabled ? "ENABLE" : "DISABLE");
    }

    @Transactional
    public void clearCredential(String id, long revision) {
        EndpointForm f = form(id); f.revision = revision;
        save(id, f, true, "CLEAR_CREDENTIAL");
    }

    private String save(String id, EndpointForm f, boolean clear, String action) {
        if (!validator.validate(f).isEmpty()) throw new IllegalArgumentException("连接参数无效");
        Endpoint e = id == null ? new Endpoint() : endpoints.lockById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (e.revision != f.revision) throw new ResponseStatusException(HttpStatus.CONFLICT, "配置已更新，请刷新页面");
        EndpointRevision previous = id == null ? null : revisions.findByEndpointIdAndRevision(id, e.revision).orElseThrow();
        boolean savesLogin = action.equals("SAVE") || action.equals("SAVE_CONNECTION");
        if (savesLogin) validateLogin(f);
        if (action.equals("SAVE")) {
            String read = ControlledPaths.remoteRoot(f.readRoot), write = ControlledPaths.remoteRoot(f.writeRoot);
            if (read == null && write == null) throw new IllegalArgumentException("至少配置一个远端读写根目录");
            if (blank(f.readTestFile) != null) ControlledPaths.resolve(read, f.readTestFile);
            if (blank(f.probeDirectory) != null) ControlledPaths.resolve(write, f.probeDirectory);
        }
        if (e.id == null) e.id = UUID.randomUUID().toString();
        e.revision++; e.enabled = f.enabled;
        endpoints.saveAndFlush(e);
        EndpointRevision r = new EndpointRevision();
        r.id = UUID.randomUUID().toString(); r.endpointId = e.id; r.revision = e.revision;
        r.name = f.name; r.protocol = f.protocol; r.host = f.host; r.port = f.port; r.username = f.username;
        r.auth = savesLogin || clear ? EndpointRevision.Auth.PASSWORD : previous.auth;
        r.fingerprint = blank(f.fingerprint);
        r.readRoot = ControlledPaths.remoteRoot(f.readRoot); r.writeRoot = ControlledPaths.remoteRoot(f.writeRoot);
        r.readTestFile = blank(f.readTestFile); r.probeDirectory = blank(f.probeDirectory);
        r.timeoutSeconds = f.timeoutSeconds; r.concurrency = f.concurrency;
        r.passive = f.passive; r.isolatedFtpRoot = f.isolatedFtpRoot; r.createdAt = Instant.now();
        String password = f.password == null ? "" : f.password;
        if (!clear) {
            if (!password.isEmpty()) r.secret = cipher.encrypt(password, r.id);
            else if (previous != null && previous.auth == f.auth && previous.protocol == f.protocol && previous.hasSecret()) {
                r.secret = cipher.encrypt(cipher.decrypt(previous), r.id);
            }
            if (savesLogin && !r.hasSecret()
                    && (previous == null || previous.hasSecret() || previous.needsPasswordReentry())) {
                throw new IllegalArgumentException("请填写连接登录密码");
            }
        }
        revisions.saveAndFlush(r);
        operations.save(new EndpointOperation(e, action));
        return e.id;
    }

    private void validateLogin(EndpointForm f) {
        if (f.auth != EndpointRevision.Auth.PASSWORD) throw new IllegalArgumentException("连接只支持账号密码登录");
        if (f.protocol != EndpointRevision.Protocol.SFTP) {
            if (f.password != null && f.password.codePoints().anyMatch(c -> c < 32 || c == 127))
                throw new IllegalArgumentException("FTP 密码不能含控制字符");
            if (f.protocol == EndpointRevision.Protocol.FTP && blank(f.fingerprint) != null)
                throw new IllegalArgumentException("普通 FTP 不能填写指纹");
            if (!f.isolatedFtpRoot) throw new IllegalArgumentException("FTP 需管理员确认账号根目录隔离，路径链接验证能力有限");
            if (f.protocol == EndpointRevision.Protocol.FTPS && !validFingerprint(f.fingerprint))
                throw new IllegalArgumentException("显式 FTPS 必须预配可信 SHA256 证书指纹");
        } else {
            if (!validFingerprint(f.fingerprint))
                throw new IllegalArgumentException("SFTP 必须预配可信 SHA256 主机指纹");
        }
    }

    private static boolean validFingerprint(String value) {
        return value != null && value.matches("SHA256:[A-Za-z0-9+/]{43}");
    }

    private static String blank(String value) { return value == null || value.isBlank() ? null : value; }

    private static EndpointForm form(EndpointRevision r) {
        EndpointForm f = new EndpointForm();
        f.revision = r.revision; f.name = r.name; f.protocol = r.protocol; f.host = r.host;
        f.port = r.port; f.username = r.username;
        f.fingerprint = r.fingerprint; f.readRoot = r.readRoot; f.writeRoot = r.writeRoot;
        f.readTestFile = r.readTestFile; f.probeDirectory = r.probeDirectory;
        f.timeoutSeconds = r.timeoutSeconds; f.concurrency = r.concurrency;
        f.passive = r.passive; f.isolatedFtpRoot = r.isolatedFtpRoot;
        return f;
    }
}
