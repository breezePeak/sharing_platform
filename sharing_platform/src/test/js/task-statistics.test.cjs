const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { runInNewContext } = require("node:vm");
const source = readFileSync(require("node:path").join(__dirname, "../../main/resources/static/js/task-statistics.js"), "utf8");

class Element {
    constructor(tag, dataset = {}) {
        this.tag = tag;
        this.dataset = dataset;
        this.attrs = {};
        this.children = [];
        this.listeners = {};
        this.clientWidth = 600;
        this.hidden = true;
    }
    setAttribute(name, value) { this.attrs[name] = String(value); }
    append(...nodes) { this.children.push(...nodes); }
    replaceChildren() { this.children = []; }
    addEventListener(name, callback) { this.listeners[name] = callback; }
}

function render(data) {
    const charts = [new Element("div", { statChart: "counts" }), new Element("div", { statChart: "bytes" })];
    const resizes = [];
    const panel = { querySelectorAll: selector => selector === "[data-trend-row]" ? data.map(dataset => ({ dataset })) : charts };
    runInNewContext(source, {
        document: {
            querySelector: () => panel,
            createElementNS: (_, tag) => new Element(tag),
            createElement: tag => new Element(tag)
        },
        Intl,
        ResizeObserver: class { constructor(callback) { resizes.push(callback); } observe() {} }
    });
    return { charts, resizes };
}

const sample = (bucket, total, succeeded, failed, bytes) => ({
    bucket, total: String(total), succeeded: String(succeeded), failed: String(failed), bytes: String(bytes)
});
const descendants = node => [node, ...node.children.flatMap(descendants)];
const all = charts => charts.flatMap(descendants);

assert.ok(render([sample("2026-12-01", 0, 0, 0, 0)]).charts.every(chart => chart.hidden));

const single = render([sample("2026-12-01", 1, 0, 0, 0)]).charts;
assert.ok(single.every(chart => !chart.hidden));
assert.equal(all(single).filter(node => node.attrs.tabindex === "0").length, 2);
assert.ok(all(single).some(node => node.textContent === "B"));
assert.ok(all(single).filter(node => node.tag === "polyline").every(node => !/NaN|Infinity/.test(node.attrs.points)));

const data = [sample("2026-11-30", 3, 2, 1, "9007199254740993"), sample("2026-12-01", 0, 0, 0, 0), sample("2026-12-02", 1, 1, 0, 1024)];
const { charts, resizes } = render(data);
const points = all(charts).filter(node => node.attrs.tabindex === "0");
assert.equal(points.length, data.length * 2);
data.forEach((row, index) => {
    assert.ok(points[index].attrs["aria-label"].includes(`任务总量 ${row.total} 个`));
    assert.ok(points[index].attrs["aria-label"].includes(`成功数量 ${row.succeeded} 个`));
    assert.ok(points[index].attrs["aria-label"].includes(`失败数量 ${row.failed} 个`));
    assert.ok(points[index + data.length].attrs["aria-label"].includes(`同步数据量 ${row.bytes} B`));
});
points[3].listeners.focus();
assert.ok(charts[1].children[1].textContent.includes("9007199254740993 B"));
points[3].listeners.blur();
assert.ok(charts[1].children[1].textContent.includes("聚焦"));
assert.ok(all(charts).some(node => node.textContent === "PB"));
assert.ok(all(render([sample("2026-12-01", 1, 1, 0, 1024)]).charts).some(node => node.textContent === "KB"));

charts[0].clientWidth = 300;
resizes[0]();
assert.equal(charts[0].children[0].attrs.viewBox, "0 0 300 260");
assert.ok(all(charts).filter(node => node.tag === "polyline").every(node => !/NaN|Infinity/.test(node.attrs.points)));
console.log("Task statistics charts: empty, single point, exact values, units and resize passed");
