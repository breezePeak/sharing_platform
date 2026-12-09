"use strict";

(function () {
    const panel = document.querySelector("[data-task-statistics]");
    if (!panel) return;
    const rows = Array.from(panel.querySelectorAll("[data-trend-row]"), row => row.dataset);
    if (!rows.some(row => Number(row.total) > 0)) return;
    const names = { total: "任务总量", succeeded: "成功数量", failed: "失败数量", bytes: "同步数据量" };
    const units = ["B", "KB", "MB", "GB", "TB", "PB", "EB"];
    const format = new Intl.NumberFormat("zh-CN", { maximumFractionDigits: 1, notation: "compact" });
    const svgNode = (tag, attrs, text) => {
        const node = document.createElementNS("http://www.w3.org/2000/svg", tag);
        for (const [key, value] of Object.entries(attrs)) node.setAttribute(key, value);
        if (text !== undefined) node.textContent = text;
        return node;
    };

    for (const container of panel.querySelectorAll("[data-stat-chart]")) {
        const bytes = container.dataset.statChart === "bytes";
        const metrics = bytes ? ["bytes"] : ["total", "succeeded", "failed"];
        const maximum = Math.max(...rows.map(row => Math.max(...metrics.map(metric => Number(row[metric])))));
        let unit = 0;
        while (bytes && maximum / (1024 ** unit) >= 1024 && unit < units.length - 1) unit++;
        const scale = bytes ? 1024 ** unit : 1;
        const ceiling = bytes ? Math.max(1, maximum / scale * 1.1) : Math.max(4, Math.ceil(maximum / 4) * 4);
        const tooltip = document.createElement("p");
        tooltip.className = "statistics-tooltip";
        tooltip.setAttribute("aria-live", "polite");
        const hint = "悬停或聚焦数据点查看精确数值。";
        tooltip.textContent = hint;
        const svg = svgNode("svg", { role: "group", "aria-label": bytes ? "同步数据量趋势（北京时间）" : "任务数量趋势（北京时间）" });
        container.hidden = false;
        container.append(svg, tooltip);
        let lastWidth;
        function draw() {
            const width = Math.max(280, container.clientWidth || 600);
            if (width === lastWidth) return;
            lastWidth = width;
            svg.replaceChildren();
            svg.setAttribute("viewBox", `0 0 ${width} 260`);
            const left = 58, right = width - 18, top = 26, bottom = 224;
            const x = index => rows.length === 1 ? (left + right) / 2 : left + index * (right - left) / (rows.length - 1);
            const y = value => bottom - Number(value) / scale / ceiling * (bottom - top);
            svg.append(svgNode("text", { x: left, y: 15, class: "statistics-axis" }, bytes ? units[unit] : "任务数（个）"));
            for (let i = 0; i <= 4; i++) {
                const position = bottom - i * (bottom - top) / 4;
                svg.append(svgNode("line", { x1: left, y1: position, x2: right, y2: position, class: "statistics-gridline" }));
                svg.append(svgNode("text", { x: left - 8, y: position + 4, "text-anchor": "end", class: "statistics-axis" }, format.format(ceiling * i / 4)));
            }
            const labelCount = Math.min(rows.length, width < 450 ? 3 : 5);
            for (let i = 0; i < labelCount; i++) {
                const index = labelCount === 1 ? 0 : Math.round(i * (rows.length - 1) / (labelCount - 1));
                svg.append(svgNode("text", {
                    x: x(index), y: 247, class: "statistics-axis",
                    "text-anchor": labelCount === 1 ? "middle" : i === 0 ? "start" : i === labelCount - 1 ? "end" : "middle"
                }, rows[index].bucket));
            }
            for (const metric of metrics) {
                svg.append(svgNode("polyline", {
                    points: rows.map((row, index) => `${x(index)},${y(row[metric])}`).join(" "),
                    class: `statistics-line series-${metric}`
                }));
            }
            rows.forEach((row, index) => {
                const description = row.bucket + "（北京时间周期起始日）：" + metrics.map(metric =>
                    `${names[metric]} ${row[metric]}${metric === "bytes" ? " B" : " 个"}`).join("，");
                const point = svgNode("g", { tabindex: "0", role: "img", "aria-label": description, class: "statistics-point" });
                point.append(svgNode("title", {}, description));
                point.append(svgNode("rect", { x: x(index) - 5, y: top, width: 10, height: bottom - top, fill: "transparent" }));
                for (const metric of metrics) point.append(svgNode("circle", {
                    cx: x(index), cy: y(row[metric]), r: 3, class: `series-${metric}`
                }));
                const show = () => { tooltip.textContent = description; };
                const hide = () => { tooltip.textContent = hint; };
                point.addEventListener("mouseenter", show);
                point.addEventListener("focus", show);
                point.addEventListener("click", show);
                point.addEventListener("mouseleave", hide);
                point.addEventListener("blur", hide);
                svg.append(point);
            });
        }
        draw();
        if (typeof ResizeObserver !== "undefined") new ResizeObserver(draw).observe(container);
    }
})();
