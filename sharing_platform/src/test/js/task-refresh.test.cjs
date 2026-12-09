const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { runInNewContext } = require("node:vm");

const source = readFileSync(require("node:path").join(__dirname, "../../main/resources/static/js/task-refresh.js"), "utf8");
const events = {};
const queue = new Map();
const warning = { hidden: true };
const panel = {
    dataset: { statusUrl: "/tasks/example/status", refreshMs: "2000" },
    summary: "9007199254740993",
    querySelector(selector) {
        if (selector === "[data-refresh-warning]") return warning;
        if (selector === "[data-probe-running]") return this.running;
        return {
            isEqualNode: value => this.summary === value.text,
            contains: value => value === link,
            querySelectorAll: () => this.table ? [this.table] : [],
            replaceWith: value => { this.summary = value.text; this.running = value.running; this.table = value.table; }
        };
    }
};
let focusedHref;
const link = {
    getAttribute: () => "/tasks/example",
    focus: () => { focusedHref = "/tasks/example"; }
};
let nextTimer = 0;
let pending;
const document = {
    hidden: false,
    querySelectorAll: () => [panel],
    addEventListener: (name, callback) => { events[name] = callback; },
    importNode: value => value
};
const browser = {
    document, AbortController,
    window: { addEventListener: (name, callback) => { events[name] = callback; } },
    DOMParser: class {
        parseFromString(text) {
            const table = { scrollLeft: 0, dataset: { refreshScroll: "tasks" } };
            return { querySelector: () => ({ text, table, running: text === "running",
                matches() { return this.running; }, querySelectorAll: selector => selector === "a[href]" ? [link] : [table] }) };
        }
    },
    setTimeout: (callback, delay) => { queue.set(++nextTimer, { callback, delay }); return nextTimer; },
    clearTimeout: id => queue.delete(id),
    fetch: (url, { signal }) => {
        assert.equal(url, panel.dataset.statusUrl);
        return new Promise((resolve, reject) => {
            pending = { resolve, reject, signal };
            signal.addEventListener("abort", () => reject(new Error("Aborted")));
        });
    }
};
runInNewContext(source, browser);

function tick() {
    const [id, entry] = [...queue].find(([, timer]) => timer.delay === 2000);
    queue.delete(id);
    return entry.callback();
}

(async () => {
    let refresh = tick();
    pending.reject(new Error("Offline"));
    await refresh;
    assert.equal(warning.hidden, false);
    assert.equal(panel.summary, "9007199254740993");
    refresh = tick();
    pending.resolve({ ok: true, text: async () => "9007199254740994" });
    await refresh;
    assert.equal(panel.summary, "9007199254740994");
    assert.equal(warning.hidden, true);
    refresh = tick();
    document.hidden = true;
    events.visibilitychange();
    await refresh;
    assert.equal(pending.signal.aborted, true);
    assert.equal(queue.size, 0);
    document.hidden = false;
    events.visibilitychange();
    assert.equal(pending.signal.aborted, false);
    events.pagehide();
    await new Promise(setImmediate);
    assert.equal(pending.signal.aborted, true);
    assert.equal(queue.size, 0);

    panel.dataset = { statusUrl: "/config/endpoints/example/probe-status", refreshMs: "2000",
        statusSelector: "[data-probe-result]", refreshWhile: "[data-probe-running]" };
    panel.summary = "waiting";
    panel.running = true;
    runInNewContext(source, browser);
    refresh = tick();
    pending.resolve({ ok: true, text: async () => "running" });
    await refresh;
    assert.equal(panel.summary, "waiting");
    refresh = tick();
    pending.resolve({ ok: true, text: async () => "completed" });
    await refresh;
    assert.equal(panel.summary, "completed");
    assert.equal(queue.size, 0);
    events.visibilitychange();
    assert.equal(queue.size, 0);

    panel.dataset = { statusUrl: "/services/activity?taskPage=1&discoveryPage=0", refreshMs: "2000", statusSelector: "[data-live-activity]" };
    panel.summary = "queued";
    panel.table = { scrollLeft: 120, dataset: { refreshScroll: "tasks" } };
    document.activeElement = link;
    runInNewContext(source, browser);
    refresh = tick();
    pending.resolve({ ok: true, text: async () => "transferring" });
    await refresh;
    assert.equal(panel.summary, "transferring");
    assert.equal(panel.table.scrollLeft, 120);
    assert.equal(focusedHref, "/tasks/example");
    process.stdout.write("Offline, recovery, exact bytes, visibility, probe completion and activity focus passed.\n");
})().catch(error => { console.error(error); process.exitCode = 1; });
