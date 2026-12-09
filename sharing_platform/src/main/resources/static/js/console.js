"use strict";

(function () {
    const pullValidation = document.querySelector("[data-pull-validation]");
    if (pullValidation) {
        const form = pullValidation.closest("form");
        const hashFields = form.querySelectorAll("[data-pull-hash]");
        const basicFields = form.querySelectorAll("[data-pull-basic]");
        const syncPullValidation = () => {
            const hash = pullValidation.value === "HASH";
            for (const field of hashFields) field.hidden = !hash;
            for (const field of basicFields) {
                field.hidden = hash;
                for (const input of field.querySelectorAll("input, select")) input.disabled = hash;
            }
        };
        pullValidation.addEventListener("change", syncPullValidation);
        syncPullValidation();
    }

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
        const fingerprintTools = endpointForm.querySelector("[data-sftp-fingerprint-tools]");
        const fetchFingerprint = endpointForm.querySelector("[data-fetch-fingerprint]");
        const fingerprintStatus = endpointForm.querySelector("[data-fingerprint-status]");
        const hostInput = endpointForm.querySelector("[name='host']");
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
            if (fingerprintTools) fingerprintTools.hidden = !isSftp;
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

        const fingerprintDialog = document.getElementById("sftp-fingerprint-dialog");
        if (fetchFingerprint && fingerprintDialog) {
            const dialogServer = fingerprintDialog.querySelector("[data-fingerprint-server]");
            const dialogValue = fingerprintDialog.querySelector("[data-fingerprint-value]");
            let fetchedValue = "";
            let pendingFingerprint = null;
            const clearFetchedValue = () => {
                if (fetchedValue && fingerprintInput.value === fetchedValue) fingerprintInput.value = "";
                fetchedValue = "";
                fingerprintStatus.textContent = "";
            };
            hostInput.addEventListener("input", clearFetchedValue);
            portInput.addEventListener("input", clearFetchedValue);
            protocolSelect.addEventListener("change", clearFetchedValue);
            fingerprintDialog.addEventListener("close", () => {
                const pending = pendingFingerprint;
                pendingFingerprint = null;
                if (!pending || !pending.isCurrentTarget()) return;
                if (fingerprintDialog.returnValue === "apply") {
                    fingerprintInput.value = fetchedValue = pending.fingerprint;
                    fingerprintStatus.textContent = "指纹已填入，保存连接即可。";
                } else {
                    fingerprintStatus.textContent = "等待确认主机指纹。";
                }
                fetchFingerprint.focus();
            });
            fetchFingerprint.addEventListener("click", async () => {
                if (!hostInput.reportValidity() || !portInput.reportValidity()) return;
                const host = hostInput.value;
                const port = portInput.value;
                const isCurrentTarget = () => protocolSelect.value === "SFTP"
                        && hostInput.value === host && portInput.value === port;
                const csrf = endpointForm.querySelector("[name='_csrf']").value;
                fetchFingerprint.disabled = true;
                fingerprintStatus.textContent = "正在获取主机指纹…";
                try {
                    const response = await fetch(fetchFingerprint.dataset.url, {
                        method: "POST",
                        body: new URLSearchParams({ host, port, _csrf: csrf })
                    });
                    if (!response.ok) throw new Error("SFTP host fingerprint request failed");
                    const { fingerprint } = await response.json();
                    if (!isCurrentTarget()) return;
                    pendingFingerprint = { fingerprint, isCurrentTarget };
                    dialogServer.textContent = `${host}（端口 ${port}）`;
                    dialogValue.textContent = fingerprint;
                    fingerprintStatus.textContent = "";
                    fingerprintDialog.returnValue = "";
                    fingerprintDialog.showModal();
                } catch {
                    if (isCurrentTarget()) fingerprintStatus.textContent = "获取失败，请检查主机地址、端口和网络。";
                } finally {
                    fetchFingerprint.disabled = false;
                }
            });
        }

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
        const scanTasks = alerts.querySelector("[data-scan-tasks]");
        const storageKey = "dismissed-scan-runs:" + alerts.dataset.scanUrl;
        let dismissed = [];
        let target;
        let lastScan;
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

        function renderScan() {
            const current = JSON.stringify(target);
            if (current === lastScan) return;
            lastScan = current;

            const tasks = target?.tasks || [];
            const total = target?.discovered_file_count || 0;
            const unlinked = total - tasks.reduce((count, task) => count + task.file_count, 0);
            const href = task => alerts.dataset.taskUrl.replace("/SCAN_TASK_ID", "/" + encodeURIComponent(task.task_id));
            const direct = tasks.length === 1 && unlinked === 0;
            if (direct) scanMessage.href = href(tasks[0]);
            else scanMessage.removeAttribute("href");

            const links = direct ? [] : tasks.map(task => {
                const link = document.createElement("a");
                link.href = href(task);
                link.textContent = `任务 ${task.task_id.slice(0, 8)}（${task.file_count} 个文件）`;
                return link;
            });
            scanTasks.replaceChildren(...links);
            scanTasks.hidden = links.length === 0;
            const status = unlinked > 0 ? `，${unlinked} 个暂无任务链接` : "";
            show(scanAlert, scanMessage, total ? `监听扫描发现 ${total} 个新文件${status}` : "");
        }

        async function refreshScans() {
            try {
                if (document.hidden) return;
                const runs = await load(alerts.dataset.scanUrl);
                dismissed = dismissed.filter(id => runs.some(run => run.id === id));
                target = runs.find(run => !dismissed.includes(run.id));
                renderScan();
            } catch {
                // Keep the last visible notice and retry on the next poll.
            } finally {
                setTimeout(refreshScans, 2000);
            }
        }

        async function checkFtp(start) {
            if (start && document.hidden) {
                setTimeout(() => checkFtp(true), 10000);
                return;
            }
            try {
                const status = await load(alerts.dataset.ftpUrl, start ? {
                    method: "POST", body: new URLSearchParams({ _csrf: alerts.dataset.csrf })
                } : undefined);
                const failures = status.failures;
                if (status.pending) {
                    setTimeout(() => checkFtp(false), 1000);
                    return;
                }
                show(ftpAlert, ftpMessage, failures.length ? `最近一次 FTP/FTPS 登录检查失败：${failures.join("、")}` : "");
                if (failures.length) setTimeout(() => checkFtp(true), 10000);
            } catch {
                show(ftpAlert, ftpMessage, "暂时无法获取 FTP/FTPS 登录检查结果，正在重试。");
                setTimeout(() => checkFtp(true), 10000);
            }
        }

        alerts.querySelector("[data-dismiss-scan]").addEventListener("click", () => {
            if (target) dismissed.push(target.id);
            try { sessionStorage.setItem(storageKey, JSON.stringify(dismissed)); } catch {}
            target = undefined;
            renderScan();
        });
        refreshScans();
        checkFtp(true);
    }

    /* 7. 推送与拉取路由测试（表单页内嵌结果 + 列表弹窗） */
    function renderRouteTestResult(container, data, errorMessage) {
        container.replaceChildren();
        if (errorMessage) {
            const box = document.createElement("div");
            box.className = "alert alert-danger";
            box.style.marginTop = "0";
            box.textContent = errorMessage;
            container.append(box);
            return;
        }
        const summary = document.createElement("div");
        summary.className = "route-test-summary";

        const left = document.createElement("div");
        left.className = "route-test-summary-left";
        const badge = document.createElement("span");
        badge.className = "badge badge-dot " + (data.ok ? "tone-success" : "tone-danger");
        badge.textContent = data.ok ? "测试通过" : "存在异常";
        const text = document.createElement("span");
        text.textContent = data.summary || "";
        left.append(badge, text);
        summary.append(left);

        if (data.capacity && data.capacity !== "未知") {
            const cap = document.createElement("span");
            cap.className = "route-test-capacity mono";
            cap.textContent = "可用容量：" + data.capacity;
            summary.append(cap);
        }
        container.append(summary);

        const checks = Array.isArray(data.checks) ? data.checks : [];
        if (checks.length) {
            const list = document.createElement("ul");
            list.className = "route-test-list";
            for (const item of checks) {
                const li = document.createElement("li");
                li.className = "route-test-item " + (item.passed ? "is-pass" : "is-fail");
                const name = document.createElement("span");
                name.className = "route-test-name";
                name.textContent = item.name || "";
                const detail = document.createElement("span");
                detail.className = "route-test-detail";
                detail.textContent = item.detail || "";
                li.append(name, detail);
                list.append(li);
            }
            container.append(list);
        }
    }

    async function runRouteTestRequest(url, params) {
        const response = await fetch(url, {
            method: "POST",
            cache: "no-store",
            body: new URLSearchParams(params)
        });
        if (!response.ok) throw new Error("测试请求失败（HTTP " + response.status + "），请刷新后重试。");
        return response.json();
    }

    const testDialog = document.getElementById("route-test-dialog");
    if (testDialog) {
        const titleEl = testDialog.querySelector("[data-route-test-title]");
        const bodyEl = testDialog.querySelector("[data-route-test-body]");
        const closeBtn = testDialog.querySelector("[data-route-test-close]");
        if (closeBtn) closeBtn.addEventListener("click", () => { if (testDialog.open) testDialog.close(); });

        document.addEventListener("click", async (e) => {
            const trigger = e.target.closest("[data-row-test]");
            if (!trigger) return;
            const url = trigger.dataset.testUrl;
            const param = trigger.dataset.testParam;
            const value = trigger.dataset.testValue;
            const csrf = testDialog.dataset.csrf || "";
            if (!url || !param || !value) return;

            if (titleEl) titleEl.textContent = trigger.dataset.testTitle || "路由测试结果";
            bodyEl.replaceChildren();
            const loading = document.createElement("div");
            loading.className = "alert alert-info";
            loading.style.marginTop = "0";
            loading.textContent = "正在连接并测试目录读写与权限，请稍候…";
            bodyEl.append(loading);
            if (typeof testDialog.showModal === "function") testDialog.showModal();

            trigger.disabled = true;
            try {
                const data = await runRouteTestRequest(url, { [param]: value, _csrf: csrf });
                renderRouteTestResult(bodyEl, data);
            } catch (err) {
                renderRouteTestResult(bodyEl, null, err.message || "无法完成路由测试，请稍后重试。");
            } finally {
                trigger.disabled = false;
            }
        });
    }

    document.addEventListener("click", async (e) => {
        const btn = e.target.closest("[data-route-test]");
        if (!btn) return;
        const form = btn.closest("form");
        const panel = form && form.querySelector("[data-route-test-panel]");
        if (!form || !panel) return;

        const kind = btn.dataset.routeTest;
        const csrf = form.querySelector("[name='_csrf']")?.value || "";
        const params = { _csrf: csrf };
        if (kind === "push") {
            params.endpointId = form.querySelector("[name='endpointId']")?.value || "";
            params.sourceRoot = form.querySelector("[name='sourceRoot']")?.value || "";
            params.targetRoot = form.querySelector("[name='targetRoot']")?.value || "";
        } else {
            params.endpointId = form.querySelector("[name='endpointId']")?.value || "";
            params.sourcePath = form.querySelector("[name='sourcePath']")?.value || "";
            params.localRoot = form.querySelector("[name='localRoot']")?.value || "";
        }

        panel.hidden = false;
        panel.replaceChildren();
        const loading = document.createElement("div");
        loading.className = "alert alert-info";
        loading.style.marginTop = "0";
        loading.textContent = "正在连接并测试目录读写与权限，请稍候…";
        panel.append(loading);

        const prevText = btn.textContent;
        btn.disabled = true;
        btn.textContent = "测试中…";
        try {
            const data = await runRouteTestRequest(btn.dataset.testUrl, params);
            renderRouteTestResult(panel, data);
        } catch (err) {
            renderRouteTestResult(panel, null, err.message || "无法完成路由测试，请稍后重试。");
        } finally {
            btn.disabled = false;
            btn.textContent = prevText;
        }
    });
})();
