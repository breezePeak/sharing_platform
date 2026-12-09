const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { runInNewContext } = require("node:vm");

const source = readFileSync(require("node:path").join(__dirname, "../../main/resources/static/js/console.js"), "utf8");

function makeField(initial = {}) {
    return {
        value: "",
        hidden: false,
        required: false,
        textContent: "",
        dataset: {},
        listeners: {},
        classList: {
            set: new Set(),
            toggle(name, force) { force ? this.set.add(name) : this.set.delete(name); },
            contains(name) { return this.set.has(name); }
        },
        addEventListener(type, fn) { (this.listeners[type] ??= []).push(fn); },
        emit(type) { return Promise.all((this.listeners[type] || []).map(fn => fn({ preventDefault() {} }))); },
        ...initial
    };
}

const protocolSelect = makeField({ value: "FTP" });
const portInput = makeField({ value: "21", dataset: { existing: "false" }, reportValidity: () => true });
const hostInput = makeField({ value: "sftp.test", reportValidity: () => true });
const csrfInput = makeField({ value: "csrf-token" });
const fingerprintField = makeField();
const fingerprintInput = makeField({ value: "SHA256:stale" });
const fingerprintLabel = makeField();
const fingerprintTools = makeField();
const fingerprintStatus = makeField();
const fetchButton = makeField({ dataset: { url: "/config/endpoints/sftp-host-fingerprint" }, focus() {} });
const dialogServer = makeField();
const dialogValue = makeField();
const fingerprintDialog = makeField({
    open: false,
    showModal() { this.open = true; },
    close() { this.open = false; return this.emit("close"); },
    querySelector(sel) { return sel === "[data-fingerprint-server]" ? dialogServer : dialogValue; }
});
const ftpCheck1 = makeField();
const ftpCheck2 = makeField();

const endpointForm = makeField({
    querySelector(sel) {
        return {
            "[name='protocol']": protocolSelect,
            "[name='port']": portInput,
            "[name='host']": hostInput,
            "[name='_csrf']": csrfInput,
            "[data-field='fingerprint']": fingerprintField,
            "[name='fingerprint']": fingerprintInput,
            "[data-fingerprint-label]": fingerprintLabel,
            "[data-sftp-fingerprint-tools]": fingerprintTools,
            "[data-fetch-fingerprint]": fetchButton,
            "[data-fingerprint-status]": fingerprintStatus
        }[sel] || null;
    },
    querySelectorAll(sel) {
        return sel === "[data-ftp-only]" ? [ftpCheck1, ftpCheck2] : [];
    }
});

const sourceSelect = makeField({ value: "" });
const pathInput = makeField({ value: "" });
const previewBox = makeField({ hidden: true });
const cardA = makeField({ hidden: true, dataset: { sourceCard: "src-a", defaultPath: "incoming/a" } });
const cardB = makeField({ hidden: true, dataset: { sourceCard: "src-b", defaultPath: "incoming/b" } });
const inheritBox = makeField();

const listenerForm = makeField({
    dataset: { origSource: "src-a", origPath: "incoming/a" },
    querySelector(sel) {
        return {
            "[name='sourceId']": sourceSelect,
            "[name='sourcePath']": pathInput,
            "[data-source-preview]": previewBox,
            "[data-inherit-box]": inheritBox
        }[sel] || null;
    },
    querySelectorAll(sel) {
        return sel === "[data-source-card]" ? [cardA, cardB] : [];
    }
});

const sourceEndpoint = makeField({ value: "endpoint-a" });
const callerA = makeField({ selected: true, dataset: { endpoints: "endpoint-a" } });
const callerB = makeField({ dataset: { endpoints: "endpoint-b, endpoint-c" } });
const pullSourceForm = makeField({
    querySelector: () => sourceEndpoint,
    querySelectorAll: () => [callerA, callerB]
});

const basicInput = makeField();
const basicRow = makeField({ querySelectorAll: () => [basicInput] });
const hashRows = [makeField(), makeField()];
const pullValidation = makeField({
    value: "BASIC",
    closest: () => ({ querySelectorAll: sel => sel === "[data-pull-hash]" ? hashRows : [basicRow] })
});

