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
        addEventListener(type, fn) { this.listeners[type] = fn; },
        emit(type) { if (this.listeners[type]) this.listeners[type]({ preventDefault() {} }); },
        ...initial
    };
}

const protocolSelect = makeField({ value: "FTP" });
const portInput = makeField({ value: "21", dataset: { existing: "false" } });
const fingerprintField = makeField();
const fingerprintInput = makeField({ value: "SHA256:stale" });
const fingerprintLabel = makeField();
const ftpCheck1 = makeField();
const ftpCheck2 = makeField();

const endpointForm = makeField({
    querySelector(sel) {
        return {
            "[name='protocol']": protocolSelect,
            "[name='port']": portInput,
            "[data-field='fingerprint']": fingerprintField,
            "[name='fingerprint']": fingerprintInput,
            "[data-fingerprint-label]": fingerprintLabel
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

const document = {
    body: { classList: makeField().classList },
    getElementById: () => null,
    querySelector(sel) {
        if (sel === "[data-endpoint-form]") return endpointForm;
        if (sel === "[data-listener-form]") return listenerForm;
        if (sel === "[data-pull-source-form]") return pullSourceForm;
        return null;
    },
    addEventListener() {}
};

runInNewContext(source, { document, window: {}, navigator: {}, setTimeout });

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

process.stdout.write("Console protocol linkage, submit sanitization and listener preview passed.\n");
