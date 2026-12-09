(() => {
    const error = document.getElementById("directory-error");

    function report(message) {
        if (!error) return;
        error.textContent = message;
        error.hidden = !message;
    }

    function normalizeItems(listing) {
        if (Array.isArray(listing.items)) return listing.items;
        const prefix = listing.path.replace(/\/$/, "") + "/";
        return (listing.directories || []).map(name => ({ name, path: prefix + name }));
    }

    function directoryBrowser(dialog, form, parameters, select) {
        const pathLabel = dialog.querySelector("[data-directory-path]");
        const parent = dialog.querySelector("[data-directory-parent]");
        const children = dialog.querySelector("[data-directory-children]");
        const status = dialog.querySelector("[data-directory-status]");
        const choose = dialog.querySelector("[data-directory-choose]");
        let listing;
        let pending;

        function clear() {
            pending?.abort();
            listing = null;
            choose.disabled = true;
            pathLabel.textContent = "";
            status.textContent = "";
            parent.hidden = true;
            children.replaceChildren();
        }

        async function show(path = "") {
            pending?.abort();
            const request = new AbortController();
            pending = request;
            status.textContent = "正在读取目录…";
            choose.disabled = true;
            try {
                const csrf = form?.elements._csrf?.value || "";
                const response = await fetch(dialog.dataset.url, {
                    method: "POST",
                    body: new URLSearchParams({ ...parameters(), path, _csrf: csrf }),
                    signal: request.signal
                });
                const data = await response.json();
                if (request.signal.aborted) return;
                if (!response.ok) throw new Error(data.message);
                listing = data;
                pathLabel.textContent = listing.path;
                parent.hidden = listing.parent === null || listing.parent === undefined;
                const items = normalizeItems(listing);
                const rows = document.createDocumentFragment();
                for (const item of items) {
                    const row = document.createElement("li");
                    const button = document.createElement("button");
                    button.type = "button";
                    button.className = "btn btn-secondary directory-picker";
                    button.textContent = item.name;
                    button.addEventListener("click", () => show(item.path));
                    row.append(button);
                    rows.append(row);
                }
                children.replaceChildren(rows);
                if (listing.selectable === false && items.length) {
                    status.textContent = "请选择要进入的磁盘或下级目录。";
                } else {
                    status.textContent = items.length ? "" : "当前目录没有子目录。";
                }
                pathLabel.focus();
            } catch (failure) {
                if (!request.signal.aborted) {
                    status.textContent = failure instanceof SyntaxError || failure instanceof TypeError
                        ? "无法读取目录，请重试。" : failure.message;
                }
            } finally {
                if (pending === request && !request.signal.aborted) {
                    choose.disabled = !listing || listing.selectable === false;
                }
            }
        }

        parent.addEventListener("click", () => show(listing.parent));
        choose.addEventListener("click", () => {
            select(listing);
            dialog.close();
        });
        dialog.addEventListener("close", () => { if (!dialog.open) clear(); });
        return { clear, show };
    }

    const remotePicker = document.querySelector("[data-remote-picker]");
    const remoteDialog = document.getElementById("remote-directories");
    if (remotePicker && remoteDialog) {
        const form = remotePicker.form;
        const endpoint = form.querySelector("select[name=endpointId]");
        const pathInput = document.getElementById(remotePicker.dataset.remotePicker);
        const remoteBrowser = directoryBrowser(remoteDialog, form, () => ({ endpointId: endpoint.value }), listing => {
            pathInput.value = listing.path;
        });

        endpoint?.addEventListener("change", () => {
            pathInput.value = "";
            report("");
        });
        remotePicker.addEventListener("click", () => {
            if (!endpoint.value) {
                report(remotePicker.dataset.endpointRequired);
                endpoint.focus();
                return;
            }
            report("");
            remoteBrowser.clear();
            remoteDialog.showModal();
            remoteBrowser.show();
        });
    }

    const localPicker = document.querySelector("[data-local-picker]");
    const localDialog = document.getElementById("local-directories");
    if (localPicker && localDialog) {
        const form = localPicker.form;
        const pathInput = document.getElementById(localPicker.dataset.localPicker);
        const writable = localPicker.dataset.localWritable === "true";
        const localBrowser = directoryBrowser(localDialog, form, () => ({ writable: String(writable) }), listing => {
            pathInput.value = listing.path;
        });

        localPicker.addEventListener("click", () => {
            report("");
            localBrowser.clear();
            localDialog.showModal();
            localBrowser.show(pathInput.value.trim());
        });
    }
})();
