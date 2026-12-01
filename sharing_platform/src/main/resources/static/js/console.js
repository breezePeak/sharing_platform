"use strict";

(function () {
    /* 1. 移动端侧边栏折叠控制 */
    const toggleBtn = document.querySelector("[data-sidebar-toggle]");
    const backdrop = document.querySelector("[data-sidebar-backdrop]");
    if (toggleBtn && backdrop) {
        const close = () => document.body.classList.remove("sidebar-open");
        toggleBtn.addEventListener("click", () => document.body.classList.toggle("sidebar-open"));
        backdrop.addEventListener("click", close);
        document.addEventListener("keydown", (e) => { if (e.key === "Escape") close(); });
    }

    /* 2. 规范停用/危险操作确认弹窗 */
    const modal = document.getElementById("confirm-modal");
    if (modal) {
        const titleEl = modal.querySelector("[data-modal-title]");
        const msgEl = modal.querySelector("[data-modal-message]");
        const confirmBtn = modal.querySelector("[data-modal-confirm]");
        const cancelBtns = modal.querySelectorAll("[data-modal-cancel]");
        let pendingForm = null;

        document.addEventListener("click", (e) => {
            const trigger = e.target.closest("[data-confirm-form]");
            if (!trigger) return;
            e.preventDefault();
            pendingForm = trigger.closest("form");
            if (!pendingForm) return;
            titleEl.textContent = trigger.dataset.confirmTitle || "确认操作";
            msgEl.textContent = trigger.dataset.confirmMessage || "确认继续执行此操作吗？";
            confirmBtn.textContent = trigger.dataset.confirmLabel || "确认";
            if (typeof modal.showModal === "function") {
                modal.showModal();
            } else if (window.confirm(msgEl.textContent)) {
                pendingForm.submit();
            }
        });

        confirmBtn.addEventListener("click", () => {
            const form = pendingForm;
            pendingForm = null;
            if (modal.open) modal.close();
            if (form) form.submit();
        });

        for (const btn of cancelBtns) {
            btn.addEventListener("click", () => {
                pendingForm = null;
                if (modal.open) modal.close();
            });
        }
    }

    /* 3. 连接配置表单：协议端口和服务端指纹 */
    const endpointForm = document.querySelector("[data-endpoint-form]");
    if (endpointForm) {
        const protocolSelect = endpointForm.querySelector("[name='protocol']");
        const portInput = endpointForm.querySelector("[name='port']");
        const fingerprintField = endpointForm.querySelector("[data-field='fingerprint']");
        const fingerprintInput = endpointForm.querySelector("[name='fingerprint']");
        const fingerprintLabel = endpointForm.querySelector("[data-fingerprint-label]");
        const ftpChecks = endpointForm.querySelectorAll("[data-ftp-only]");

        let portTouched = portInput ? portInput.dataset.existing === "true" : true;
        if (portInput) {
            portInput.addEventListener("input", () => { portTouched = true; });
        }

        function syncEndpointForm(isUserChange) {
            const protocol = protocolSelect ? protocolSelect.value : "FTP";
            const isSftp = protocol === "SFTP";
            const isFtps = protocol === "FTPS";

            if (isUserChange && portInput && !portTouched) {
                portInput.value = isSftp ? "22" : "21";
            }

            const needsFingerprint = isSftp || isFtps;
            if (fingerprintField) fingerprintField.hidden = !needsFingerprint;
            if (fingerprintInput) fingerprintInput.required = needsFingerprint;
            if (fingerprintLabel) {
                fingerprintLabel.textContent = isFtps
                        ? "FTPS 服务端证书指纹（SHA256:…）"
                        : "SFTP 主机公钥指纹（SHA256:…）";
            }

            for (const el of ftpChecks) {
                el.hidden = isSftp;
            }
        }

        if (protocolSelect) protocolSelect.addEventListener("change", () => syncEndpointForm(true));

        endpointForm.addEventListener("submit", () => {
            const protocol = protocolSelect ? protocolSelect.value : "FTP";
            if (protocol === "FTP" && fingerprintInput) {
                fingerprintInput.value = "";
            }
        });

        syncEndpointForm(false);
    }

    /* 4. 拉取监听表单：来源规则联动预览 + 范围变更高亮确认 */
    const listenerForm = document.querySelector("[data-listener-form]");
    if (listenerForm) {
        const sourceSelect = listenerForm.querySelector("[name='sourceId']");
        const pathInput = listenerForm.querySelector("[name='sourcePath']");
        const previewBox = listenerForm.querySelector("[data-source-preview]");
        const cards = listenerForm.querySelectorAll("[data-source-card]");
        const inheritBox = listenerForm.querySelector("[data-inherit-box]");
        const origSource = listenerForm.dataset.origSource || "";
        const origPath = listenerForm.dataset.origPath || "";

        function syncListenerForm(fillPathIfEmpty) {
            const selected = sourceSelect ? sourceSelect.value : "";
            let matched = null;
            for (const card of cards) {
                const hit = card.dataset.sourceCard === selected;
                card.hidden = !hit;
                if (hit) matched = card;
            }
            if (previewBox) previewBox.hidden = !matched;
            if (fillPathIfEmpty && matched && pathInput && !pathInput.value.trim() && matched.dataset.defaultPath) {
                pathInput.value = matched.dataset.defaultPath;
            }
            if (inheritBox && origSource) {
                const changed = selected !== origSource || (pathInput && pathInput.value.trim() !== origPath);
                inheritBox.classList.toggle("check-highlight", changed);
            }
        }

        if (sourceSelect) sourceSelect.addEventListener("change", () => syncListenerForm(true));
        if (pathInput) pathInput.addEventListener("input", () => syncListenerForm(false));
        syncListenerForm(false);
    }

    const pullSourceForm = document.querySelector("[data-pull-source-form]");
    if (pullSourceForm) {
        const endpoint = pullSourceForm.querySelector("select[name='endpointId']");
        const callers = pullSourceForm.querySelectorAll("option[data-endpoints]");
        const filterCallers = () => {
            for (const option of callers) {
                const allowed = option.dataset.endpoints.split(", ").includes(endpoint.value);
                option.hidden = option.disabled = !allowed;
                if (!allowed) option.selected = false;
            }
        };
        endpoint.addEventListener("change", filterCallers);
        filterCallers();
    }

    /* 5. 一键复制 ID / SHA-256 */
    document.addEventListener("click", async (e) => {
        const btn = e.target.closest("[data-copy]");
        if (!btn) return;
        const text = btn.dataset.copy;
        if (!text) return;
        try {
            if (navigator.clipboard && navigator.clipboard.writeText) {
                await navigator.clipboard.writeText(text);
            } else {
                const ta = document.createElement("textarea");
                ta.value = text;
                ta.style.position = "fixed";
                ta.style.opacity = "0";
                document.body.appendChild(ta);
                ta.select();
                document.execCommand("copy");
                ta.remove();
            }
            btn.classList.add("is-copied");
            const prevTitle = btn.title;
            btn.title = "已复制";
            setTimeout(() => {
                btn.classList.remove("is-copied");
                btn.title = prevTitle;
            }, 1400);
        } catch {
            /* 忽略无权限剪贴板异常 */
        }
    });

    const alerts = document.querySelector("[data-console-alerts]");
    if (alerts) {
        const ftpAlert = alerts.querySelector("[data-ftp-alert]");
        const ftpMessage = alerts.querySelector("[data-ftp-message]");
        const scanAlert = alerts.querySelector("[data-scan-alert]");
        const scanMessage = alerts.querySelector("[data-scan-message]");
        const storageKey = "dismissed-scan-runs:" + alerts.dataset.scanUrl;
        let dismissed = [];
        let unseen = [];
        try { dismissed = JSON.parse(sessionStorage.getItem(storageKey) || "[]"); } catch {}

        async function load(url, options) {
            const response = await fetch(url, { cache: "no-store", ...options });
            if (!response.ok) throw new Error("Console alert status unavailable");
            return response.json();
        }

        function show(panel, message, value) {
            if (message.textContent !== value) message.textContent = value;
            panel.hidden = !value;
        }

        async function refreshScans() {
            try {
                if (document.hidden) return;
                const runs = await load(alerts.dataset.scanUrl);
                dismissed = dismissed.filter(id => runs.some(run => run.id === id));
                unseen = runs.filter(run => !dismissed.includes(run.id));
                const count = unseen.reduce((total, run) => total + run.discovered_file_count, 0);
                const target = unseen.find(run => run.task_id) || unseen[0];
                if (target) {
                    scanMessage.href = target.task_id
                        ? "/tasks/" + encodeURIComponent(target.task_id)
                        : "/config/listeners/" + encodeURIComponent(target.listener_id)
                            + "/runs/" + encodeURIComponent(target.id) + "/tasks";
                }
                show(scanAlert, scanMessage, count ? `监听扫描发现 ${count} 个新文件` : "");
            } catch {
                // Keep the last visible notice and retry on the next poll.
            } finally {
                setTimeout(refreshScans, 2000);
            }
        }

        async function checkFtp(start) {
            try {
                const status = await load(alerts.dataset.ftpUrl, start ? {
                    method: "POST", body: new URLSearchParams({ _csrf: alerts.dataset.csrf })
                } : undefined);
                const failures = status.failures;
                show(ftpAlert, ftpMessage, failures.length ? `FTP 连接检查失败：${failures.join("、")}` : "");
                if (status.pending) setTimeout(() => checkFtp(false), 1000);
            } catch {
                show(ftpAlert, ftpMessage, "无法获取 FTP 连接检查结果，请稍后刷新页面。");
            }
        }

        alerts.querySelector("[data-dismiss-scan]").addEventListener("click", () => {
            dismissed.push(...unseen.map(run => run.id));
            try { sessionStorage.setItem(storageKey, JSON.stringify(dismissed)); } catch {}
            unseen = [];
            show(scanAlert, scanMessage, "");
        });
        refreshScans();
        checkFtp(true);
    }
})();
