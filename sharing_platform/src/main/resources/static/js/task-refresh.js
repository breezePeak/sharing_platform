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
            const current = panel.querySelector(selector);
            if (current.isEqualNode(summary)) return;

            const focused = document.activeElement;
            const focusedLink = focused && current.contains(focused) ? focused.getAttribute("href") : null;
            const scrollOffsets = new Map(Array.from(current.querySelectorAll("[data-refresh-scroll]"),
                table => [table.dataset.refreshScroll, table.scrollLeft]));
            const updated = document.importNode(summary, true);
            current.replaceWith(updated);
            updated.querySelectorAll("[data-refresh-scroll]").forEach(table => {
                table.scrollLeft = scrollOffsets.get(table.dataset.refreshScroll) || 0;
            });
            if (focusedLink) {
                const link = Array.from(updated.querySelectorAll("a[href]")).find(item => item.getAttribute("href") === focusedLink);
                if (link || updated.hasAttribute("tabindex")) (link || updated).focus({ preventScroll: true });
            }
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