const document = {
    body: { classList: makeField().classList },
    getElementById: id => id === "sftp-fingerprint-dialog" ? fingerprintDialog : null,
    querySelector(sel) {
        if (sel === "[data-endpoint-form]") return endpointForm;
        if (sel === "[data-listener-form]") return listenerForm;
        if (sel === "[data-pull-source-form]") return pullSourceForm;
        if (sel === "[data-pull-validation]") return pullValidation;
        return null;
    },
    addEventListener() {}
};

const returnedFingerprint = "SHA256:" + "A".repeat(43);
let request;
runInNewContext(source, {
    document, navigator: {}, setTimeout, URLSearchParams,
    window: {},
    fetch: async (url, options) => {
        request = { url, method: options.method, data: Object.fromEntries(options.body) };
        return { ok: true, async json() { return { fingerprint: returnedFingerprint }; } };
    }
});

assert.ok(hashRows.every(row => row.hidden));
assert.equal(basicInput.disabled, false);
pullValidation.value = "HASH";
pullValidation.emit("change");
assert.ok(hashRows.every(row => !row.hidden));
assert.equal(basicRow.hidden, true);
assert.equal(basicInput.disabled, true);
pullValidation.value = "BASIC";
pullValidation.emit("change");
assert.ok(hashRows.every(row => row.hidden));
assert.equal(basicRow.hidden, false);

assert.equal(callerA.selected, true);
assert.equal(callerB.disabled, true);
sourceEndpoint.value = "endpoint-c";
sourceEndpoint.emit("change");
assert.equal(callerA.selected, false);
assert.equal(callerA.disabled, true);
assert.equal(callerB.disabled, false);

// 初始 FTP 隐藏指纹，显示 FTP 选项。
assert.equal(fingerprintField.hidden, true);
assert.equal(ftpCheck1.hidden, false);

// SFTP 使用 22 端口并显示主机指纹。
protocolSelect.value = "SFTP";
protocolSelect.emit("change");
assert.equal(portInput.value, "22");
assert.equal(fingerprintField.hidden, false);
assert.equal(fingerprintInput.required, true);
assert.equal(ftpCheck1.hidden, true);
assert.match(fingerprintLabel.textContent, /SFTP/);

// FTPS 使用 21 端口并显示证书指纹。
protocolSelect.value = "FTPS";
protocolSelect.emit("change");
assert.equal(portInput.value, "21");
assert.equal(fingerprintField.hidden, false);
assert.equal(ftpCheck1.hidden, false);
assert.match(fingerprintLabel.textContent, /FTPS/);

// FTP 提交时清理隐藏的指纹。
protocolSelect.value = "FTP";
protocolSelect.emit("change");
endpointForm.emit("submit");
assert.equal(fingerprintInput.value, "");

// 监听表单来源联动与范围变更高亮
sourceSelect.value = "src-a";
sourceSelect.emit("change");
assert.equal(previewBox.hidden, false);
assert.equal(cardA.hidden, false);
assert.equal(cardB.hidden, true);
assert.equal(pathInput.value, "incoming/a");
assert.equal(inheritBox.classList.contains("check-highlight"), false);

pathInput.value = "incoming/a/sub";
pathInput.emit("input");
assert.equal(inheritBox.classList.contains("check-highlight"), true);

