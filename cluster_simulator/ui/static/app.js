(() => {
  const canvas = document.getElementById("cluster-canvas");
  const ctx = canvas.getContext("2d", { alpha: false });
  const hudCanvas = document.createElement("canvas");
  const hudCtx = hudCanvas.getContext("2d", { willReadFrequently: true });

  const state = {
    sim: null,
    lamps: [],
    ws: null,
    videoBitmap: null,
    videoMeta: null,
    videoBusy: false,
    showGuides: true,
    useCustomSkin: false,
    skinOverlay: true,
    skins: { dark: null, light: null },
    skinSource: { dark: null, light: null },
    targetDirty: false,
  };

  // ==================== API & WebSocket ====================

  async function postAction(payload) {
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
      state.ws.send(JSON.stringify(payload));
      return;
    }
    try {
      await fetch("/api/action", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
    } catch (_) {}
  }

  function appendLog(entry) {
    const box = document.getElementById("log-box");
    const div = document.createElement("div");
    div.className = `log-line log-${entry.level || "info"}`;
    div.innerHTML = `<span class="log-ts">[${entry.ts}]</span>${escapeHtml(entry.msg)}`;
    box.appendChild(div);
    while (box.children.length > 220) box.removeChild(box.firstChild);
    box.scrollTop = box.scrollHeight;
  }

  function escapeHtml(s) {
    return String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
  }

  function loadSkinImage(themeKey, src, label) {
    const img = new Image();
    img.onload = () => {
      state.skins[themeKey] = img;
      state.skinSource[themeKey] = label;
      updateSkinStatus();
    };
    img.src = src;
  }

  function updateSkinStatus() {
    const parts = [];
    if (state.skinSource.dark) parts.push(`黑:${state.skinSource.dark}`);
    if (state.skinSource.light) parts.push(`白:${state.skinSource.light}`);
    document.getElementById("skin-status").textContent =
      parts.length ? `已加载底图 (${parts.join(" / ")})` : "默认 Canvas 高仿底图";
  }

  function connectWS() {
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const ws = new WebSocket(`${proto}//${location.host}/ws`);
    ws.binaryType = "arraybuffer";
    state.ws = ws;

    ws.onmessage = async (ev) => {
      if (typeof ev.data === "string") {
        const msg = JSON.parse(ev.data);
        if (msg.type === "init") {
          state.lamps = msg.lamps || [];
          renderLampCatalog();
          renderBodyCatalog(msg.body_parts || []);
          const box = document.getElementById("log-box");
          box.innerHTML = "";
          (msg.logs || []).forEach(appendLog);
          if (msg.local_skins?.dark) loadSkinImage("dark", `/api/skin/dark?t=${Date.now()}`, "local_skins");
          if (msg.local_skins?.light) loadSkinImage("light", `/api/skin/light?t=${Date.now()}`, "local_skins");
          applySimState(msg.state);
        } else if (msg.type === "state") {
          applySimState(msg.state);
        } else if (msg.type === "log") {
          appendLog(msg.entry);
        }
        return;
      }

      // Binary frame: [4B BE metaLen][metaJson][rawJpeg]
      if (state.videoBusy) return;
      state.videoBusy = true;
      try {
        const buf = ev.data;
        const dv = new DataView(buf);
        const metaLen = dv.getUint32(0, false);
        const metaBytes = new Uint8Array(buf, 4, metaLen);
        const meta = JSON.parse(new TextDecoder().decode(metaBytes));
        const jpegBlob = new Blob([new Uint8Array(buf, 4 + metaLen)], { type: "image/jpeg" });
        const bmp = await createImageBitmap(jpegBlob);
        if (state.videoBitmap) state.videoBitmap.close();
        state.videoBitmap = bmp;
        state.videoMeta = meta;
      } catch (_) {
      } finally {
        state.videoBusy = false;
      }
    };

    ws.onclose = () => {
      setTimeout(connectWS, 1000);
    };
  }

  // ==================== UI 绑定与状态同步 ====================

  function renderBodyCatalog(parts) {
    const root = document.getElementById("body-parts");
    document.getElementById("body-card").hidden = !parts.length;
    root.replaceChildren();
    const update = car_body => postAction({ action: "update_vehicle", fields: { car_body } });
    for (const { key, label, bit } of parts) {
      const button = document.createElement("button");
      button.className = "lamp-chip info";
      button.dataset.body = key;
      button.title = `pkt10[+0x10] bit ${bit}`;
      button.textContent = label;
      button.onclick = () => update({ [key]: !state.sim.vehicle.car_body[key] });
      root.appendChild(button);
    }
    document.getElementById("body-clear").onclick = () => update(Object.fromEntries(parts.map(p => [p.key, false])));
    document.getElementById("body-follow").onclick = () => update(null);
  }

  function renderLampCatalog() {
    const root = document.getElementById("lamp-groups");
    root.innerHTML = "";
    const groups = new Map();
    for (const lamp of state.lamps) {
      if (!groups.has(lamp.group)) groups.set(lamp.group, []);
      groups.get(lamp.group).push(lamp);
    }
    for (const [gName, items] of groups.entries()) {
      const wrap = document.createElement("div");
      wrap.innerHTML = `<div class="lamp-group-title">${gName}</div>`;
      const list = document.createElement("div");
      list.className = "lamp-list";
      for (const lamp of items) {
        const chip = document.createElement("span");
        chip.className = `lamp-chip ${lamp.severity}`;
        chip.dataset.lampKey = lamp.key;
        chip.title = `pkt10[+0x${lamp.word === 1 ? "08" : "0C"}] bit ${lamp.bit}`;
        chip.textContent = lamp.label;
        chip.onclick = () => {
          const cur = Boolean(state.sim?.vehicle?.lamps?.[lamp.key]);
          postAction({ action: "update_vehicle", fields: { lamps: { [lamp.key]: !cur } } });
        };
        list.appendChild(chip);
      }
      wrap.appendChild(list);
      root.appendChild(wrap);
    }
  }

  function applySimState(sim) {
    if (!sim) return;
    state.sim = sim;
    const v = sim.vehicle;

    // Top pills
    document.getElementById("model-badge").textContent = `${v.model_name} · ${v.screen_w}×${v.screen_h}`;
    setPill("pill-10010", sim.conn_10010 ? `10010 已连` : `10010 未连`, sim.conn_10010 ? "ok" : "");
    setPill("pill-10011", sim.conn_10011 ? `10011 已连` : `10011 未连`, sim.conn_10011 ? "ok" : "");
    setPill("pill-gate", `GATE: ${sim.allow_disp}`, sim.allow_disp ? "active" : "");
    setPill("pill-mode", `MODE: ${sim.disp_mode_name}`, sim.disp_mode > 0 ? "active" : "");
    const lf = sim.last_frame || {};
    const kb = lf.size ? (lf.size / 1024).toFixed(1) : "0.0";
    setPill("pill-fps", `${(lf.fps || 0).toFixed(1)} fps · ${kb} KB`, sim.video_showing ? "ok" : "");

    // Page & gesture
    const pTitle = (v.page_titles && v.page_titles[String(v.cur_page)]) || "";
    document.getElementById("lbl-page").textContent = `${v.cur_page} (${pTitle})`;
    document.getElementById("lbl-gesture").textContent = `${sim.gesture_window_unique} / ${v.page_cycle.length} 页`;
    document.getElementById("lbl-anim").textContent = sim.powered_on
      ? (sim.anim_done ? "anim_done=1 (就绪)" : `anim_done=0 (${Math.round(sim.boot_progress * 100)}%)`)
      : "已下电";

    // Target inputs (avoid clobbering while typing)
    if (!state.targetDirty) {
      if (document.activeElement !== document.getElementById("inp-host")) {
        document.getElementById("inp-host").value = sim.target_host;
      }
      if (document.activeElement !== document.getElementById("inp-p10")) {
        document.getElementById("inp-p10").value = sim.port_10010;
      }
      if (document.activeElement !== document.getElementById("inp-p11")) {
        document.getElementById("inp-p11").value = sim.port_10011;
      }
    }
    document.getElementById("chk-strict-hw").checked = Boolean(sim.strict_hw);
    const adBtn = document.getElementById("btn-auto-drive");
    adBtn.textContent = sim.auto_drive ? "动态模拟驾驶：开" : "动态模拟驾驶：关";
    adBtn.className = sim.auto_drive ? "btn btn-xs btn-ok" : "btn btn-xs btn-accent";

    // Segmented controls
    syncSeg("seg-gear", v.gear);
    syncSeg("seg-mode", v.drive_mode);
    syncSeg("seg-pt", String(v.powertrain));

    // Sliders
    syncSlider("rng-speed", "val-speed", v.speed_kmh);
    syncSlider("rng-power", "val-power", v.power_pct);
    document.getElementById("val-power-kw").textContent = v.power_kw;
    syncSlider("rng-soc", "val-soc", v.soc);
    syncSlider("rng-ev-range", "val-ev-range", v.ev_range_km);
    syncSlider("rng-fuel-level", "val-fuel-level", v.fuel_bars);
    document.getElementById("rng-fuel-level").disabled = v.powertrain !== 1;

    document.querySelectorAll(".tire-inp").forEach((el) => {
      if (document.activeElement !== el) el.value = v.tire_kpa[Number(el.dataset.idx)];
    });
    if (document.activeElement !== document.getElementById("inp-fault-pop")) {
      document.getElementById("inp-fault-pop").value = v.fault_popup_id;
    }
    if (document.activeElement !== document.getElementById("inp-adas-pop")) {
      document.getElementById("inp-adas-pop").value = v.adas_popup_id;
    }

    // Lamp chips & words
    document.getElementById("lbl-lamp-words").textContent = `W1=${v.lamp_word1} W2=${v.lamp_word2}`;
    document.querySelectorAll("[data-lamp-key]").forEach((chip) => {
      const on = Boolean(v.lamps && v.lamps[chip.dataset.lampKey]);
      chip.classList.toggle("on", on);
    });

    if (v.car_body) {
      document.getElementById("body-word").textContent =
        `${v.car_body_manual ? "独立控制" : "跟随指示灯"} · ${v.car_body_word}`;
      document.querySelectorAll("#body-parts button").forEach(button => {
        const on = Boolean(v.car_body[button.dataset.body]);
        button.classList.toggle("on", on);
        button.setAttribute("aria-pressed", String(on));
      });
    }

    // Bottom stats
    document.getElementById("lbl-frames").textContent = `解码帧: ${sim.decoded_frames} · 错误帧: ${sim.err_frames}`;
    if (sim.video_showing && lf.w > 0) {
      document.getElementById("lbl-win").textContent =
        `窗口: (${sim.session_cfg.x},${sim.session_cfg.y}) ${lf.w}×${lf.h} [${lf.subsampling}]`;
    } else {
      document.getElementById("lbl-win").textContent = `窗口: 未投屏`;
    }

    if (!sim.video_showing && state.videoBitmap) {
      state.videoBitmap.close();
      state.videoBitmap = null;
      state.videoMeta = null;
    }
  }

  function setPill(id, text, cls) {
    const el = document.getElementById(id);
    el.textContent = text;
    el.className = `pill ${cls || ""}`;
  }

  function syncSeg(id, activeVal) {
    document.querySelectorAll(`#${id} button`).forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.val === activeVal);
    });
  }

  function syncSlider(rngId, valId, val) {
    const el = document.getElementById(rngId);
    if (document.activeElement !== el) el.value = val;
    document.getElementById(valId).textContent = val;
  }

  // ==================== 1280x480 Canvas 仪表绘制 ====================

  function drawFrame() {
    requestAnimationFrame(drawFrame);
    const sim = state.sim;
    if (!sim) {
      ctx.fillStyle = "#06090f";
      ctx.fillRect(0, 0, 1280, 480);
      ctx.fillStyle = "#64748b";
      ctx.font = "22px sans-serif";
      ctx.textAlign = "center";
      ctx.fillText("正在连接模拟器后端...", 640, 248);
      return;
    }

    // 1. 下电状态
    if (!sim.powered_on) {
      ctx.fillStyle = "#04060a";
      ctx.fillRect(0, 0, 1280, 480);
      ctx.fillStyle = "#334155";
      ctx.font = "600 24px sans-serif";
      ctx.textAlign = "center";
      ctx.fillText("CLUSTER POWER OFF · 锁车已下电", 640, 232);
      ctx.fillStyle = "#475569";
      ctx.font = "15px monospace";
      ctx.fillText("TCP 10010 / 10011 DISCONNECTED", 640, 266);
      return;
    }

    // 2. 冷启动开机动画 (anim_done == 0)
    if (sim.anim_done === 0) {
      drawBootAnimation(sim.boot_progress, sim.vehicle.theme_dark);
      return;
    }

    // 3. 2 秒全屏欢迎水印 (disp_mode == 1)
    if (sim.disp_mode === 1) {
      drawSplashStyleA(Boolean(sim.vehicle.theme_dark), sim.splash_remain, sim.splash_sec);
      return;
    }

    // 4. 原厂仪表底层（Canvas 高仿或本地自定义底图）
    const dark = Boolean(sim.vehicle.theme_dark);
    const skinImg = state.useCustomSkin ? (dark ? state.skins.dark : state.skins.light) : null;
    if (skinImg) {
      ctx.drawImage(skinImg, 0, 0, 1280, 480);
      if (state.skinOverlay) {
        drawOemCluster(sim.vehicle, dark, true);
      }
    } else {
      drawOemCluster(sim.vehicle, dark, false);
    }

    // 5. 视频流合成层 (disp_mode = 2 FULL / 3 PIP / 4 HUD)
    if (sim.video_showing && state.videoBitmap && state.videoMeta) {
      const m = state.videoMeta;
      if (m.keep_layer1 === 0) {
        ctx.fillStyle = "#000";
        ctx.fillRect(0, 0, 1280, 480);
        ctx.drawImage(state.videoBitmap, m.x, m.y, m.w, m.h);
      } else if (m.keep_layer1 === 1) {
        ctx.fillStyle = "#000";
        ctx.fillRect(m.x, m.y, m.w, m.h);
        ctx.drawImage(state.videoBitmap, m.x, m.y, m.w, m.h);
      } else if (m.keep_layer1 === 2) {
        drawHudCutout(state.videoBitmap, m.x, m.y, m.w, m.h, m.l0_alpha || 24);
      }
    }

    // 6. 可选调试辅助线（居中推荐安全区 & 当前视频坐标框）
    if (state.showGuides) {
      drawGuides(sim);
    }
  }

  function drawBootAnimation(progress, dark) {
    ctx.fillStyle = dark ? "#070b12" : "#edf2f7";
    ctx.fillRect(0, 0, 1280, 480);
    ctx.textAlign = "center";
    ctx.fillStyle = dark ? "#e2e8f0" : "#0f172a";
    ctx.font = "600 34px sans-serif";
    ctx.fillText("WULING STARLIGHT S", 640, 206);
    ctx.fillStyle = dark ? "#64748b" : "#475569";
    ctx.font = "15px monospace";
    ctx.fillText(`BOOT ANIMATION (anim_done=0) · ${Math.round(progress * 100)}%`, 640, 246);

    const bw = 420, bh = 6, bx = 430, by = 276;
    ctx.fillStyle = dark ? "#1e293b" : "#cbd5e1";
    ctx.fillRect(bx, by, bw, bh);
    ctx.fillStyle = "#38bdf8";
    ctx.fillRect(bx, by, Math.round(bw * progress), bh);
  }

  function drawSplashStyleA(dark, remain, total) {
    const bg = dark ? "#080D11" : "#F3F6FA";
    const fg = dark ? "#DAE2E6" : "#080D11";
    const sub = dark ? "#7C93A6" : "#526576";
    const accent = dark ? "#38BDF8" : "#0284C7";

    ctx.fillStyle = bg;
    ctx.fillRect(0, 0, 1280, 480);

    // 极简光晕背景
    const grad = ctx.createRadialGradient(640, 240, 20, 640, 240, 460);
    grad.addColorStop(0, dark ? "rgba(56,189,248,0.14)" : "rgba(2,132,199,0.09)");
    grad.addColorStop(1, "rgba(0,0,0,0)");
    ctx.fillStyle = grad;
    ctx.fillRect(0, 0, 1280, 480);

    // 居中细线装饰
    const lineGrad = ctx.createLinearGradient(320, 0, 960, 0);
    lineGrad.addColorStop(0, "rgba(56,189,248,0)");
    lineGrad.addColorStop(0.5, accent);
    lineGrad.addColorStop(1, "rgba(56,189,248,0)");
    ctx.fillStyle = lineGrad;
    ctx.fillRect(320, 178, 640, 2);
    ctx.fillRect(320, 302, 640, 2);

    ctx.textAlign = "center";
    ctx.fillStyle = sub;
    ctx.font = "600 18px sans-serif";
    ctx.fillText("P O W E R   B Y", 640, 218);

    ctx.fillStyle = fg;
    ctx.font = "700 56px ui-monospace, SFMono-Regular, Menlo, sans-serif";
    ctx.fillText("#ccffee", 640, 282);

    // 底部倒计时细条
    const pct = total > 0 ? Math.max(0, Math.min(1, 1 - remain / total)) : 1;
    ctx.fillStyle = dark ? "rgba(255,255,255,0.08)" : "rgba(0,0,0,0.08)";
    ctx.fillRect(540, 344, 200, 3);
    ctx.fillStyle = accent;
    ctx.fillRect(540, 344, Math.round(200 * pct), 3);
  }

  function drawOemCluster(v, dark, overlayOnly) {
    const fg = dark ? "#E2E8F0" : "#0F172A";
    const sub = dark ? "#94A3B8" : "#475569";
    const cardBg = dark ? "rgba(18, 28, 43, 0.85)" : "rgba(255, 255, 255, 0.85)";
    const border = dark ? "rgba(56, 189, 248, 0.2)" : "rgba(15, 23, 42, 0.14)";
    const accent = dark ? "#38BDF8" : "#0284C7";

    if (!overlayOnly) {
      const bgGrad = ctx.createLinearGradient(0, 0, 0, 480);
      if (dark) {
        bgGrad.addColorStop(0, "#080E18");
        bgGrad.addColorStop(0.5, "#0D1726");
        bgGrad.addColorStop(1, "#070C14");
      } else {
        bgGrad.addColorStop(0, "#F8FAFC");
        bgGrad.addColorStop(0.5, "#EEF2F7");
        bgGrad.addColorStop(1, "#E2E8F0");
      }
      ctx.fillStyle = bgGrad;
      ctx.fillRect(0, 0, 1280, 480);

      // 左右柔和弧线
      ctx.strokeStyle = dark ? "rgba(56,189,248,0.16)" : "rgba(2,132,199,0.16)";
      ctx.lineWidth = 2;
      ctx.beginPath();
      ctx.arc(170, 245, 138, Math.PI * 0.72, Math.PI * 2.28);
      ctx.stroke();
      ctx.beginPath();
      ctx.arc(1110, 245, 138, Math.PI * 0.72, Math.PI * 2.28);
      ctx.stroke();
    }

    // ---- 顶部状态栏 (0..44) ----
    ctx.fillStyle = dark ? "rgba(6, 10, 18, 0.72)" : "rgba(255, 255, 255, 0.72)";
    ctx.fillRect(0, 0, 1280, 44);

    // 左右转向灯
    const blink = Math.floor(Date.now() / 420) % 2 === 0;
    ctx.font = "bold 24px sans-serif";
    ctx.textAlign = "left";
    ctx.fillStyle = v.lamps.turn_left && blink ? "#22C55E" : (dark ? "#1E293B" : "#CBD5E1");
    ctx.fillText("◀", 26, 30);
    ctx.textAlign = "right";
    ctx.fillStyle = v.lamps.turn_right && blink ? "#22C55E" : (dark ? "#1E293B" : "#CBD5E1");
    ctx.fillText("▶", 1254, 30);

    // 顶部时钟
    const now = new Date();
    const hhmm = `${String(now.getHours()).padStart(2, "0")}:${String(now.getMinutes()).padStart(2, "0")}`;
    ctx.fillStyle = fg;
    ctx.font = "600 18px ui-monospace, monospace";
    ctx.textAlign = "center";
    ctx.fillText(hhmm, 640, 28);

    // 顶部激活指示灯徽章
    const activeLamps = state.lamps.filter(
      (l) => v.lamps[l.key] && l.key !== "turn_left" && l.key !== "turn_right"
    );
    let lx = 78;
    ctx.font = "bold 12px sans-serif";
    ctx.textAlign = "center";
    for (const lamp of activeLamps.slice(0, 12)) {
      if (lx > 540 && lx < 740) lx = 740;
      if (lx > 1180) break;
      const color =
        lamp.severity === "crit" ? "#EF4444" :
        lamp.severity === "warn" ? "#F59E0B" :
        lamp.severity === "green" ? "#10B981" : "#38BDF8";
      ctx.fillStyle = color;
      roundRect(ctx, lx, 11, 48, 22, 5);
      ctx.fill();
      ctx.fillStyle = "#fff";
      ctx.fillText(lamp.short, lx + 24, 26);
      lx += 54;
    }

    // ---- 左侧速度表 (0..320) ----
    const spdPct = Math.min(1, v.speed_kmh / 180);
    ctx.lineWidth = 10;
    ctx.strokeStyle = dark ? "#1E293B" : "#CBD5E1";
    ctx.beginPath();
    ctx.arc(170, 245, 118, Math.PI * 0.78, Math.PI * 2.22);
    ctx.stroke();

    ctx.strokeStyle = accent;
    ctx.beginPath();
    ctx.arc(170, 245, 118, Math.PI * 0.78, Math.PI * (0.78 + 1.44 * spdPct));
    ctx.stroke();

    ctx.textAlign = "center";
    ctx.fillStyle = fg;
    ctx.font = "700 84px ui-monospace, SFMono-Regular, sans-serif";
    ctx.fillText(String(v.speed_kmh), 170, 258);
    ctx.fillStyle = sub;
    ctx.font = "600 16px sans-serif";
    ctx.fillText("km/h", 170, 290);

    // 挡位条
    const gears = ["P", "R", "N", "D"];
    gears.forEach((g, idx) => {
      const gx = 98 + idx * 48;
      const active = v.gear === g;
      ctx.fillStyle = active ? (g === "R" ? "#EF4444" : accent) : sub;
      ctx.font = active ? "700 24px sans-serif" : "500 18px sans-serif";
      ctx.fillText(g, gx, 366);
    });

    // ---- 右侧功率与电量 (960..1280) ----
    const pwrNorm = Math.max(-1, Math.min(1, v.power_pct / 100));
    ctx.lineWidth = 10;
    ctx.strokeStyle = dark ? "#1E293B" : "#CBD5E1";
    ctx.beginPath();
    ctx.arc(1110, 245, 118, Math.PI * 0.78, Math.PI * 2.22);
    ctx.stroke();

    ctx.strokeStyle = pwrNorm < 0 ? "#10B981" : (pwrNorm > 0.65 ? "#F59E0B" : accent);
    const midAngle = Math.PI * 1.3;
    const endAngle = midAngle + pwrNorm * Math.PI * 0.7;
    ctx.beginPath();
    ctx.arc(1110, 245, 118, Math.min(midAngle, endAngle), Math.max(midAngle, endAngle));
    ctx.stroke();

    ctx.textAlign = "center";
    ctx.fillStyle = pwrNorm < 0 ? "#10B981" : fg;
    ctx.font = "700 58px ui-monospace, SFMono-Regular, sans-serif";
    ctx.fillText(`${v.power_pct > 0 ? "+" : ""}${v.power_pct}%`, 1110, 246);
    ctx.fillStyle = sub;
    ctx.font = "600 16px monospace";
    ctx.fillText(`${v.power_kw} kW`, 1110, 280);

    // SOC 电池条
    ctx.fillStyle = dark ? "#1E293B" : "#CBD5E1";
    roundRect(ctx, 1020, 326, 180, 14, 7);
    ctx.fill();
    ctx.fillStyle = v.soc <= 20 ? "#EF4444" : "#10B981";
    roundRect(ctx, 1020, 326, Math.round(180 * v.soc / 100), 14, 7);
    ctx.fill();
    ctx.fillStyle = fg;
    ctx.font = "600 15px monospace";
    ctx.fillText(`SOC ${v.soc}% · 纯电 ${v.ev_range_km} km`, 1110, 366);
    if (v.powertrain === 1) {
      ctx.fillStyle = sub;
      ctx.font = "13px monospace";
      ctx.fillText(`燃油续航 ${v.fuel_range_km} km`, 1110, 390);
      // 原厂油量条分段映射，8 是起显门槛。
      const raw = v.fuel_bars;
      const fill = raw < 8 ? 0 : raw <= 50 ? raw / 100 : Math.min(raw, 91) / 91;
      ctx.fillStyle = dark ? "#1E293B" : "#CBD5E1";
      roundRect(ctx, 1020, 400, 180, 10, 5);
      ctx.fill();
      if (raw < 15) {
        ctx.strokeStyle = "#EF4444";
        ctx.lineWidth = 1;
        ctx.stroke();
      }
      if (fill > 0) {
        ctx.fillStyle = raw < 15 ? "#EF4444" : accent;
        roundRect(ctx, 1020, 400, 180 * fill, 10, 5);
        ctx.fill();
      }
    }

    // ---- 中央分页卡片 (320..960, 48..432) ----
    if (!overlayOnly) {
      ctx.fillStyle = cardBg;
      ctx.strokeStyle = border;
      ctx.lineWidth = 1.5;
      roundRect(ctx, 336, 62, 608, 356, 16);
      ctx.fill();
      ctx.stroke();

      drawCenterPageCard(v, dark, fg, sub, accent);
    }

    // ---- 底部信息栏 (432..480) ----
    ctx.fillStyle = dark ? "rgba(6, 10, 18, 0.78)" : "rgba(255, 255, 255, 0.78)";
    ctx.fillRect(0, 434, 1280, 46);
    ctx.font = "600 15px ui-monospace, monospace";
    ctx.fillStyle = sub;
    ctx.textAlign = "left";
    ctx.fillText(`ODO ${v.odo_km} km   TRIP ${Number(v.trip_km).toFixed(1)} km`, 28, 462);
    ctx.textAlign = "center";
    const dmMap = { E: "ECO 经济", N: "STANDARD 标准", S: "SPORT 运动" };
    ctx.fillStyle = accent;
    ctx.fillText(`${v.powertrain ? "PHEV 混动" : "EV 纯电"}  ·  ${dmMap[v.drive_mode] || v.drive_mode}`, 640, 462);
    ctx.textAlign = "right";
    ctx.fillStyle = sub;
    ctx.fillText(`PAGE ${v.cur_page} / [0,1,2,4,5]`, 1252, 462);
  }

  function drawCenterPageCard(v, dark, fg, sub, accent) {
    const pageTitle = (v.page_titles && v.page_titles[String(v.cur_page)]) || `Page ${v.cur_page}`;
    ctx.textAlign = "left";
    ctx.fillStyle = accent;
    ctx.font = "600 15px sans-serif";
    ctx.fillText(`● 仪表分页 ${v.cur_page} · ${pageTitle}`, 364, 96);

    // 顶部 5 个分页指示点
    v.page_cycle.forEach((p, idx) => {
      const dx = 852 + idx * 16;
      ctx.fillStyle = p === v.cur_page ? accent : (dark ? "#334155" : "#CBD5E1");
      ctx.beginPath();
      ctx.arc(dx, 90, p === v.cur_page ? 5 : 3.5, 0, Math.PI * 2);
      ctx.fill();
    });

    if (v.cur_page === 0) {
      // 车模俯视简图 + 门状态
      ctx.strokeStyle = accent;
      ctx.lineWidth = 2;
      roundRect(ctx, 578, 134, 124, 224, 34);
      ctx.stroke();
      ctx.fillStyle = dark ? "rgba(56,189,248,0.10)" : "rgba(2,132,199,0.08)";
      ctx.fill();

      ctx.textAlign = "center";
      ctx.fillStyle = fg;
      ctx.font = "600 18px sans-serif";
      ctx.fillText(v.lamps.hv_ready ? "READY 可行驶" : "ACC 待机", 640, 250);
      ctx.fillStyle = sub;
      ctx.font = "14px sans-serif";
      ctx.fillText(
        v.lamps.door_open ? "⚠ 检测到车门未关" : "全车门盖闭合正常",
        640,
        394
      );
    } else if (v.cur_page === 1) {
      ctx.textAlign = "center";
      ctx.fillStyle = fg;
      ctx.font = "700 38px ui-monospace, monospace";
      ctx.fillText(`${v.ev_range_km} km`, 505, 226);
      ctx.fillText(`${v.powertrain ? v.fuel_range_km : "--"} km`, 775, 226);
      ctx.fillStyle = sub;
      ctx.font = "15px sans-serif";
      ctx.fillText("纯电剩余续航", 505, 260);
      ctx.fillText("燃油剩余续航", 775, 260);
      ctx.fillText(`小计里程 ${Number(v.trip_km).toFixed(1)} km · 实时功率 ${v.power_kw} kW`, 640, 348);
    } else if (v.cur_page === 2) {
      const coords = [
        [465, 182, "左前 LF"],
        [815, 182, "右前 RF"],
        [465, 312, "左后 LR"],
        [815, 312, "右后 RR"],
      ];
      ctx.textAlign = "center";
      coords.forEach(([x, y, name], i) => {
        const warn = v.tire_alert[i] > 0 || v.tire_kpa[i] < 200;
        ctx.fillStyle = warn ? "#EF4444" : fg;
        ctx.font = "700 28px ui-monospace, monospace";
        ctx.fillText(`${v.tire_kpa[i]} kPa`, x, y);
        ctx.fillStyle = sub;
        ctx.font = "14px monospace";
        ctx.fillText(`${name} · ${v.tire_temp_c[i]}°C`, x, y + 26);
      });
    } else if (v.cur_page === 4) {
      // 车道线简图
      ctx.strokeStyle = dark ? "#38BDF8" : "#0284C7";
      ctx.lineWidth = 3;
      ctx.beginPath();
      ctx.moveTo(520, 370); ctx.lineTo(595, 150);
      ctx.moveTo(760, 370); ctx.lineTo(685, 150);
      ctx.stroke();
      ctx.textAlign = "center";
      ctx.fillStyle = fg;
      ctx.font = "600 20px sans-serif";
      ctx.fillText(v.adas_popup_id ? `ADAS 弹窗 ID: ${v.adas_popup_id}` : "智能驾驶辅助监控中", 640, 268);
      ctx.fillStyle = sub;
      ctx.font = "14px sans-serif";
      ctx.fillText("车道保持 / 巡航状态仿真视图", 640, 300);
    } else {
      ctx.textAlign = "left";
      ctx.fillStyle = fg;
      ctx.font = "16px ui-monospace, monospace";
      ctx.fillText(`车型配置 : ${v.model_name}`, 386, 174);
      ctx.fillText(`显示能力 : caps=0x000000FF (XG10 v1, bit7 截屏)`, 386, 212);
      ctx.fillText(`总里程   : ${v.odo_km} km (HEV ${v.hev_odo_km} km)`, 386, 250);
      ctx.fillText(`指示位图 : W1=${v.lamp_word1}  W2=${v.lamp_word2}`, 386, 288);
      ctx.fillText(`主题模式 : ${v.theme_dark ? "黑底夜间 (1)" : "白底白天 (0)"}`, 386, 326);
    }

    if (v.fault_popup_id > 0) {
      ctx.fillStyle = "rgba(239, 68, 68, 0.92)";
      roundRect(ctx, 430, 360, 420, 42, 8);
      ctx.fill();
      ctx.fillStyle = "#fff";
      ctx.textAlign = "center";
      ctx.font = "600 16px sans-serif";
      ctx.fillText(`⚠ 仪表弹窗告警 ID = ${v.fault_popup_id}`, 640, 387);
    }
  }

  function drawHudCutout(bmp, x, y, w, h, thr) {
    if (hudCanvas.width !== w || hudCanvas.height !== h) {
      hudCanvas.width = w;
      hudCanvas.height = h;
    }
    hudCtx.clearRect(0, 0, w, h);
    hudCtx.drawImage(bmp, 0, 0, w, h);
    const imgData = hudCtx.getImageData(0, 0, w, h);
    const d = imgData.data;
    const t = Math.max(1, Math.min(255, thr));
    const soft = t + 24;
    for (let i = 0; i < d.length; i += 4) {
      const m = Math.max(d[i], d[i + 1], d[i + 2]);
      if (m <= t) {
        d[i + 3] = 0;
      } else if (m < soft) {
        d[i + 3] = Math.round(((m - t) / 24) * 255);
      }
    }
    hudCtx.putImageData(imgData, 0, 0);
    ctx.drawImage(hudCanvas, x, y, w, h);
  }

  function drawGuides(sim) {
    // 推荐居中安全区 (320, 48, 640x384)
    ctx.save();
    ctx.strokeStyle = "rgba(56, 189, 248, 0.45)";
    ctx.lineWidth = 1.5;
    ctx.setLineDash([6, 4]);
    ctx.strokeRect(320.5, 48.5, 640, 384);
    ctx.fillStyle = "rgba(56, 189, 248, 0.85)";
    ctx.font = "11px monospace";
    ctx.textAlign = "left";
    ctx.fillText("推荐居中 PiP 安全区 (320,48) 640×384", 326, 44);

    if (sim.video_showing && state.videoMeta) {
      const m = state.videoMeta;
      ctx.strokeStyle = "#22C55E";
      ctx.setLineDash([]);
      ctx.lineWidth = 2;
      ctx.strokeRect(m.x + 1, m.y + 1, m.w - 2, m.h - 2);
      ctx.fillStyle = "rgba(16, 185, 129, 0.9)";
      ctx.fillRect(m.x, Math.max(0, m.y - 18), 196, 18);
      ctx.fillStyle = "#04120c";
      ctx.font = "bold 11px monospace";
      ctx.fillText(`VIDEO (${m.x},${m.y}) ${m.w}x${m.h}`, m.x + 6, Math.max(13, m.y - 5));
    }
    ctx.restore();
  }

  function roundRect(c, x, y, w, h, r) {
    c.beginPath();
    c.moveTo(x + r, y);
    c.arcTo(x + w, y, x + w, y + h, r);
    c.arcTo(x + w, y + h, x, y + h, r);
    c.arcTo(x, y + h, x, y, r);
    c.arcTo(x, y, x + w, y, r);
    c.closePath();
  }

  // ==================== 控件事件绑定 ====================

  document.getElementById("btn-power-on").onclick = () => {
    const bootSec = Number(document.getElementById("inp-boot-sec").value || 3.0);
    postAction({ action: "power_on", boot_anim_sec: bootSec });
  };
  document.getElementById("btn-power-off").onclick = () => postAction({ action: "power_off" });
  document.getElementById("btn-net-glitch").onclick = () => postAction({ action: "net_glitch" });
  document.getElementById("btn-page-prev").onclick = () => postAction({ action: "page_prev" });
  document.getElementById("btn-page-next").onclick = () => postAction({ action: "page_next" });
  document.getElementById("btn-gesture-burst").onclick = () => postAction({ action: "gesture_burst" });

  document.getElementById("btn-theme-dark").onclick = () =>
    postAction({ action: "update_vehicle", fields: { theme_dark: 1 } });
  document.getElementById("btn-theme-light").onclick = () =>
    postAction({ action: "update_vehicle", fields: { theme_dark: 0 } });

  document.getElementById("chk-guides").onchange = (e) => { state.showGuides = e.target.checked; };
  document.getElementById("chk-strict-hw").onchange = (e) =>
    postAction({ action: "update_vehicle", fields: { strict_hw: e.target.checked } });
  document.getElementById("chk-use-skin").onchange = (e) => { state.useCustomSkin = e.target.checked; };
  document.getElementById("chk-skin-overlay").onchange = (e) => { state.skinOverlay = e.target.checked; };

  function bindSkinUpload(inputId, themeKey) {
    document.getElementById(inputId).onchange = (e) => {
      const file = e.target.files?.[0];
      if (!file) return;
      const reader = new FileReader();
      reader.onload = () => {
        loadSkinImage(themeKey, reader.result, file.name);
        state.useCustomSkin = true;
        document.getElementById("chk-use-skin").checked = true;
      };
      reader.readAsDataURL(file);
    };
  }
  bindSkinUpload("file-skin-dark", "dark");
  bindSkinUpload("file-skin-light", "light");

  ["inp-host", "inp-p10", "inp-p11"].forEach((id) => {
    document.getElementById(id).oninput = () => { state.targetDirty = true; };
  });
  document.getElementById("btn-apply-target").onclick = () => {
    state.targetDirty = false;
    postAction({
      action: "set_target",
      host: document.getElementById("inp-host").value.trim() || "127.0.0.1",
      port_10010: Number(document.getElementById("inp-p10").value || 10010),
      port_10011: Number(document.getElementById("inp-p11").value || 10011),
    });
  };
  document.getElementById("inp-boot-sec").onchange = (e) =>
    postAction({ action: "update_vehicle", fields: { boot_anim_sec: Number(e.target.value) } });
  document.getElementById("inp-splash-sec").onchange = (e) =>
    postAction({ action: "update_vehicle", fields: { splash_sec: Number(e.target.value) } });

  document.getElementById("btn-copy-adb").onclick = async () => {
    const cmd = "adb forward tcp:10010 tcp:10010 && adb forward tcp:10011 tcp:10011";
    try {
      await navigator.clipboard.writeText(cmd);
      appendLog({ ts: new Date().toTimeString().slice(0, 8), level: "ok", msg: `已复制: ${cmd}` });
    } catch (_) {}
  };

  document.querySelectorAll("[data-preset]").forEach((btn) => {
    btn.onclick = () => postAction({ action: "preset", preset: btn.dataset.preset });
  });
  document.getElementById("btn-auto-drive").onclick = () => {
    const cur = Boolean(state.sim?.auto_drive);
    postAction({ action: "update_vehicle", fields: { auto_drive: !cur } });
  };

  function bindSeg(id, field, asInt = false) {
    document.querySelectorAll(`#${id} button`).forEach((btn) => {
      btn.onclick = () => {
        const val = asInt ? Number(btn.dataset.val) : btn.dataset.val;
        postAction({ action: "update_vehicle", fields: { [field]: val } });
      };
    });
  }
  bindSeg("seg-gear", "gear");
  bindSeg("seg-mode", "drive_mode");
  bindSeg("seg-pt", "powertrain", true);

  document.getElementById("rng-speed").oninput = (e) => {
    const v = Number(e.target.value);
    document.getElementById("val-speed").textContent = v;
    postAction({ action: "update_vehicle", fields: { speed_kmh: v } });
  };
  document.getElementById("rng-power").oninput = (e) => {
    const pct = Number(e.target.value);
    const kw = Math.round(pct * 1.1);
    document.getElementById("val-power").textContent = pct;
    document.getElementById("val-power-kw").textContent = kw;
    postAction({ action: "update_vehicle", fields: { power_pct: pct, power_kw: kw } });
  };
  document.getElementById("rng-soc").oninput = (e) => {
    const v = Number(e.target.value);
    document.getElementById("val-soc").textContent = v;
    postAction({ action: "update_vehicle", fields: { soc: v } });
  };
  document.getElementById("rng-ev-range").oninput = (e) => {
    const v = Number(e.target.value);
    document.getElementById("val-ev-range").textContent = v;
    postAction({ action: "update_vehicle", fields: { ev_range_km: v } });
  };

  document.getElementById("rng-fuel-level").oninput = (e) => {
    const v = Number(e.target.value);
    document.getElementById("val-fuel-level").textContent = v;
    postAction({ action: "update_vehicle", fields: { fuel_bars: v } });
  };

  document.querySelectorAll(".tire-inp").forEach((el) => {
    el.onchange = () => {
      const arr = Array.from(document.querySelectorAll(".tire-inp")).map((x) => Number(x.value || 240));
      postAction({ action: "update_vehicle", fields: { tire_kpa: arr } });
    };
  });
  document.getElementById("inp-fault-pop").onchange = (e) =>
    postAction({ action: "update_vehicle", fields: { fault_popup_id: Number(e.target.value || 0) } });
  document.getElementById("inp-adas-pop").onchange = (e) =>
    postAction({ action: "update_vehicle", fields: { adas_popup_id: Number(e.target.value || 0) } });

  document.getElementById("btn-clear-log").onclick = () => {
    document.getElementById("log-box").innerHTML = "";
  };

  // 键盘左右键直接模拟方向盘分页按键
  window.addEventListener("keydown", (e) => {
    const tag = document.activeElement?.tagName;
    if (tag === "INPUT" || tag === "TEXTAREA") return;
    if (e.key === "ArrowLeft") {
      e.preventDefault();
      postAction({ action: "page_prev" });
    } else if (e.key === "ArrowRight") {
      e.preventDefault();
      postAction({ action: "page_next" });
    }
  });

  connectWS();
  requestAnimationFrame(drawFrame);
})();
