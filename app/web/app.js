"use strict";

let TOKEN = "";
let STATUS = null;
let active = { t2i: null, edit: null };
let historyItems = { t2i: [], edit: [] };
let activeMeta = { t2i: null, edit: null };
let vaultThumbs = new Map();
let refs = [];
let pollTimer = null;
let samplingStart = { t2i: 0, edit: 0 };
let maskHistory = [];
let maskDrawing = false;
let maskEraseMode = false;

const $ = (id) => document.getElementById(id);
const t = (k, v) => window.I18N.t(k, v);
const fmtGB = (n) => (n / 1024 ** 3).toFixed(2) + " GB";
const fmtMB = (n) => (n / 1024 ** 2).toFixed(1) + " MB";

async function api(path, opts = {}) {
  const headers = Object.assign({ "X-Session-Token": TOKEN }, opts.headers || {});
  if (opts.body) headers["Content-Type"] = "application/json";
  const res = await fetch(path, Object.assign({}, opts, { headers, cache: "no-store" }));
  const data = await res.json();
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

function toast(msg, isError = false) {
  const el = $("toast");
  el.textContent = msg;
  el.style.borderColor = isError ? "#6b2b2b" : "#24583f";
  el.classList.remove("hidden");
  clearTimeout(toast._t);
  toast._t = setTimeout(() => el.classList.add("hidden"), 4500);
}

function imgSrc(b64) { return b64 ? `data:image/png;base64,${b64}` : ""; }

function showProgress(kind, on) {
  $(`${kind}Progress`).classList.toggle("hidden", !on);
  $(`${kind}Cancel`).classList.toggle("hidden", !on);
}

function setStage(kind, p, prefix = "") {
  const st = p.stage || t("result.waiting");
  const detail = p.detail ? ` · ${p.detail}` : "";
  const step = p.completed != null && p.total ? ` (${p.completed}/${p.total} ${p.unit || ""})` : "";
  if (p.stage === "sampling" && !samplingStart[kind]) {
    samplingStart[kind] = performance.now();
  }
  let etaStr = "";
  if (p.stage === "sampling" && samplingStart[kind]) {
    const elapsedMs = performance.now() - samplingStart[kind];
    const elapsedSec = Math.round(elapsedMs / 1000);
    if (p.completed > 0 && p.total > 0 && p.completed < p.total && elapsedMs > 500) {
      const etaSec = Math.max(1, Math.round((elapsedMs / p.completed) * (p.total - p.completed) / 1000));
      etaStr = ` · ${t("result.eta", { elapsed: elapsedSec, eta: etaSec })}`;
    } else if (elapsedSec > 0) {
      etaStr = ` · ${t("result.elapsed", { elapsed: elapsedSec })}`;
    }
  }
  $(`${kind}Stage`).textContent = `${prefix}${st}${detail}${step}${etaStr}`;
  const pct = p.completed != null && p.total ? Math.min(100, Math.round((p.completed / p.total) * 100)) : 0;
  $(`${kind}Bar`).style.width = pct + "%";
}

function refreshEmptyPlaceholders() {
  for (const kind of ["t2i", "edit"]) {
    const canvas = $(`${kind}Canvas`);
    if (!canvas._b64 && !active[kind]) {
      canvas.innerHTML = `<p class="placeholder">${t(kind === "t2i" ? "t2i.placeholder" : "edit.placeholder")}</p>`;
    }
  }
}

function clearResult(kind) {
  const canvas = $(`${kind}Canvas`);
  canvas.innerHTML = `<p class="placeholder">${t(kind === "t2i" ? "t2i.placeholder" : "edit.placeholder")}</p>`;
  canvas._b64 = null;
  activeMeta[kind] = null;
  $(`${kind}Meta`).textContent = "";
  $(`${kind}ContinueEdit`).classList.add("hidden");
  $(`${kind}ReuseSeed`).classList.add("hidden");
  $(`${kind}Download`).classList.add("hidden");
  $(`${kind}Clear`).classList.add("hidden");
  $(`${kind}VaultBox`).classList.add("hidden");
  $(`${kind}DiskBox`).classList.add("hidden");
  showProgress(kind, false);
  active[kind] = null;
}

function renderHistory(kind) {
  const strip = $(`${kind}History`);
  const list = historyItems[kind];
  if (!list.length) {
    strip.classList.add("hidden");
    strip.innerHTML = "";
    return;
  }
  strip.classList.remove("hidden");
  strip.innerHTML = "";
  list.forEach((item) => {
    const btn = document.createElement("button");
    btn.className = "history-thumb" + (activeMeta[kind]?.id === item.id ? " active" : "");
    btn.title = `${item.w}×${item.h} · Seed: ${item.seed}`;
    const im = document.createElement("img");
    im.src = imgSrc(item.b64);
    btn.appendChild(im);
    btn.onclick = () => attachImage(kind, item.b64, item.elapsed, item, false);
    strip.appendChild(btn);
  });
}

function attachImage(kind, b64, elapsed, meta = null, pushHistory = true) {
  const canvas = $(`${kind}Canvas`);
  canvas.innerHTML = "";
  const img = document.createElement("img");
  img.src = imgSrc(b64);
  img.alt = t("result.alt");
  canvas.appendChild(img);
  canvas._b64 = b64;
  const info = meta || { id: String(Date.now()), b64, elapsed, w: "?", h: "?", seed: "-" };
  if (pushHistory && b64) {
    historyItems[kind].unshift(info);
    if (historyItems[kind].length > 6) historyItems[kind].length = 6;
  }
  activeMeta[kind] = info;
  $(`${kind}ContinueEdit`).classList.remove("hidden");
  $(`${kind}Download`).classList.remove("hidden");
  $(`${kind}Clear`).classList.remove("hidden");
  $(`${kind}VaultBox`).classList.remove("hidden");
  if (typeof info.seed === "number" && info.seed >= 0) {
    $(`${kind}ReuseSeed`).classList.remove("hidden");
  } else {
    $(`${kind}ReuseSeed`).classList.add("hidden");
  }
  const elapsedTxt = elapsed ? (elapsed / 1000).toFixed(1) + " s" : t("result.completed");
  $(`${kind}Meta`).textContent = t("result.meta_ram", {
    elapsed: elapsedTxt, w: info.w, h: info.h, seed: info.seed,
  });
  renderHistory(kind);
}

function parseSize(val) {
  const parts = String(val || "512x512").split("x");
  const w = Number(parts[0]) || 512;
  const h = Number(parts[1] || parts[0]) || w;
  return [w, h];
}

async function run(kind, body) {
  if (active[kind]) return;
  const btn = $(`${kind}Run`);
  btn.disabled = true;
  samplingStart[kind] = 0;
  const resolvedSeed = body.seed < 0 ? Math.floor(Math.random() * 2147483646) + 1 : body.seed;
  const reqBody = Object.assign({}, body, { seed: resolvedSeed });
  clearResult(kind);
  showProgress(kind, true);
  $(`${kind}Stage`).textContent = t("result.checking_models");
  try {
    const resp = await api("/api/generate", { method: "POST", body: JSON.stringify(reqBody) });
    active[kind] = resp.id;
    const t0 = performance.now();
    while (active[kind]) {
      await new Promise((r) => setTimeout(r, 380));
      const job = await api(`/api/jobs/${resp.id}`);
      setStage(kind, job.progress || {});
      if (job.preview && job.status === "generating") {
        const canvas = $(`${kind}Canvas`);
        if (!canvas.querySelector("img")) {
          canvas.innerHTML = "";
          const im = document.createElement("img");
          im.className = "preview";
          canvas.appendChild(im);
        }
        canvas.querySelector("img").src = imgSrc(job.preview);
      }
      if (["completed", "failed", "cancelled"].includes(job.status)) {
        active[kind] = null;
        showProgress(kind, false);
        if (job.status === "completed" && job.image) {
          attachImage(kind, job.image, performance.now() - t0, {
            id: resp.id, b64: job.image, elapsed: performance.now() - t0,
            w: reqBody.width, h: reqBody.height, seed: resolvedSeed,
          }, true);
        } else {
          toast(job.error || t("result.gen_status", { status: job.status }), job.status !== "cancelled");
          clearResult(kind);
        }
        refreshStatus();
      }
    }
  } catch (e) {
    active[kind] = null;
    showProgress(kind, false);
    toast(e.message, true);
    refreshStatus();
  } finally {
    btn.disabled = false;
  }
}

async function cancelJob(kind) {
  const id = active[kind];
  if (!id) return;
  try { await api(`/api/jobs/${id}/cancel`, { method: "POST", body: "{}" }); }
  catch (e) { toast(e.message, true); }
}

function downloadImage(kind) {
  const b64 = $(`${kind}Canvas`)._b64;
  if (!b64) return;
  const a = document.createElement("a");
  a.href = imgSrc(b64);
  a.download = `qwen21_${kind}_${Date.now()}.png`;
  a.click();
  toast(t("toast.download_saved"));
}

async function saveToVault(kind) {
  const b64 = $(`${kind}Canvas`)._b64;
  if (!b64) return;
  try {
    const ttl = Number($(`${kind}Ttl`).value || 0);
    await api("/api/vault", { method: "POST", body: JSON.stringify({ image: b64, ttl_seconds: ttl }) });
    toast(t("toast.vault_saved"));
    refreshStatus();
  } catch (e) { toast(e.message, true); }
}

function readFileAsDataURL(file) {
  return new Promise((resolve, reject) => {
    const fr = new FileReader();
    fr.onerror = reject;
    fr.onload = () => {
      const rawUrl = fr.result;
      const img = new Image();
      img.onerror = () => resolve(rawUrl);
      img.onload = () => {
        const maxDim = 1536;
        const w = img.naturalWidth || img.width;
        const h = img.naturalHeight || img.height;
        const needsResize = w > maxDim || h > maxDim || (file.size && file.size > 1.5 * 1024 * 1024);
        if (!needsResize) {
          resolve(rawUrl);
          return;
        }
        const scale = Math.min(1, maxDim / Math.max(w, h));
        const nw = Math.max(32, Math.round(w * scale));
        const nh = Math.max(32, Math.round(h * scale));
        const c = document.createElement("canvas");
        c.width = nw;
        c.height = nh;
        const ctx = c.getContext("2d");
        ctx.drawImage(img, 0, 0, nw, nh);
        // Preserve PNG alpha if input is PNG/WebP, otherwise compact JPEG 0.92
        const isAlpha = /image\/(png|webp)/i.test(file.type || "");
        const out = isAlpha ? c.toDataURL("image/png") : c.toDataURL("image/jpeg", 0.92);
        // If PNG is still huge (> 2.5 MB base64), fall back to JPEG 0.92 unless RGBA mode is checked
        if (out.length > 3_400_000 && !($("editRgba") && $("editRgba").checked)) {
          resolve(c.toDataURL("image/jpeg", 0.92));
        } else {
          resolve(out);
        }
      };
      img.src = rawUrl;
    };
    fr.readAsDataURL(file);
  });
}

function renderThumbs() {
  const box = $("thumbs");
  box.innerHTML = "";
  refs.forEach((r, i) => {
    const d = document.createElement("div");
    d.className = "thumb";
    const im = document.createElement("img");
    im.src = r.data;
    const b = document.createElement("button");
    b.textContent = "×";
    b.title = t("toast.remove_thumb");
    b.onclick = () => { refs.splice(i, 1); renderThumbs(); };
    d.append(im, b);
    box.appendChild(d);
  });
  syncMaskPanel();
}

function syncMaskPanel() {
  const panel = $("maskPanel");
  if (!refs.length) {
    panel.classList.add("hidden");
    $("maskEnable").checked = false;
    $("maskControls").classList.add("hidden");
    $("maskBaseImg").removeAttribute("src");
    clearMaskCanvas();
    return;
  }
  panel.classList.remove("hidden");
  const img = $("maskBaseImg");
  if (img.src !== refs[0].data) {
    img.src = refs[0].data;
    img.onload = () => {
      const c = $("maskCanvas");
      c.width = img.naturalWidth || 512;
      c.height = img.naturalHeight || 512;
      clearMaskCanvas();
    };
  }
}

function clearMaskCanvas() {
  const c = $("maskCanvas");
  const ctx = c.getContext("2d");
  ctx.clearRect(0, 0, c.width, c.height);
  maskHistory = [];
}

function exportMaskDataUrl() {
  const c = $("maskCanvas");
  const out = document.createElement("canvas");
  out.width = c.width;
  out.height = c.height;
  const octx = out.getContext("2d");
  octx.fillStyle = "#000";
  octx.fillRect(0, 0, out.width, out.height);
  const src = c.getContext("2d").getImageData(0, 0, c.width, c.height);
  const dst = octx.getImageData(0, 0, out.width, out.height);
  for (let i = 0; i < src.data.length; i += 4) {
    const v = src.data[i + 3] > 20 ? 255 : 0;
    dst.data[i] = v;
    dst.data[i + 1] = v;
    dst.data[i + 2] = v;
    dst.data[i + 3] = 255;
  }
  octx.putImageData(dst, 0, 0);
  return out.toDataURL("image/png");
}

async function addFiles(files) {
  for (const f of Array.from(files)) {
    if (refs.length >= 3) { toast(t("toast.max_refs"), true); break; }
    if (!["image/png", "image/webp", "image/jpeg"].includes(f.type)) {
      toast(t("toast.unsupported_format", { name: f.name }), true);
      continue;
    }
    refs.push({ data: await readFileAsDataURL(f), name: f.name });
  }
  renderThumbs();
}

function syncVariant(sel, cfgId) {
  $(cfgId).value = sel.value === "turbo" ? "1.0" : "6.0";
}

async function saveToDisk(kind) {
  const b64 = $(`${kind}Canvas`)._b64;
  if (!b64) return;
  const box = $(`${kind}DiskBox`);
  box.classList.toggle("hidden");
  if (!box.classList.contains("hidden")) {
    $(`${kind}DiskDir`).value = STATUS?.settings?.output_dir || "";
    $(`${kind}DiskName`).value = `qwen21_${kind}_${Date.now()}.png`;
  }
}

async function confirmDiskSave(kind) {
  const b64 = $(`${kind}Canvas`)._b64;
  if (!b64) return;
  try {
    const r = await api("/api/save-disk", {
      method: "POST",
      body: JSON.stringify({
        image: b64,
        directory: $(`${kind}DiskDir`).value,
        filename: $(`${kind}DiskName`).value,
      }),
    });
    $(`${kind}DiskBox`).classList.add("hidden");
    toast(t("toast.disk_saved", { path: r.path }));
    refreshStatus();
  } catch (e) { toast(e.message, true); }
}

function wipeClientMemory() {
  refs = [];
  historyItems = { t2i: [], edit: [] };
  vaultThumbs.clear();
  maskHistory = [];
  renderThumbs();
  clearResult("t2i");
  clearResult("edit");
  renderHistory("t2i");
  renderHistory("edit");
  clearMaskCanvas();
  $("maskBaseImg")?.removeAttribute("src");
  document.querySelectorAll("#vaultList img, #vaultModal img").forEach((im) => im.removeAttribute("src"));
  if ($("t2iPrompt")) $("t2iPrompt").value = "";
  if ($("t2iNeg")) $("t2iNeg").value = "";
  if ($("editPrompt")) $("editPrompt").value = "";
}

async function panicWipe() {
  const shredVault = !!$("panicShredVault")?.checked;
  const msg = shredVault ? t("confirm.panic_vault") : t("confirm.panic_ram");
  if (!confirm(msg)) return;

  // Immediately obscure screen & clear client DOM before waiting for C++ engine restart
  wipeClientMemory();
  const overlay = $("wipeOverlay");
  const titleEl = $("wipeTitle");
  const timerEl = $("wipeTimer");
  if (titleEl) titleEl.textContent = t(shredVault ? "wipe.title_vault" : "wipe.title_ram");
  if (timerEl) timerEl.textContent = "0.0 s";
  if (overlay) overlay.classList.remove("hidden");
  const p1 = $("panicBtn");
  const p2 = $("panicBtn2");
  if (p1) p1.disabled = true;
  if (p2) p2.disabled = true;
  const t0 = performance.now();
  const tick = setInterval(() => {
    if (timerEl) timerEl.textContent = ((performance.now() - t0) / 1000).toFixed(1) + " s";
  }, 100);

  try {
    const r = await api("/api/panic-wipe", { method: "POST", body: JSON.stringify({ shred_vault: shredVault }) });
    TOKEN = r.token;
    wipeClientMemory();
    toast(shredVault
      ? t("toast.panic_done_vault", { count: r.vault_shredded })
      : t("toast.panic_done_ram"));
    refreshStatus();
  } catch (e) {
    toast(e.message, true);
  } finally {
    clearInterval(tick);
    if (overlay) overlay.classList.add("hidden");
    if (p1) p1.disabled = false;
    if (p2) p2.disabled = false;
  }
}

window.addEventListener("pagehide", wipeClientMemory);
window.addEventListener("beforeunload", wipeClientMemory);

function renderStatus(s) {
  const h = s.hardware;
  $("profileBadge").textContent = `${h.recommended_profile} · ${h.recommended_backend}`;
  $("hwInfo").innerHTML = [
    [t("hw.os"), h.os],
    [t("hw.cpu"), t("hw.threads", { count: h.cpu_count })],
    [t("hw.ram"), t("hw.ram_free", { total: h.ram_total_gb, avail: h.ram_available_gb })],
    [t("hw.disk_free"), `${h.disk_free_gb} GB`],
    [t("hw.vulkan"), h.has_vulkan ? t("hw.available") : t("hw.unavailable")],
    [t("hw.gpu"), h.gpus.map((g) => `${g.name} (${g.driver_version})`).join(" · ") || "—"],
    [t("hw.recommended_profile"), h.recommended_profile],
    [t("hw.pipeline"), t("hw.pipeline_val", { res: h.recommended_resolution, steps: h.recommended_steps })],
    [t("hw.airgap"), s.airgap ? t("hw.airgap_on") : t("hw.airgap_off")],
    [t("hw.core_cpp"), s.backend],
    [t("hw.isolation"), `${s.isolation.method} — ${s.isolation.note}`],
    [t("hw.notes"), h.notes.join(" ") || "—"],
  ].map(([k, v]) => `<div class="k">${k}</div><div>${v}</div>`).join("");

  const tasks = Object.fromEntries((s.downloads || []).map((t) => [t.id, t]));
  $("licenseAccepted").checked = !!s.settings.license_accepted;
  $("autoDownload").checked = !!s.settings.auto_download;
  $("setBackend").value = s.settings.backend;
  $("setIsolation").value = s.settings.isolation;
  $("setDecoder").value = s.settings.decoder;
  $("setSequential").checked = !!s.settings.sequential_mode;
  $("setLora").checked = !!s.settings.lora;
  $("setOutputDir").value = s.settings.output_dir || "";
  $("isolationNote").textContent = s.isolation.note || "";

  function renderModelRow(m) {
    const tk = tasks[m.id];
    const statusTxt = m.present
      ? (m.sha256_ok ? t("models.verified") : t("models.checksum"))
      : t("models.missing");
    let dl = "";
    if (tk && ["downloading", "queued", "paused", "verifying"].includes(tk.state)) {
      const pct = tk.total ? Math.round((tk.done / tk.total) * 100) : 0;
      const speed = tk.speed > 0 ? ` · ${fmtMB(tk.speed)}/s` : "";
      dl = `<div class="dl-row"><div class="bar"><div class="fill" style="width:${pct}%"></div></div>
            <div class="sub">${tk.state} · ${pct}%${speed}</div>
            <div class="dl-actions">
              ${tk.state === "paused" ? `<button class="btn" data-dl="resume" data-id="${m.id}">${t("models.resume")}</button>` : ""}
              ${tk.state === "downloading" || tk.state === "queued" ? `<button class="btn" data-dl="pause" data-id="${m.id}">${t("models.pause")}</button>` : ""}
              <button class="btn ghost" data-dl="cancel" data-id="${m.id}">${t("models.cancel")}</button>
            </div></div>`;
    } else if (!m.present) {
      dl = `<div class="dl-actions"><button class="btn" data-dl="start" data-id="${m.id}">${t("models.download_btn", { size: fmtGB(m.size) })}</button></div>`;
    } else {
      dl = `<div class="dl-actions">
        ${!m.sha256_ok ? `<button class="btn" data-dl="start" data-id="${m.id}">${t("models.download_btn", { size: fmtGB(m.size) })}</button>` : ""}
        <button class="btn danger" data-del-model="${m.id}" data-label="${m.label}">${t("models.delete")}</button>
      </div>`;
    }
    const layout = m.gguf ? `<div class="sub">${t("models.layout_info", { layout: m.gguf.layout, prefix: m.gguf.prefix, adapter: m.gguf.adapter })}</div>` : "";
    return `<div class="model-row">
      <div class="top"><span>${m.label} ${m.required ? '<span class="warn">*</span>' : ""}</span>
        <span class="${m.present && m.sha256_ok ? "ok" : "warn"}">${statusTxt}</span></div>
      <div class="sub">${m.filename} · ${fmtGB(m.size)} · ${m.category} · ${m.license}</div>
      <div class="sub">SHA-256 ${m.sha256}</div>
      ${layout}${dl}
    </div>`;
  }

  const turboModels = s.models.filter((m) => (m.group || "turbo") === "turbo");
  const standardModels = s.models.filter((m) => m.group === "standard");
  const turboMissing = turboModels.filter((m) => m.required && !(m.present && m.sha256_ok)).length;
  const standardMissing = standardModels.filter((m) => m.id === "dit_standard" && !(m.present && m.sha256_ok)).length;

  $("modelList").innerHTML = `
    <div class="model-section model-section-primary">
      <div class="section-head">
        <div>
          <h3>${t("models.section_turbo_title")}</h3>
          <p class="license">${t("models.section_turbo_desc")}</p>
        </div>
        <span class="badge ${turboMissing === 0 ? "ok" : "warn"}">${turboMissing === 0 ? t("models.section_ready") : t("models.section_missing", { count: turboMissing })}</span>
      </div>
      ${turboMissing > 0 ? `<div class="dl-actions" style="margin-bottom:10px"><button class="btn primary" style="width:auto" data-pack="start_turbo">${t("models.download_turbo")}</button></div>` : ""}
      <div class="models">${turboModels.map(renderModelRow).join("")}</div>
    </div>
    <div class="model-section">
      <div class="section-head">
        <div>
          <h3>${t("models.section_standard_title")}</h3>
          <p class="license">${t("models.section_standard_desc")}</p>
        </div>
        <span class="badge ${standardMissing === 0 ? "ok" : ""}">${standardMissing === 0 ? t("models.section_ready") : t("models.section_optional")}</span>
      </div>
      ${standardMissing > 0 ? `<div class="dl-actions" style="margin-bottom:10px"><button class="btn" style="width:auto" data-pack="start_standard">${t("models.download_standard")}</button></div>` : ""}
      <div class="models">${standardModels.map(renderModelRow).join("")}</div>
    </div>
  `;

  document.querySelectorAll("[data-pack]").forEach((b) => {
    b.onclick = async () => {
      try {
        await api("/api/downloads", { method: "POST", body: JSON.stringify({ action: b.dataset.pack }) });
        toast(t("toast.downloads_started"));
        refreshStatus();
      } catch (e) { toast(e.message, true); }
    };
  });

  document.querySelectorAll("[data-dl]").forEach((b) => {
    b.onclick = async () => {
      try {
        await api("/api/downloads", { method: "POST", body: JSON.stringify({ id: b.dataset.id, action: b.dataset.dl }) });
        refreshStatus();
      } catch (e) { toast(e.message, true); }
    };
  });

  document.querySelectorAll("[data-del-model]").forEach((b) => {
    b.onclick = async () => {
      if (!confirm(t("confirm.delete_model", { label: b.dataset.label }))) return;
      try {
        await api(`/api/models/${encodeURIComponent(b.dataset.delModel)}`, { method: "DELETE" });
        toast(t("toast.model_deleted", { label: b.dataset.label }));
        refreshStatus();
      } catch (e) { toast(e.message, true); }
    };
  });

  const entries = s.vault || [];
  $("vaultList").innerHTML = entries.length ? entries.map((e) => {
    const th = vaultThumbs.get(e.id);
    const thumbHtml = th ? `<img class="vault-thumb" data-vault-open="${e.id}" src="${imgSrc(th)}" alt="${e.id.slice(0, 8)}">` : "";
    return `
    <div class="model-row vault-item">
      ${thumbHtml}
      <div class="vault-info">
        <div class="top"><span>${e.id.slice(0, 12)}…</span><span>${fmtMB(e.size)}</span></div>
        <div class="sub">${t("privacy.vault_created", { date: new Date(e.created_at * 1000).toLocaleString() })}${e.expires_at ? t("privacy.vault_autodestruct", { time: new Date(e.expires_at * 1000).toLocaleTimeString() }) : ""}</div>
        <div class="dl-actions">
          <button class="btn" data-vault-open="${e.id}">${t("privacy.vault_open")}</button>
          <button class="btn danger" data-vault-shred="${e.id}">${t("privacy.vault_shred")}</button>
        </div>
      </div>
    </div>`;
  }).join("") : `<p class='license'>${t("privacy.vault_empty")}</p>`;

  entries.forEach((e) => {
    if (e.has_thumb && !vaultThumbs.has(e.id)) {
      api(`/api/vault/${e.id}/thumb`).then((r) => {
        if (r && r.thumb) {
          vaultThumbs.set(e.id, r.thumb);
          if (STATUS) renderStatus(STATUS);
        }
      }).catch(() => {});
    }
  });

  document.querySelectorAll("[data-vault-open]").forEach((b) => {
    b.onclick = async () => {
      try {
        const r = await api("/api/vault/" + b.dataset.vaultOpen);
        attachImage("t2i", r.image, 0);
        toast(t("toast.vault_opened"));
      } catch (e) { toast(e.message, true); }
    };
  });
  document.querySelectorAll("[data-vault-shred]").forEach((b) => {
    b.onclick = async () => {
      try {
        await api("/api/vault/" + b.dataset.vaultShred, { method: "DELETE" });
        toast(t("toast.vault_shredded"));
        refreshStatus();
      } catch (e) { toast(e.message, true); }
    };
  });

  const saved = s.saved_files || [];
  $("savedList").innerHTML = saved.length ? saved.map((f) => `
    <div class="model-row">
      <div class="top"><span>${f.name}</span><span>${fmtMB(f.size)}</span></div>
      <div class="sub">${f.path} · ${new Date(f.created_at * 1000).toLocaleString()}</div>
      <div class="dl-actions"><button class="btn danger" data-disk-del="${f.name}">${t("privacy.delete_file")}</button></div>
    </div>`).join("") : `<p class='license'>${t("privacy.saved_empty")}</p>`;

  document.querySelectorAll("[data-disk-del]").forEach((b) => {
    b.onclick = async () => {
      try {
        await api("/api/saved-files/" + b.dataset.diskDel, { method: "DELETE" });
        toast(t("toast.file_deleted"));
        refreshStatus();
      } catch (e) { toast(e.message, true); }
    };
  });
}

async function refreshStatus() {
  try {
    STATUS = await api("/api/status");
    renderStatus(STATUS);
    const busy = (STATUS.downloads || []).some((tk) => ["downloading", "queued", "verifying"].includes(tk.state));
    if (busy && !pollTimer) pollTimer = setInterval(refreshStatus, 1000);
    if (!busy && pollTimer) { clearInterval(pollTimer); pollTimer = null; }
  } catch (e) { toast(e.message, true); }
}

async function updateSetting(payload) {
  try {
    await api("/api/settings", { method: "POST", body: JSON.stringify(payload) });
    await refreshStatus();
  } catch (e) { toast(e.message, true); }
}

function switchTab(tabName) {
  document.querySelectorAll(".tab").forEach((x) => {
    x.classList.toggle("active", x.dataset.tab === tabName);
  });
  document.querySelectorAll(".panel").forEach((x) => {
    x.classList.toggle("active", x.id === `tab-${tabName}`);
  });
}

function sendResultToEditor(kind) {
  const b64 = $(`${kind}Canvas`)?._b64;
  if (!b64) return;
  const info = activeMeta[kind];
  refs = [{ data: imgSrc(b64), name: `${kind}_result.png` }];
  $("maskEnable").checked = false;
  $("maskControls").classList.add("hidden");
  clearMaskCanvas();
  renderThumbs();
  if (info && info.w && info.h) {
    const sizeVal = `${info.w}x${info.h}`;
    const sel = $("editSize");
    if (sel && Array.from(sel.options).some((o) => o.value === sizeVal)) {
      sel.value = sizeVal;
    }
  }
  if (kind !== "edit") {
    switchTab("edit");
  }
  const promptEl = $("editPrompt");
  if (promptEl) {
    promptEl.focus();
    promptEl.select();
    promptEl.scrollIntoView({ behavior: "smooth", block: "center" });
  }
  toast(t(kind === "edit" ? "toast.continue_editing" : "toast.sent_to_editor"));
}

function wire() {
  document.querySelectorAll(".tab").forEach((tab) => {
    tab.onclick = () => {
      switchTab(tab.dataset.tab);
      refreshStatus();
    };
  });

  $("langSelect").onchange = async (e) => {
    await window.I18N.setLanguage(e.target.value);
    refreshEmptyPlaceholders();
    if (STATUS) renderStatus(STATUS);
    await updateSetting({ language: window.I18N.lang });
  };

  $("t2iVariant").onchange = () => syncVariant($("t2iVariant"), "t2iCfg");
  $("editVariant").onchange = () => syncVariant($("editVariant"), "editCfg");

  $("t2iRun").onclick = () => {
    const [w, h] = parseSize($("t2iSize").value);
    run("t2i", {
      prompt: $("t2iPrompt").value,
      variant: $("t2iVariant").value,
      width: w, height: h,
      seed: Number($("t2iSeed").value), cfg: Number($("t2iCfg").value),
      rgba: $("t2iRgba").checked, preview: $("t2iPreview").checked ? "proj" : "none",
    });
  };

  $("editRun").onclick = () => {
    if (!refs.length) { toast(t("toast.edit_need_ref"), true); return; }
    const [w, h] = parseSize($("editSize").value);
    const useMask = $("maskEnable").checked && maskHistory.length > 0;
    run("edit", {
      prompt: $("editPrompt").value,
      variant: $("editVariant").value,
      width: w, height: h,
      seed: Number($("editSeed").value), cfg: Number($("editCfg").value),
      rgba: $("editRgba").checked, preview: $("editPreview").checked ? "proj" : "none",
      ref_images: refs.map((r) => r.data),
      mask_image: useMask ? exportMaskDataUrl() : null,
      strength: useMask ? Number($("maskStrength").value) : 0.9,
    });
  };

  for (const k of ["t2i", "edit"]) {
    $(`${k}Cancel`).onclick = () => cancelJob(k);
    $(`${k}Download`).onclick = () => downloadImage(k);
    $(`${k}Clear`).onclick = () => clearResult(k);
    $(`${k}Vault`).onclick = () => saveToVault(k);
    $(`${k}DiskBtn`).onclick = () => saveToDisk(k);
    $(`${k}DiskSave`).onclick = () => confirmDiskSave(k);
    $(`${k}ContinueEdit`).onclick = () => sendResultToEditor(k);
    $(`${k}ReuseSeed`).onclick = () => {
      const seed = activeMeta[k]?.seed;
      if (typeof seed === "number" && seed >= 0) {
        $(`${k}Seed`).value = String(seed);
        toast(t("toast.seed_reused", { seed }));
      }
    };
  }
  $("panicBtn2").onclick = panicWipe;

  const dz = $("dropzone");
  dz.onclick = () => $("editFiles").click();
  $("editFiles").onchange = (e) => { addFiles(e.target.files); e.target.value = ""; };
  dz.ondragover = (e) => { e.preventDefault(); dz.classList.add("drag"); };
  dz.ondragleave = () => dz.classList.remove("drag");
  dz.ondrop = (e) => { e.preventDefault(); dz.classList.remove("drag"); addFiles(e.dataTransfer.files); };
  $("panicBtn").onclick = panicWipe;

  // Mask brush canvas wiring
  $("maskEnable").onchange = (e) => $("maskControls").classList.toggle("hidden", !e.target.checked);
  $("maskStrength").oninput = (e) => { $("maskStrengthVal").textContent = Number(e.target.value).toFixed(2); };
  $("maskEraser").onclick = () => {
    maskEraseMode = !maskEraseMode;
    $("maskEraser").classList.toggle("active-tool", maskEraseMode);
  };
  $("maskUndo").onclick = () => {
    if (!maskHistory.length) return;
    const c = $("maskCanvas");
    c.getContext("2d").putImageData(maskHistory.pop(), 0, 0);
  };
  $("maskClear").onclick = clearMaskCanvas;

  const mc = $("maskCanvas");
  const getPos = (ev) => {
    const r = mc.getBoundingClientRect();
    const pt = ev.touches ? ev.touches[0] : ev;
    return [
      ((pt.clientX - r.left) / Math.max(1, r.width)) * mc.width,
      ((pt.clientY - r.top) / Math.max(1, r.height)) * mc.height,
    ];
  };
  const drawAt = (x, y) => {
    const ctx = mc.getContext("2d");
    const rad = Number($("maskBrush").value) * (mc.width / Math.max(1, mc.getBoundingClientRect().width));
    ctx.save();
    ctx.globalCompositeOperation = maskEraseMode ? "destination-out" : "source-over";
    ctx.fillStyle = "rgba(255, 75, 75, 0.55)";
    ctx.beginPath();
    ctx.arc(x, y, rad, 0, Math.PI * 2);
    ctx.fill();
    ctx.restore();
  };
  const startDraw = (ev) => {
    ev.preventDefault();
    const ctx = mc.getContext("2d");
    maskHistory.push(ctx.getImageData(0, 0, mc.width, mc.height));
    if (maskHistory.length > 20) maskHistory.shift();
    maskDrawing = true;
    const [x, y] = getPos(ev);
    drawAt(x, y);
  };
  const moveDraw = (ev) => {
    if (!maskDrawing) return;
    ev.preventDefault();
    const [x, y] = getPos(ev);
    drawAt(x, y);
  };
  const endDraw = () => { maskDrawing = false; };
  mc.addEventListener("mousedown", startDraw);
  mc.addEventListener("mousemove", moveDraw);
  window.addEventListener("mouseup", endDraw);
  mc.addEventListener("touchstart", startDraw, { passive: false });
  mc.addEventListener("touchmove", moveDraw, { passive: false });
  mc.addEventListener("touchend", endDraw);

  // Onboarding modal wiring
  $("onbDownload").onclick = async () => {
    if (!$("onbLicense").checked) { toast(t("models.license_accept"), true); return; }
    await updateSetting({ license_accepted: true });
    await api("/api/downloads", { method: "POST", body: JSON.stringify({ action: "start_turbo" }) });
    try { localStorage.setItem("qwen21_onboarded", "1"); } catch {}
    $("onboardingModal").classList.add("hidden");
    toast(t("toast.downloads_started"));
    refreshStatus();
  };
  $("onbSkip").onclick = () => {
    try { localStorage.setItem("qwen21_onboarded", "1"); } catch {}
    $("onboardingModal").classList.add("hidden");
  };

  $("licenseAccepted").onchange = (e) => updateSetting({ license_accepted: e.target.checked });
  $("autoDownload").onchange = (e) => updateSetting({ auto_download: e.target.checked });
  $("downloadAll").onclick = () => api("/api/downloads", {
    method: "POST", body: JSON.stringify({ action: "start_turbo" }),
  }).then(() => { toast(t("toast.downloads_started")); refreshStatus(); })
    .catch((e) => toast(e.message, true));

  $("setBackend").onchange = (e) => updateSetting({ backend: e.target.value });
  $("setIsolation").onchange = (e) => updateSetting({ isolation: e.target.value });
  $("setDecoder").onchange = (e) => updateSetting({ decoder: e.target.value });
  $("setSequential").onchange = (e) => updateSetting({ sequential_mode: e.target.checked });
  $("setLora").onchange = (e) => updateSetting({ lora: e.target.checked });
  $("setOutputDir").onchange = (e) => updateSetting({ output_dir: e.target.value.trim() });
  $("shredAll").onclick = async () => {
    if (!confirm(t("confirm.shred_all"))) return;
    const r = await api("/api/vault/shred-all", { method: "POST", body: "{}" });
    toast(t("toast.shred_all_done", { count: r.shredded }));
    refreshStatus();
  };
}

(async function init() {
  await window.I18N.init("auto");
  window.I18N.populateSelect($("langSelect"));
  wire();
  try {
    const s = await api("/api/session");
    TOKEN = s.token;
    await refreshStatus();
    const savedLang = STATUS?.settings?.language;
    if (savedLang && savedLang !== "auto" && savedLang !== window.I18N.lang) {
      await window.I18N.setLanguage(savedLang);
      $("langSelect").value = window.I18N.lang;
      refreshEmptyPlaceholders();
      renderStatus(STATUS);
    }
    let onboarded = false;
    try { onboarded = localStorage.getItem("qwen21_onboarded") === "1"; } catch {}
    if (!STATUS?.settings?.license_accepted && !onboarded) {
      $("onboardingModal").classList.remove("hidden");
    }
  } catch (e) { toast(t("toast.init_error", { msg: e.message }), true); }
})();
