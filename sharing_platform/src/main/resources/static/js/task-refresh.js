"use strict";

for (const panel of document.querySelectorAll("[data-status-url]")) {
    const delay = Number(panel.dataset.refreshMs);
    const selector = panel.dataset.statusSelector || "[data-task-summary]";
    const refreshWhile = panel.dataset.refreshWhile;
    const warning = panel.querySelector("[data-refresh-warning]");
    let timer;
    let request;

    function stop() {
        clearTimeout(timer);
        request?.abort();
        request = undefined;
    }

    function shouldRefresh() {
        return !document.hidden && (!refreshWhile || panel.querySelector(refreshWhile));
    }

    async function update() {
        if (!shouldRefresh()) return;
        const operation = new AbortController();
        request = operation;
        const deadline = setTimeout(() => operation.abort(), 10000);
        try {
            const response = await fetch(panel.dataset.statusUrl, { cache: "no-store", signal: operation.signal });
            if (!response.ok) throw new Error("Status unavailable");
            const html = new DOMParser().parseFromString(await response.text(), "text/html");
            const summary = html.querySelector(selector);
            if (!summary) throw new Error("Status missing");
            if (request !== operation) return;
            warning.hidden = true;
            if (refreshWhile && summary.matches(refreshWhile)) return;
            panel.querySelector(selector).replaceWith(document.importNode(summary, true));
        } catch {
            if (request === operation) warning.hidden = false;
        } finally {
            clearTimeout(deadline);
            if (request === operation) {
                request = undefined;
                if (shouldRefresh()) timer = setTimeout(update, delay);
            }
        }
    }

    document.addEventListener("visibilitychange", () => {
        stop();
        if (!document.hidden) update();
    });
    window.addEventListener("pagehide", stop);
    window.addEventListener("pageshow", event => {
        if (event.persisted && !document.hidden) update();
    });
    if (shouldRefresh()) timer = setTimeout(update, delay);
}
