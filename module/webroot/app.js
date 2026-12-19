(() => {
  const DEFAULT_PORT = 49315;
  let state = null;
  let syncPort = DEFAULT_PORT;
  let selectedOsMode = "auto";
  let selectedAuthMode = "auto";

  const $ = (id) => document.getElementById(id);
  const t = (...args) => (window.ConahI18n ? window.ConahI18n.t(...args) : args[0]);

  function toast(msg) {
    const el = $("toast");
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(toast._t);
    toast._t = setTimeout(() => el.classList.add("hidden"), 2600);
  }

  function escapeHtml(s) {
    return String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  }

  function shQuote(s) {
    return "'" + String(s).replace(/'/g, "'\\''") + "'";
  }

  function ksuExec(cmd) {
    return new Promise((resolve, reject) => {
      if (typeof ksu === "undefined" || typeof ksu.exec !== "function") {
        reject(new Error("请在 KernelSU / SukiSU Manager 的模块 WebUI 中打开"));
        return;
      }
      const cb = `__conah_cb_${Date.now()}_${Math.floor(Math.random() * 1e6)}`;
      window[cb] = (errno, stdout, stderr) => {
        delete window[cb];
        resolve({ errno, stdout: stdout || "", stderr: stderr || "" });
      };
      try {
        ksu.exec(cmd, "{}", cb);
      } catch (e) {
        delete window[cb];
        reject(e);
      }
    });
  }

  async function api(method, path, bodyObj) {
    const port = syncPort || DEFAULT_PORT;
    const url = `http://127.0.0.1:${port}${path}`;
    const body = bodyObj ? JSON.stringify(bodyObj) : "";
    let cmd;
    if (body) {
      const byteLen = unescape(encodeURIComponent(body)).length;
      const rawReq = `${method} ${path} HTTP/1.0\r\nHost: 127.0.0.1:${port}\r\nContent-Type: application/json\r\nContent-Length: ${byteLen}\r\nConnection: close\r\n\r\n${body}`;
      cmd = `if command -v curl >/dev/null 2>&1; then curl -sS -m 5 -X ${method} -H 'Content-Type: application/json' --data-binary ${shQuote(body)} ${shQuote(url)}; else printf '%s' ${shQuote(btoa(unescape(encodeURIComponent(rawReq))))} | base64 -d | toybox nc -w 3 127.0.0.1 ${port} 2>/dev/null; fi`;
    } else {
      const rawReq = `${method} ${path} HTTP/1.0\r\nHost: 127.0.0.1:${port}\r\nConnection: close\r\n\r\n`;
      cmd = `if command -v curl >/dev/null 2>&1; then curl -sS -m 5 -X ${method} ${shQuote(url)}; else printf '%s' ${shQuote(btoa(unescape(encodeURIComponent(rawReq))))} | base64 -d | toybox nc -w 3 127.0.0.1 ${port} 2>/dev/null; fi`;
    }
    const res = await ksuExec(cmd);
    if (!res.stdout) throw new Error("后台服务未响应（请确认模块已激活）");
    const raw = res.stdout.trim();
    const idx = raw.indexOf("{");
    const payload = idx >= 0 ? raw.slice(idx) : raw;
    return JSON.parse(payload);
  }

  function renderPairingMatrixSvg(text) {
    const N = 21;
    let h = 2166136261;
    for (let i = 0; i < text.length; i++) {
      h ^= text.charCodeAt(i);
      h = Math.imul(h, 16777619);
    }
    const isFinder = (r, c) =>
      (r < 7 && c < 7) || (r < 7 && c >= N - 7) || (r >= N - 7 && c < 7);
    const finderBit = (r, c) => {
      const rr = r >= N - 7 ? r - (N - 7) : r;
      const cc = c >= N - 7 ? c - (N - 7) : c;
      if (rr === 0 || rr === 6 || cc === 0 || cc === 6) return 1;
      if (rr >= 2 && rr <= 4 && cc >= 2 && cc <= 4) return 1;
      return 0;
    };
    let rects = "";
    for (let r = 0; r < N; r++) {
      for (let c = 0; c < N; c++) {
        let on = false;
        if (isFinder(r, c)) on = finderBit(r, c) === 1;
        else if (r === 6 || c === 6) on = (r + c) % 2 === 0;
        else {
          h ^= (r * 31 + c * 17) & 0xff;
          h = Math.imul(h, 16777619);
          on = (h >>> 24) % 2 === 0;
        }
        if (on) rects += `<rect x="${c}" y="${r}" width="1" height="1" fill="#111827"/>`;
      }
    }
    return `<svg viewBox="0 0 ${N} ${N}" xmlns="http://www.w3.org/2000/svg">${rects}</svg>`;
  }

  function formatAgo(ts) {
    if (!ts) return t("agoNever");
    const diff = Math.max(0, Math.floor((Date.now() - ts) / 1000));
    if (diff < 60) return t("agoSec", diff);
    if (diff < 3600) return t("agoMin", Math.floor(diff / 60));
    return t("agoHr", Math.floor(diff / 3600));
  }

  function setSegmented(containerId, value) {
    const box = $(containerId);
    if (!box) return;
    box.querySelectorAll("button").forEach((b) => {
      b.classList.toggle("active", b.dataset.val === value);
    });
  }

  function bindSegmented(containerId, onSelect) {
    const box = $(containerId);
    if (!box) return;
    box.querySelectorAll("button").forEach((b) => {
      b.addEventListener("click", () => {
        setSegmented(containerId, b.dataset.val);
        onSelect(b.dataset.val);
      });
    });
  }

  async function copyText(text, okMsg) {
    try {
      await navigator.clipboard.writeText(text);
      toast(okMsg);
    } catch (_) {
      toast("请长按上方内容手动复制");
    }
  }

  function render() {
    if (!state) return;
    const isHyper = state.osMode === "hyperos" || state.fileShareEnabled === false;
    const romTag = state.romLabel || (isHyper ? "HyperOS" : "AOSP");
    const paired = state.paired || [];
    const ips = state.ips || [];

    $("appTitle").textContent = isHyper ? t("appTitleHyper") : t("appTitleAosp");
    $("modeChip").textContent = isHyper ? t("modeLite", romTag) : t("modeFull", romTag);
    $("subtitle").textContent = isHyper
      ? t("subHyper", state.deviceName)
      : t("subAosp", state.deviceName, state.bleState || t("standby"));

    $("heroPaired").textContent = String(paired.length);
    $("heroDaemon").textContent = state.daemonAlive
      ? t("daemonOnline", (state.daemonSource || "ok").toUpperCase())
      : t("daemonOff");
    $("heroIcon").textContent = state.hideIcon ? t("iconHidden") : t("iconShown");

    $("hyperOsBanner").classList.toggle("hidden", !isHyper);
    $("rowStBle").classList.toggle("hidden", isHyper);
    $("rowStMac").classList.toggle("hidden", isHyper);
    $("rowAutoAccept").classList.toggle("hidden", isHyper);
    $("lblStName").textContent = isHyper ? t("kvDevNameHyper") : t("kvDevNameAosp");
    $("lblCfgName").textContent = isHyper ? t("lblCfgNameHyper") : t("lblCfgNameAosp");

    $("stMode").textContent = isHyper ? t("modeDescHyper", romTag) : t("modeDescAosp", romTag);
    $("stBle").textContent = state.bleState || "-";
    $("stName").textContent = state.deviceName || "-";
    $("stMac").textContent = state.mac || t("macUnknown");
    $("stIps").textContent = ips.length ? ips.join(", ") : t("ipNone");
    $("stPort").textContent = String(state.syncPort || DEFAULT_PORT);

    // 授权与守护状态（模块模式下隐藏授权选择，仅显示当前 KernelSU / Magisk SU 运行状态）
    const isModule = state.moduleMode !== false;
    const rfLabel = state.rootFramework || "KernelSU / Magisk SU";
    const authPill = $("authStatusPill");
    const authModuleNotice = $("authModuleNotice");
    const authManualArea = $("authManualArea");
    if (authModuleNotice) {
      authModuleNotice.classList.toggle("hidden", !isModule);
      authModuleNotice.textContent = t("authModuleNotice", rfLabel);
    }
    if (authManualArea) {
      authManualArea.classList.toggle("hidden", isModule);
    }
    if (isModule) {
      authPill.textContent = t("authModuleRunning", rfLabel);
      authPill.className = "m3-status-pill ok";
    } else if (state.daemonAlive) {
      authPill.textContent = t("authRunning", state.daemonSource || "root");
      authPill.className = "m3-status-pill ok";
    } else {
      authPill.textContent = t("authStopped");
      authPill.className = "m3-status-pill warn";
    }
    $("stDaemon").textContent = state.daemonAlive
      ? (isModule ? `${t("authModuleRunning", rfLabel)} (PID ${state.daemonPid || "-"})` : `PID ${state.daemonPid || "-"} · UID ${state.daemonUid ?? "-"} (${state.daemonSource || "-"})`)
      : t("daemonNoBeat");
    $("stShizuku").textContent = !state.shizukuInstalled
      ? t("shizukuNone")
      : !state.shizukuAlive
      ? t("shizukuStopped")
      : state.shizukuGranted
      ? t("shizukuGranted")
      : t("shizukuNeedPerm");
    $("stRoot").textContent = state.hasRoot ? t("rootAvail") : t("rootNone");
    $("adbCmdBox").textContent = state.adbCommand || "";

    // 配置控件同步
    selectedOsMode = state.osModeConfig || selectedOsMode || "auto";
    selectedAuthMode = state.authMode || selectedAuthMode || "auto";
    setSegmented("segOsMode", selectedOsMode);
    setSegmented("segAuthMode", selectedAuthMode);
    $("cfgAutoAccept").checked = !!state.autoAccept;
    $("cfgClipSync").checked = !!state.clipSync;
    $("quickClipToggle").checked = !!state.clipSync;
    $("cfgHideIcon").checked = !!state.hideIcon;
    $("cfgAutoStart").checked = state.autoStart !== false;
    $("cfgPort").value = String(state.syncPort || DEFAULT_PORT);

    // 配对码
    const code = state.pairingCode || "------";
    $("pairCode").textContent = code;
    updateCountdown();
    const primaryIp = ips[0] || "127.0.0.1";
    const uri = `conah://pair?host=${primaryIp}&port=${state.syncPort || DEFAULT_PORT}&code=${code}&name=${encodeURIComponent(state.deviceName || "")}`;
    $("pairUri").textContent = uri;
    $("qrBox").innerHTML = renderPairingMatrixSvg(uri);

    // 剪贴板 & 日志
    const clipSummary = state.lastClipKind === "image"
      ? (state.lastClipText || t("clipImageTag"))
      : t("clipCharsFmt", (state.lastClipText || "").length);
    $("lastClipInfo").textContent = state.lastClipTs
      ? t("lastClipFmt", state.lastClipSource || "-", formatAgo(state.lastClipTs), clipSummary)
      : t("lastClipNone");
    $("logBox").textContent = (state.logs || []).join("\n") || "(暂无日志)";

    // 局域网自动发现列表
    const discList = state.discovered || [];
    const discBox = $("discoveredList");
    if (!discList.length) {
      discBox.innerHTML = `<div class="m3-empty">暂未发现同网段设备，可点击右上角「扫描」。</div>`;
    } else {
      discBox.innerHTML = "";
      discList.forEach((d) => {
        const el = document.createElement("div");
        el.className = "m3-peer";
        const initial = (d.name || "?").trim().charAt(0).toUpperCase() || "?";
        el.innerHTML = `
          <div class="m3-peer-head">
            <div class="m3-peer-left">
              <div class="m3-avatar">${escapeHtml(initial)}</div>
              <div>
                <div class="m3-peer-title">
                  <span class="m3-dot online"></span>
                  ${escapeHtml(d.name)}
                  <span class="m3-badge">${d.type === "windows" ? "Windows" : "Android"}</span>
                  ${d.paired ? '<span class="m3-badge">已配对</span>' : ""}
                </div>
                <div class="m3-peer-meta">${escapeHtml(d.host)}:${d.port} · ${formatAgo(d.lastSeen)}</div>
              </div>
            </div>
            <button class="m3-btn m3-btn-tonal m3-btn-sm disc-fill">填入</button>
          </div>
        `;
        el.querySelector(".disc-fill").addEventListener("click", () => {
          $("connectHost").value = d.host;
          $("connectPort").value = String(d.port || 49316);
          $("connectCode").focus();
          toast(`已填入 ${d.name} (${d.host}:${d.port})`);
        });
        discBox.appendChild(el);
      });
    }

    // 已配对设备列表
    $("pairedCount").textContent = String(paired.length);
    const box = $("pairedList");
    if (!paired.length) {
      box.innerHTML = `<div class="m3-empty">${escapeHtml(t("pairedEmpty"))}</div>`;
      return;
    }
    box.innerHTML = "";
    paired.forEach((d) => {
      const online = d.lastSeen && Date.now() - d.lastSeen < 10 * 60 * 1000;
      const initial = (d.name || "?").trim().charAt(0).toUpperCase() || "?";
      const el = document.createElement("div");
      el.className = "m3-peer";
      el.innerHTML = `
        <div class="m3-peer-head">
          <div class="m3-peer-left">
            <div class="m3-avatar">${escapeHtml(initial)}</div>
            <div>
              <div class="m3-peer-title">
                <span class="m3-dot ${online ? "online" : ""}"></span>
                ${escapeHtml(d.name)}
                <span class="m3-badge">${d.type === "windows" ? "Windows" : "Android"}</span>
              </div>
              <div class="m3-peer-meta">${escapeHtml(d.host)}:${d.port} · ${formatAgo(d.lastSeen)}</div>
            </div>
          </div>
          <label class="m3-switch" title="同步开关">
            <input type="checkbox" class="peer-sync" ${d.clipSync ? "checked" : ""} />
            <span class="m3-track"><span class="m3-thumb"></span></span>
          </label>
        </div>
        <div class="m3-peer-actions">
          <button class="m3-btn m3-btn-filled m3-btn-sm peer-send">${escapeHtml(t("btnSendClip"))}</button>
          <button class="m3-btn m3-btn-tonal m3-btn-sm peer-rename">${escapeHtml(t("btnRename"))}</button>
          <button class="m3-btn m3-btn-danger m3-btn-sm peer-del">${escapeHtml(t("btnDelete"))}</button>
        </div>
      `;
      el.querySelector(".peer-sync").addEventListener("change", async (ev) => {
        await api("POST", "/internal/pair/update", { id: d.id, clipSync: ev.target.checked });
        toast(ev.target.checked ? "已开启剪贴板同步" : "已关闭剪贴板同步");
        refresh();
      });
      el.querySelector(".peer-send").addEventListener("click", async () => {
        const text = $("clipText").value.trim() || state.lastClipText || "";
        if (!text) return toast("请先在「剪贴板」页输入要发送的文本");
        const r = await api("POST", "/internal/clip/send", { text, targetId: d.id });
        toast(r.sentCount > 0 ? `已发送到 ${d.name}` : `发送失败，请检查 ${d.name} 是否在线`);
        refresh();
      });
      el.querySelector(".peer-rename").addEventListener("click", async () => {
        const nn = prompt("输入新的设备备注名：", d.name);
        if (!nn) return;
        await api("POST", "/internal/pair/update", { id: d.id, name: nn });
        toast("已更新设备名称");
        refresh();
      });
      el.querySelector(".peer-del").addEventListener("click", async () => {
        if (!confirm(`确定删除已配对设备「${d.name}」？`)) return;
        await api("POST", "/internal/pair/delete", { id: d.id });
        toast("已删除配对");
        refresh();
      });
      box.appendChild(el);
    });
  }

  function updateCountdown() {
    if (!state || !state.pairingExpiresAt) return;
    const remSec = Math.max(0, Math.floor((state.pairingExpiresAt - Date.now()) / 1000));
    const mm = String(Math.floor(remSec / 60)).padStart(2, "0");
    const ss = String(remSec % 60).padStart(2, "0");
    $("pairExpire").textContent = remSec > 0 ? t("pairExpireLeft", mm, ss) : t("pairExpired");
  }

  async function loadConfFile() {
    try {
      const r = await ksuExec("cat /data/adb/conah/conah.conf 2>/dev/null");
      const lines = (r.stdout || "").split("\n");
      const map = {};
      lines.forEach((ln) => {
        if (!ln || ln.trim().startsWith("#") || !ln.includes("=")) return;
        const i = ln.indexOf("=");
        map[ln.slice(0, i).trim()] = ln.slice(i + 1).trim();
      });
      if (map.DEVICE_NAME !== undefined) $("cfgName").value = map.DEVICE_NAME;
      if (map.SYNC_PORT) syncPort = parseInt(map.SYNC_PORT, 10) || DEFAULT_PORT;
      if (map.OS_MODE) selectedOsMode = map.OS_MODE.toLowerCase();
      if (map.AUTH_MODE) selectedAuthMode = map.AUTH_MODE.toLowerCase();
      if (map.PROXIMITY_PAIR !== undefined && $("cfgProxPair")) $("cfgProxPair").checked = map.PROXIMITY_PAIR !== "false";
      if (map.SHOW_NOTIF !== undefined && $("cfgShowNotif")) $("cfgShowNotif").checked = map.SHOW_NOTIF === "true";
      if (map.SHARE_TIMEOUT_MIN !== undefined) selectedShareTimeout = String(map.SHARE_TIMEOUT_MIN);
      setSegmented("segOsMode", selectedOsMode);
      setSegmented("segAuthMode", selectedAuthMode);
      setSegmented("segShareTimeout", selectedShareTimeout);
    } catch (_) {}
  }

  async function refresh() {
    try {
      state = await api("GET", "/internal/status");
      if (state && state.syncPort) syncPort = state.syncPort;
      render();
    } catch (e) {
      $("subtitle").textContent = e.message;
      $("modeChip").textContent = "离线";
      toast(e.message);
    }
  }

  // Navigation Bar 切换
  document.querySelectorAll(".m3-nav-item").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll(".m3-nav-item").forEach((b) => b.classList.remove("active"));
      document.querySelectorAll(".m3-panel").forEach((p) => p.classList.remove("active"));
      btn.classList.add("active");
      $("tab-" + btn.dataset.tab).classList.add("active");
    });
  });

  let selectedShareTimeout = "10";
  bindSegmented("segOsMode", (val) => { selectedOsMode = val; });
  bindSegmented("segAuthMode", (val) => { selectedAuthMode = val; });
  bindSegmented("segShareTimeout", (val) => { selectedShareTimeout = val; });
  if (window.ConahI18n) {
    setSegmented("segLang", window.ConahI18n.getPref());
    window.ConahI18n.applyStatic();
    bindSegmented("segLang", (val) => {
      window.ConahI18n.setPref(val);
      render();
    });
    const btnLang = $("btnLangToggle");
    if (btnLang) {
      btnLang.addEventListener("click", () => {
        const next = window.ConahI18n.resolveLang() === "zh" ? "en" : "zh";
        window.ConahI18n.setPref(next);
        setSegmented("segLang", next);
        render();
      });
    }
  }

  $("btnRefresh").addEventListener("click", refresh);
  $("btnReloadLogs").addEventListener("click", refresh);
  $("btnNewCode").addEventListener("click", async () => {
    await api("POST", "/internal/pair/new", {});
    toast("已刷新 6 位配对码");
    refresh();
  });
  $("btnCopyUri").addEventListener("click", () => copyText($("pairUri").textContent, "已复制配对串"));
  $("btnCopyAdb").addEventListener("click", () => copyText($("adbCmdBox").textContent, "已复制 ADB 授权命令"));

  $("btnScanLan").addEventListener("click", async () => {
    try {
      await api("POST", "/internal/discover/scan", {});
      toast("已广播局域网探测包…");
      setTimeout(refresh, 1200);
    } catch (e) {
      toast("扫描失败：" + e.message);
    }
  });

  $("quickClipToggle").addEventListener("change", async (ev) => {
    try {
      const enabled = ev.target.checked;
      await api("POST", "/internal/clip/toggle", { enabled });
      toast(enabled ? "已开启共享剪贴板（文本+图片）" : "已关闭共享剪贴板");
      refresh();
    } catch (e) {
      toast("切换失败：" + e.message);
    }
  });

  $("btnStartDaemon").addEventListener("click", async () => {
    try {
      if (selectedAuthMode === "adb") {
        copyText($("adbCmdBox").textContent, "ADB 模式请复制命令并在电脑终端执行");
        return;
      }
      const r = await api("POST", "/internal/auth/launch", { mode: selectedAuthMode });
      toast(r.ok ? "已触发启动剪贴板守护" : "启动失败，请检查 Root 或 Shizuku 授权");
      setTimeout(refresh, 1200);
    } catch (e) {
      toast("启动失败：" + e.message);
    }
  });

  $("btnConnectPair").addEventListener("click", async () => {
    const host = $("connectHost").value.trim();
    const port = parseInt($("connectPort").value, 10) || 49316;
    const code = $("connectCode").value.trim();
    if (!host || !code) return toast("请输入对方 IP 与配对码");
    try {
      const r = await api("POST", "/internal/pair/connect", { host, port, code });
      if (r.ok) {
        toast(`已配对：${r.device.name}`);
        $("connectCode").value = "";
        refresh();
      } else {
        toast("配对失败：" + (r.error || "未知错误"));
      }
    } catch (e) {
      toast("配对失败：" + e.message);
    }
  });

  $("btnSendClipAll").addEventListener("click", async () => {
    const text = $("clipText").value.trim();
    if (!text) return toast("请输入要发送的文本");
    const r = await api("POST", "/internal/clip/send", { text });
    toast(`已同步给 ${r.sentCount || 0} 台设备`);
    refresh();
  });

  const openMiShare = () =>
    ksuExec("am start -a com.miui.mishare.action.MiShareSettings >/dev/null 2>&1 || am start -n com.miui.mishare.connectivity/com.miui.mishare.activity.MiShareSettingsActivity >/dev/null 2>&1 || am start -a android.settings.WIRELESS_SETTINGS >/dev/null 2>&1");

  if ($("btnOpenMiShareTop")) $("btnOpenMiShareTop").addEventListener("click", openMiShare);

  $("btnOpenApp").addEventListener("click", async () => {
    try {
      await ksuExec("am start -n io.conah.mta/.MainActivity >/dev/null 2>&1");
    } catch (e) {
      toast("打开 App 失败：" + e.message);
    }
  });

  $("btnSaveConf").addEventListener("click", async () => {
    const name = $("cfgName").value.trim().slice(0, 16);
    const portVal = Math.min(65535, Math.max(1024, parseInt($("cfgPort").value, 10) || DEFAULT_PORT));
    const autoAccept = $("cfgAutoAccept").checked ? "true" : "false";
    const clipSync = $("cfgClipSync").checked ? "true" : "false";
    const proxPair = $("cfgProxPair") ? ($("cfgProxPair").checked ? "true" : "false") : "true";
    const showNotif = $("cfgShowNotif") ? ($("cfgShowNotif").checked ? "true" : "false") : "false";
    const hideIcon = $("cfgHideIcon").checked ? "true" : "false";
    const autoStart = $("cfgAutoStart").checked ? "true" : "false";
    const conf = [
      "# ConAH MTA 配置（由 KernelSU Material You WebUI 更新）",
      `OS_MODE=${selectedOsMode}`,
      `AUTH_MODE=${selectedAuthMode}`,
      `AUTO_START=${autoStart}`,
      `HIDE_ICON=${hideIcon}`,
      `DEVICE_NAME=${name}`,
      `AUTO_ACCEPT=${autoAccept}`,
      `CLIP_SYNC=${clipSync}`,
      `PROXIMITY_PAIR=${proxPair}`,
      `SHOW_NOTIF=${showNotif}`,
      `SHARE_TIMEOUT_MIN=${selectedShareTimeout}`,
      `SYNC_PORT=${portVal}`,
      "WATCHDOG_INTERVAL=30",
      ""
    ].join("\n");
    const cmd = `mkdir -p /data/adb/conah && printf '%s' ${shQuote(conf)} > /data/adb/conah/conah.conf && /data/adb/modules/conah_mta/action.sh >/dev/null 2>&1 || true`;
    await ksuExec(cmd);
    toast("配置已保存并热应用（图标与模式即时生效）");
    setTimeout(refresh, 900);
  });

  loadConfFile().then(refresh);
  setInterval(updateCountdown, 1000);
})();