async function checkAlerts() {
    const ftp = makeField({ hidden: true });
    const ftpMessage = makeField();
    const scan = makeField({ hidden: true });
    const scanMessage = makeField({ removeAttribute(name) { delete this[name]; } });
    const scanTasks = makeField({ replaceChildren(...children) { this.children = children; } });
    const dismiss = makeField();
    const panel = makeField({
        dataset: { scanUrl: "/scan", taskUrl: "/app/tasks/SCAN_TASK_ID;jsessionid=test", ftpUrl: "/ftp", csrf: "token" },
        querySelector: selector => ({
            "[data-ftp-alert]": ftp, "[data-ftp-message]": ftpMessage,
            "[data-scan-alert]": scan, "[data-scan-message]": scanMessage,
            "[data-scan-tasks]": scanTasks, "[data-dismiss-scan]": dismiss
        })[selector]
    });
    const timers = new Map();
    const storage = new Map();
    const runs = [
        { id: "first", listener_id: "listener-a", discovered_file_count: 2, tasks: [] },
        { id: "second", listener_id: "listener-b", discovered_file_count: 2, tasks: [
            { task_id: "other-a", file_count: 1 }, { task_id: "other-b", file_count: 1 }
        ] }
    ];
    let ftpAttempts = 0;
    const flush = () => new Promise(resolve => setImmediate(resolve));
    const tick = async delay => {
        timers.get(delay)();
        await flush();
    };
    runInNewContext(source, {
        document: { ...document, createElement: () => ({}),
            querySelector: selector => selector === "[data-console-alerts]" ? panel : null },
        window: {}, URLSearchParams,
        sessionStorage: { getItem: key => storage.get(key), setItem: (key, value) => storage.set(key, value) },
        setTimeout: (callback, delay) => timers.set(delay, callback),
        fetch: async (url, options) => {
            if (url === "/scan") return { ok: true, json: async () => runs };
            if (options.method === "POST") {
                assert.equal(options.body.get("_csrf"), "token");
                ftpAttempts++;
                return { ok: true, json: async () => ({ pending: true, failures: [] }) };
            }
            return { ok: true, json: async () => ({ pending: false, failures: ftpAttempts === 1 ? ["仓库 FTPS（连接超时）"] : [] }) };
        }
    });
    await flush();
    assert.equal(scan.hidden, false);
    assert.match(scanMessage.textContent, /2 个新文件/);
    assert.match(scanMessage.textContent, /暂无任务链接/);
    assert.equal(scanMessage.href, undefined);
    runs[0].tasks = [{ task_id: "new-task", file_count: 2 }];
    await tick(2000);
    assert.equal(scanMessage.href, "/app/tasks/new-task;jsessionid=test");
    assert.equal(scanTasks.hidden, true);
    assert.equal(ftp.hidden, true);
    await tick(1000);
    assert.equal(ftp.hidden, false);
    assert.match(ftpMessage.textContent, /仓库 FTPS（连接超时）/);
    await tick(10000);
    await tick(1000);
    assert.equal(ftp.hidden, true);
    dismiss.emit("click");
    await tick(2000);
    assert.equal(scan.hidden, false);
    assert.match(scanMessage.textContent, /2 个新文件/);
    assert.equal(scanMessage.href, undefined);
    assert.equal(scanTasks.hidden, false);
    assert.deepEqual(scanTasks.children.map(link => link.href),
        ["/app/tasks/other-a;jsessionid=test", "/app/tasks/other-b;jsessionid=test"]);
    dismiss.emit("click");
    await tick(2000);
    assert.equal(scan.hidden, true);
}

async function checkFingerprint() {
    protocolSelect.value = "SFTP";
    protocolSelect.emit("change");
    assert.equal(fingerprintTools.hidden, false);
    await fetchButton.emit("click");
    assert.equal(fingerprintDialog.open, true);
    assert.equal(dialogServer.textContent, "sftp.test（端口 22）");
    assert.equal(dialogValue.textContent, returnedFingerprint);
    assert.equal(fingerprintInput.value, "");
    assert.deepEqual(request, {
        url: "/config/endpoints/sftp-host-fingerprint", method: "POST",
        data: { host: "sftp.test", port: "22", _csrf: "csrf-token" }
    });
    fingerprintDialog.returnValue = "cancel";
    await fingerprintDialog.close();
    assert.equal(fingerprintInput.value, "");
    await fetchButton.emit("click");
    fingerprintDialog.returnValue = "apply";
    await fingerprintDialog.close();
    assert.equal(fingerprintInput.value, returnedFingerprint);

    fingerprintInput.value = "";
    await fetchButton.emit("click");
    await fingerprintDialog.close(); // Escape leaves the new dialog's return value empty.
    assert.equal(fingerprintInput.value, "");
    await fetchButton.emit("click");
    fingerprintDialog.returnValue = "apply";
    await fingerprintDialog.close();
    hostInput.value = "other.test";
    hostInput.emit("input");
    assert.equal(fingerprintInput.value, "");
    protocolSelect.value = "FTPS";
    protocolSelect.emit("change");
    assert.equal(fingerprintTools.hidden, true);
}

checkFingerprint().then(checkAlerts).then(() => process.stdout.write("Console forms and alerts passed.\n")).catch(error => {
    process.stderr.write(String(error.stack) + "\n");
    process.exitCode = 1;
});
