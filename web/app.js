/* Монитор домашней сети — логика интерфейса */
"use strict";

const APP_VERSION = "1.0.0";
const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

const state = {
  snap: null,
  settings: {},
  sort: "online",
  dir: "desc",
  filter: "all",
  search: "",
  chartIface: null,
  chartRange: 60,
  chartPoints: [],
  timer: null,
  historyTimer: null,
  currentNote: null,
  currentDevice: null,
  deviceEvents: [],
  connected: false,
};

/* ------------------------------------------------------------------ утилиты */
const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) =>
  ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

function fmtBytes(n) {
  if (n == null || isNaN(n)) return "—";
  const units = ["Б", "КБ", "МБ", "ГБ", "ТБ"];
  let i = 0;
  while (n >= 1024 && i < units.length - 1) { n /= 1024; i++; }
  return `${n.toFixed(n >= 100 || i === 0 ? 0 : 1)} ${units[i]}`;
}

function fmtBits(bps) {
  if (bps == null || isNaN(bps)) return "—";
  const units = ["бит/с", "Кбит/с", "Мбит/с", "Гбит/с"];
  let i = 0;
  while (bps >= 1000 && i < units.length - 1) { bps /= 1000; i++; }
  return `${bps.toFixed(bps >= 100 || i === 0 ? 0 : 1)} ${units[i]}`;
}

function fmtRate(pkts) {
  if (pkts == null) return "—";
  if (pkts >= 1000) return `${(pkts / 1000).toFixed(1)}k п/с`;
  return `${pkts.toFixed(pkts >= 10 ? 0 : 1)} п/с`;
}

function fmtDur(sec) {
  sec = Math.max(0, Math.floor(sec || 0));
  const d = Math.floor(sec / 86400), h = Math.floor((sec % 86400) / 3600),
        m = Math.floor((sec % 3600) / 60);
  if (d) return `${d} д ${h} ч`;
  if (h) return `${h} ч ${m} мин`;
  if (m) return `${m} мин`;
  return `${sec} с`;
}

function fmtRel(ts) {
  if (!ts) return "—";
  const diff = Math.floor(Date.now() / 1000) - ts;
  if (diff < 60) return "только что";
  if (diff < 3600) return `${Math.floor(diff / 60)} мин назад`;
  if (diff < 86400) return `${Math.floor(diff / 3600)} ч назад`;
  return `${Math.floor(diff / 86400)} дн назад`;
}

function fmtClock(ts) {
  if (!ts) return "";
  return new Date(ts * 1000).toLocaleTimeString("ru-RU", { hour: "2-digit", minute: "2-digit" });
}

function fmtDate(ts) {
  if (!ts) return "—";
  return new Date(ts * 1000).toLocaleString("ru-RU",
    { day: "2-digit", month: "short", hour: "2-digit", minute: "2-digit" });
}

const vendor = (mac) => (window.ouiVendor ? window.ouiVendor(mac) : "");

/* --------------------------------------------------------------- обращения */
async function api(path, options = {}) {
  // В Android-приложении данные отдаёт нативный код через мост AndroidApi,
  // в веб-версии — обычный запрос к Python-серверу.
  if (window.AndroidApi && typeof window.AndroidApi.request === "function") {
    const text = window.AndroidApi.request(path, options.method || "GET", options.body || "");
    const data = JSON.parse(text);
    if (data && data.__error) throw new Error(data.__error);
    return data;
  }
  const res = await fetch(path, {
    headers: { "Content-Type": "application/json" },
    ...options,
  });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  return res.json();
}

function toast(message, ms = 3200) {
  const el = $("#toast");
  el.textContent = message;
  el.classList.remove("hidden");
  clearTimeout(el._t);
  el._t = setTimeout(() => el.classList.add("hidden"), ms);
}

/* ------------------------------------------------------------------- загрузка */
async function loadSnapshot() {
  try {
    const snap = await api("/api/snapshot");
    state.snap = snap;
    state.settings = snap.settings || {};
    state.connected = !!snap.connected;
    renderAll();
    updateStatusPill();
  } catch (err) {
    state.connected = false;
    updateStatusPill("Сервер недоступен");
  }
  scheduleNext();
}

function scheduleNext() {
  clearTimeout(state.timer);
  if (state.settings.paused === "1") return;
  const interval = Math.max(5, parseInt(state.settings.poll_interval || "30", 10)) * 1000;
  state.timer = setTimeout(loadSnapshot, interval);
}

function updateStatusPill(forced) {
  const pill = $("#statusPill");
  const snap = state.snap;
  let text, cls;
  if (forced) { text = forced; cls = "pill-bad"; }
  else if (!snap) { text = "нет данных"; cls = "pill-wait"; }
  else if (snap.connected) { text = "роутер на связи"; cls = "pill-ok"; }
  else if ((snap.error || "").includes("занят")) { text = "панель роутера занята"; cls = "pill-warn"; }
  else { text = "нет связи с роутером"; cls = "pill-bad"; }
  pill.textContent = text;
  pill.className = `pill ${cls}`;
  $("#updatedAt").textContent = snap && snap.updated_at
    ? `обновлено ${fmtClock(snap.updated_at)}` : "";
  $("#btnPause").classList.toggle("active", state.settings.paused === "1");
  $("#btnPause").textContent = state.settings.paused === "1" ? "▶" : "⏸";
}

/* --------------------------------------------------------------- отрисовка */
function renderAll() {
  renderSummary();
  renderChips();
  renderDevices();
  renderIfaces();
  renderWan();
  renderPon();
  renderWifi();
  renderEvents();
  if (state.currentDevice) renderCurrentDevice();
  $("#verText").textContent = "v" + APP_VERSION;
}

function renderSummary() {
  const snap = state.snap || {};
  const devices = snap.devices || [];
  const online = devices.filter((d) => d.online);
  const wifi5 = online.filter((d) => d.connection === "5 ГГц").length;
  const wifi2 = online.filter((d) => d.connection === "2.4 ГГц").length;
  const lan = online.filter((d) => d.kind === "lan").length;
  const wan = (snap.system && snap.system.wan || []).find((w) => w.type === "INTERNET") || {};
  const wanUp = /up/i.test(wan.status || "");
  const pon = (snap.pon && snap.pon.rates) || {};
  const totalDown = (pon.tx_bps || 0) + (pon.rx_bps || 0);

  const cards = [
    { k: "Устройств в сети", v: online.length, s: `всего известно: ${devices.length}` },
    { k: "Wi-Fi", v: `${wifi5} / ${wifi2}`, s: "5 ГГц / 2,4 ГГц" },
    { k: "По кабелю", v: lan, s: "активных портов" },
    {
      k: "Интернет",
      v: wanUp ? "UP" : "DOWN",
      s: wan.ip || "нет адреса",
      cls: wanUp ? "ok" : "bad",
    },
    { k: "Скорость сейчас", v: fmtBits(totalDown * 8), s: "приём + передача (PON)" },
  ];
  $("#summaryCards").innerHTML = cards.map((c) => `
    <div class="card ${c.cls || ""}">
      <div class="k">${esc(c.k)}</div>
      <div class="v">${esc(c.v)}</div>
      <div class="s">${esc(c.s || "")}</div>
    </div>`).join("");
}

const FILTERS = [
  { id: "all", label: "Все" },
  { id: "online", label: "Онлайн" },
  { id: "offline", label: "Оффлайн" },
  { id: "wifi5", label: "5 ГГц" },
  { id: "wifi2", label: "2,4 ГГц" },
  { id: "lan", label: "Кабель" },
  { id: "noted", label: "С заметкой" },
  { id: "unnamed", label: "Без имени" },
  { id: "shared", label: "Трафик общий" },
];

function renderChips() {
  const devices = (state.snap && state.snap.devices) || [];
  const counts = {
    all: devices.length,
    online: devices.filter((d) => d.online).length,
    offline: devices.filter((d) => !d.online).length,
    wifi5: devices.filter((d) => d.connection === "5 ГГц" && d.online).length,
    wifi2: devices.filter((d) => d.connection === "2.4 ГГц" && d.online).length,
    lan: devices.filter((d) => d.kind === "lan" && d.online).length,
    noted: devices.filter((d) => d.has_note).length,
    unnamed: devices.filter((d) => d.online && !d.note_name && !d.name).length,
    shared: devices.filter((d) => d.traffic && d.traffic.shared).length,
  };
  $("#filterChips").innerHTML = FILTERS.map((f) => `
    <button class="chip ${state.filter === f.id ? "on" : ""}" data-filter="${f.id}">
      ${esc(f.label)} <b>${counts[f.id] ?? 0}</b>
    </button>`).join("");
}

function applyFilter(devices) {
  const q = state.search.trim().toLowerCase();
  return devices.filter((d) => {
    const f = state.filter;
    if (f === "online" && !d.online) return false;
    if (f === "offline" && d.online) return false;
    if (f === "wifi5" && !(d.connection === "5 ГГц" && d.online)) return false;
    if (f === "wifi2" && !(d.connection === "2.4 ГГц" && d.online)) return false;
    if (f === "lan" && !(d.kind === "lan" && d.online)) return false;
    if (f === "noted" && !d.has_note) return false;
    if (f === "unnamed" && !(d.online && !d.note_name && !d.name)) return false;
    if (f === "shared" && !(d.traffic && d.traffic.shared)) return false;
    if (!q) return true;
    const hay = [d.name, d.note_name, d.note_text, d.ip, d.mac, vendor(d.mac), d.connection]
      .join(" ").toLowerCase();
    return hay.includes(q);
  });
}

function trafficValue(d) {
  if (!d.traffic) return -1;
  return (d.traffic.rxpkt_rate + d.traffic.txpkt_rate) || 0;
}

function sortDevices(devices) {
  const dir = state.dir === "desc" ? -1 : 1;
  const key = state.sort;
  const compare = (a, b) => {
    switch (key) {
      case "name": {
        const an = (a.note_name || a.name || "").toLowerCase();
        const bn = (b.note_name || b.name || "").toLowerCase();
        if (an !== bn) return an < bn ? -dir : dir;
        return a.mac < b.mac ? -dir : dir;
      }
      case "ip": {
        const ai = a.ip.split(".").map((x) => parseInt(x, 10) || 0);
        const bi = b.ip.split(".").map((x) => parseInt(x, 10) || 0);
        for (let i = 0; i < 4; i++) if (ai[i] !== bi[i]) return (ai[i] - bi[i]) * dir;
        return 0;
      }
      case "signal": return ((a.signal ?? -1) - (b.signal ?? -1)) * dir;
      case "txrate": return ((a.txrate ?? -1) - (b.txrate ?? -1)) * dir;
      case "traffic": return (trafficValue(a) - trafficValue(b)) * dir;
      case "seen": return ((a.last_seen ?? 0) - (b.last_seen ?? 0)) * dir;
      case "conn": return a.connection.localeCompare(b.connection, "ru") * dir;
      default: { // сначала онлайн, затем по последней активности
        if (a.online !== b.online) return a.online ? -1 : 1;
        return ((a.last_seen ?? 0) - (b.last_seen ?? 0)) * dir;
      }
    }
  };
  return devices.slice().sort(compare);
}

function signalBars(signal) {
  if (signal == null) return "";
  const q = signal >= 60 ? 4 : signal >= 45 ? 3 : signal >= 25 ? 2 : 1;
  const cls = q >= 4 ? "4" : q === 3 ? "3" : q === 2 ? "2" : "1";
  const bars = [1, 2, 3, 4].map((i) => `<i class="${i <= q ? "on" : ""}" style="height:${4 + i * 3}px"></i>`).join("");
  return `<span class="sig-wrap"><span class="bars" data-q="${cls}">${bars}</span>${signal}%</span>`;
}

function connBadge(d) {
  if (d.kind === "lan") return `<span class="badge lan">кабель · ${esc(d.connection)}</span>`;
  if (d.connection === "5 ГГц") return `<span class="badge wifi5">Wi-Fi 5 ГГц</span>`;
  if (d.connection === "2.4 ГГц") return `<span class="badge wifi2">Wi-Fi 2,4 ГГц</span>`;
  return `<span class="badge">${esc(d.connection || "—")}</span>`;
}

function trafficCell(d) {
  if (!d.traffic) return `<span class="muted">—</span>`;
  const t = d.traffic;
  const dl = t.shared ? t.estimate_rxpkt_rate : t.rxpkt_rate;
  const ul = t.shared ? t.estimate_txpkt_rate : t.txpkt_rate;
  const prefix = t.shared ? "≈" : "";
  return `<div class="traffic-cell">
      <b>${prefix}${fmtRate(dl)}</b> ↓<br>
      <span class="muted">${prefix}${fmtRate(ul)} ↑</span>
      ${t.shared ? '<div class="muted" style="font-size:11px">общее радио</div>' : ""}
    </div>`;
}

function renderDevices() {
  const devices = (state.snap && state.snap.devices) || [];
  const filtered = sortDevices(applyFilter(devices));
  $("#devCount").textContent = filtered.length;
  const body = $("#devBody");
  $("#devEmpty").classList.toggle("hidden", filtered.length > 0);
  body.innerHTML = filtered.map((d, i) => {
    const display = d.note_name || d.name || "Без имени";
    const isNote = !!d.note_name;
    const sub = [d.name && d.note_name ? d.name : "", vendor(d.mac)]
      .filter(Boolean).join(" · ");
    return `<tr class="${d.online ? "" : "offline"}" data-idx="${i}">
      <td><span class="dot ${d.online ? "on" : "off"}"></span></td>
      <td>
        <div class="dev-name">
          <span class="nm ${isNote ? "note" : ""}">${esc(display)}</span>
          ${sub ? `<span class="sub">${esc(sub)}</span>` : ""}
          ${d.note_text ? `<span class="sub">📝 ${esc(d.note_text)}</span>` : ""}
        </div>
      </td>
      <td>${esc(d.ip || "—")}</td>
      <td class="muted" style="font-family:ui-monospace,monospace;font-size:12.5px">${esc(d.mac)}</td>
      <td>${connBadge(d)}${d.traffic && d.traffic.shared ? ' <span class="badge shared">трафик общий</span>' : ""}</td>
      <td class="num">${d.txrate != null ? d.txrate + " Мбит/с" : '<span class="muted">—</span>'}</td>
      <td class="num">${signalBars(d.signal) || '<span class="muted">—</span>'}</td>
      <td class="num">${trafficCell(d)}</td>
      <td class="num">${d.online ? esc(fmtDur(d.online_secs)) : esc(fmtRel(d.last_seen))}</td>
      <td class="col-actions">
        <button class="icon-btn" data-detail="${esc(d.mac)}" title="Подробная статистика">ⓘ</button>
        <button class="icon-btn" data-note="${esc(d.mac)}" title="Заметка">✎</button>
      </td>
    </tr>`;
  }).join("");
}

function renderIfaces() {
  const ifaces = (state.snap && state.snap.interfaces) || [];
  const grid = $("#ifaceGrid");
  grid.innerHTML = ifaces.map((it) => `
    <div class="iface" data-iface="${esc(it.iface)}" title="Нажмите, чтобы показать график">
      <div class="t"><span>${esc(it.label)}</span><span>${esc(it.iface)}</span></div>
      <div class="r">
        <span class="down">↓ ${fmtRate(it.rxpkt_rate)}</span>
        <span class="muted" style="font-size:13px">/</span>
        <span class="up">${fmtRate(it.txpkt_rate)} ↑</span>
      </div>
    </div>`).join("");

  // список интерфейсов для графика
  const select = $("#ifaceSelect");
  const current = state.chartIface;
  select.innerHTML = ifaces.map((it) =>
    `<option value="${esc(it.iface)}">${esc(it.label)}</option>`).join("");
  if (!current && ifaces.length) state.chartIface = ifaces[0].iface;
  select.value = state.chartIface || (ifaces[0] && ifaces[0].iface) || "";

  grid.querySelectorAll(".iface").forEach((el) => {
    el.addEventListener("click", () => {
      state.chartIface = el.dataset.iface;
      select.value = el.dataset.iface;
      loadHistory();
    });
  });
}

function kvRow(k, v, cls = "") {
  return `<div class="row"><span class="k">${esc(k)}</span><span class="v ${cls}">${esc(v)}</span></div>`;
}

function renderWan() {
  const sys = (state.snap && state.snap.system) || {};
  const wan = (sys.wan || [])[0] || {};
  const rows = [
    kvRow("Модель", [sys.vendor, sys.model].filter(Boolean).join(" ") || "—"),
    kvRow("Прошивка", sys.firmware || "—"),
    kvRow("Время работы", sys.uptime || "—"),
    kvRow("Интерфейс", `${wan.iface || "—"} · VLAN ${wan.vlan || "—"}`),
    kvRow("Протокол", wan.protocol || "—"),
    kvRow("IP-адрес", wan.ip || "—"),
    kvRow("Шлюз", wan.gateway || "—"),
    kvRow("DNS", (wan.dns || "—").replace(/<br>/g, ", ")),
    kvRow("Статус", /up/i.test(wan.status || "") ? "подключено" : "нет связи",
      /up/i.test(wan.status || "") ? "good" : "bad"),
  ];
  $("#wanInfo").innerHTML = rows.join("");
}

function renderPon() {
  const pon = (state.snap && state.snap.pon) || {};
  const stats = pon.stats || {};
  const status = pon.status || {};
  const rates = pon.rates || {};
  const num = (k) => {
    const v = status[k];
    return v && typeof v === "object" ? `${v.value.toFixed(2)} ${v.unit}` : (v || "—");
  };
  const rows = [
    kvRow("Состояние", num("Состояние")),
    kvRow("Температура", num("Температура")),
    kvRow("Уровень приёма", num("Уровень приема")),
    kvRow("Уровень передачи", num("Уровень передачи")),
    kvRow("Напряжение", num("Напряжение")),
    kvRow("Ток смещения", num("Ток смещения")),
    kvRow("Принято / передано", `${fmtBytes(stats["Получено байт"])} / ${fmtBytes(stats["Отправлено байт"])}`),
    kvRow("Скорость ↓ / ↑", `${fmtBits((rates.rx_bps || 0) * 8)} / ${fmtBits((rates.tx_bps || 0) * 8)}`),
    kvRow("Ошибки FEC / HEC", `${stats["FEC ошибки"] ?? 0} / ${stats["Ошибки HEC"] ?? 0}`),
  ];
  $("#ponInfo").innerHTML = rows.join("");
}

function renderWifi() {
  const sys = (state.snap && state.snap.system) || {};
  const rows = (sys.wifi || []).map((w) => kvRow(
    `${w.ssid} · ${w.band}`,
    `${w.channel} канал · ${w.bandwidth} · ${w.encryption} · ${w.clients} кл.`
  ));
  $("#wifiInfo").innerHTML = rows.join("") || '<div class="muted">нет данных</div>';
}

function renderEvents() {
  const events = state.events || [];
  const box = $("#eventsList");
  $("#btnEventsClear").classList.toggle("hidden", events.length === 0);
  if (!events.length) {
    box.innerHTML = '<div class="empty muted">Событий пока нет</div>';
    return;
  }
  box.innerHTML = events.slice(0, 60).map((e) => `
    <div class="event ${esc(e.kind)}">
      <span class="et">${fmtClock(e.ts)}</span>
      <span class="eb">${e.kind === "online" ? "＋" : "－"}</span>
      <span>${esc(e.label || e.mac)} <span class="muted">${esc(e.message)}</span></span>
    </div>`).join("");
}

async function loadEvents() {
  try {
    const data = await api("/api/events?limit=60");
    state.events = data.items || [];
    renderEvents();
  } catch (err) { /* тихо */ }
}

/* -------------------------------------------------------------------- график */
let chartCtx = null;
async function loadHistory() {
  if (!state.chartIface) return;
  try {
    const data = await api(`/api/history?iface=${encodeURIComponent(state.chartIface)}&minutes=${state.chartRange}`);
    state.chartPoints = data.items || [];
    drawChart();
  } catch (err) { /* тихо */ }
}

function drawChart() {
  const canvas = $("#trafficChart");
  const points = state.chartPoints;
  const emptyEl = $("#chartEmpty");
  const width = canvas.clientWidth || 600;
  const height = 220;
  const dpr = window.devicePixelRatio || 1;
  canvas.width = width * dpr;
  canvas.height = height * dpr;
  const ctx = canvas.getContext("2d");
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, width, height);

  const style = getComputedStyle(document.documentElement);
  const line = style.getPropertyValue("--line").trim() || "#24304f";
  const muted = style.getPropertyValue("--muted").trim() || "#8b97b3";

  if (points.length < 2) {
    emptyEl.classList.remove("hidden");
    return;
  }
  emptyEl.classList.add("hidden");

  const pad = { l: 44, r: 12, t: 12, b: 22 };
  const w = width - pad.l - pad.r;
  const h = height - pad.t - pad.b;
  const maxV = Math.max(1, ...points.map((p) => Math.max(p.rxpkt_rate, p.txpkt_rate)));
  const x = (i) => pad.l + (i / (points.length - 1)) * w;
  const y = (v) => pad.t + h - (v / maxV) * h;

  // сетка
  ctx.strokeStyle = line; ctx.lineWidth = 1; ctx.font = "11px sans-serif"; ctx.fillStyle = muted;
  for (let g = 0; g <= 4; g++) {
    const gy = pad.t + (g / 4) * h;
    ctx.beginPath(); ctx.moveTo(pad.l, gy); ctx.lineTo(width - pad.r, gy); ctx.stroke();
    const val = maxV * (1 - g / 4);
    ctx.fillText(val >= 1000 ? (val / 1000).toFixed(0) + "k" : val.toFixed(0), 6, gy + 4);
  }

  const drawSeries = (key, color) => {
    ctx.beginPath();
    points.forEach((p, i) => {
      const px = x(i), py = y(p[key] || 0);
      i ? ctx.lineTo(px, py) : ctx.moveTo(px, py);
    });
    ctx.strokeStyle = color;
    ctx.lineWidth = 2;
    ctx.stroke();
    ctx.lineTo(x(points.length - 1), pad.t + h);
    ctx.lineTo(x(0), pad.t + h);
    ctx.closePath();
    ctx.fillStyle = color + "22";
    ctx.fill();
  };
  drawSeries("rxpkt_rate", "#34d399");
  drawSeries("txpkt_rate", "#38bdf8");

  // подписи времени
  ctx.fillStyle = muted;
  const first = points[0], last = points[points.length - 1];
  ctx.fillText(fmtClock(first.ts), pad.l, height - 6);
  const t = fmtClock(last.ts);
  ctx.fillText(t, width - pad.r - ctx.measureText(t).width, height - 6);
}

/* --------------------------------------------------------------------- модалки */
function fmtValue(v) {
  if (v == null || v === "") return "—";
  if (typeof v === "boolean") return v ? "да" : "нет";
  if (typeof v === "object") return JSON.stringify(v);
  return String(v);
}

function renderKvSection(title, rows, note) {
  const body = rows.map(([k, v]) => kvRow(k, fmtValue(v))).join("");
  return `<section class="device-section">
      <h4>${esc(title)}</h4>
      <div class="kv">${body || '<div class="muted">нет данных</div>'}</div>
      ${note ? `<p class="muted device-note">${esc(note)}</p>` : ""}
    </section>`;
}

function deviceEventsHtml(events) {
  if (!events.length) return `<div class="empty muted">Событий по устройству пока нет</div>`;
  return `<div class="events device-events">${events.slice(0, 100).map((e) => `
      <div class="event ${esc(e.kind)}">
        <span class="et">${fmtDate(e.ts)}</span>
        <span class="eb">${e.kind === "online" ? "＋" : "－"}</span>
        <span>${esc(e.message || e.kind || "")} <span class="muted">${esc(e.label || e.mac || "")}</span></span>
      </div>`).join("")}</div>`;
}

function renderDeviceDetail(d, events) {
  const t = d.traffic || null;
  const s = (t && t.stats) || {};
  const raw = d.raw || {};
  const vendorName = vendor(d.mac);
  const display = d.note_name || d.name || "Без имени";
  const estimateShare = t && t.estimate_share != null ? `${(t.estimate_share * 100).toFixed(1)}%` : null;
  const dl = t ? (t.shared ? t.estimate_rxpkt_rate : t.rxpkt_rate) : null;
  const ul = t ? (t.shared ? t.estimate_txpkt_rate : t.txpkt_rate) : null;

  const overview = renderKvSection("Сводка", [
    ["Статус", d.online ? "онлайн" : "оффлайн"],
    ["Имя устройства", display],
    ["Имя от роутера", d.name],
    ["Своё имя", d.note_name],
    ["Заметка", d.note_text],
    ["MAC", d.mac],
    ["IP-адрес", d.ip],
    ["Производитель (OUI)", vendorName],
    ["Тип клиента", d.type_client],
    ["Подключение", d.connection],
    ["Вид подключения", d.kind],
    ["Порт / радио", d.numport != null ? d.numport : d.radio],
    ["Радио", d.radio],
    ["Скорость линка", d.txrate != null ? `${d.txrate} Мбит/с` : null],
    ["Сигнал", d.signal != null ? `${d.signal}%` : null],
    ["Время в сети (роутер)", d.work_time],
    ["Срок/истечение (роутер)", d.expired_time],
    ["ARP-запись", d.arp_match ? `${d.arp_match.ip || ""} ${d.arp_match.mac || ""}`.trim() : null],
  ]);

  const activity = renderKvSection("Статистика активности", [
    ["Первое появление", d.first_seen ? fmtDate(d.first_seen) : null],
    ["Последняя активность", d.last_seen ? `${fmtDate(d.last_seen)} (${fmtRel(d.last_seen)})` : null],
    ["Накоплено времени онлайн", fmtDur(d.online_secs || 0)],
    ["Сессий подключения", d.sessions],
    ["Раз встречалось в опросах", d.seen_count],
    ["Событий по устройству", events.length],
    ["Последнее имя", raw.name || d.name],
    ["Последний IP", raw.ip || d.ip],
    ["Последнее подключение", raw.connection || d.connection],
  ]);

  const traffic = `<section class="device-section">
      <h4>Трафик устройства сейчас</h4>
      <div class="traffic-detail">
        <div><span class="muted">↓ приём</span><b>${esc(t ? (t.shared ? "≈" : "") + fmtRate(dl) : "—")}</b></div>
        <div><span class="muted">↑ передача</span><b>${esc(t ? (t.shared ? "≈" : "") + fmtRate(ul) : "—")}</b></div>
        <div><span class="muted">интерфейс</span><b>${esc(t ? t.iface || "—" : "—")}</b></div>
      </div>
      <p class="muted device-note">${esc(!t
        ? "Нет данных о трафике: устройство оффлайн или нет счётчиков для этого подключения."
        : t.shared
          ? "Оценка: трафик радио общий для Wi-Fi-клиентов, делится пропорционально скорости линка. Точных счётчиков байтов по отдельному Wi-Fi-клиенту роутер не отдаёт."
          : "Точно для проводного подключения: счётчики отдельного LAN-порта устройства.")}</p>
    </section>`;

  const ifaceStats = renderKvSection("Счётчики интерфейса", [
    ["Источник", t ? t.label || t.iface : null],
    ["Область", t ? t.scope || (t.shared ? "shared_radio" : "exact_port") : null],
    ["Точность", t ? (t.exact === false || t.shared ? "оценка" : "точно") : null],
    ["Принято пакетов", s.rxpkt],
    ["Передано пакетов", s.txpkt],
    ["Скорость приёма", s.rxpkt_rate != null ? `${s.rxpkt_rate} п/с` : null],
    ["Скорость передачи", s.txpkt_rate != null ? `${s.txpkt_rate} п/с` : null],
    ["Ошибки приёма", s.rxerr],
    ["Ошибки передачи", s.txerr],
    ["Отброшено приёма", s.rxdrop],
    ["Отброшено передачи", s.txdrop],
    ["Счётчики сброшены", s.reset],
    ["Клиентов на радио", t && t.radio_clients],
    ["Общая скорость радио", t && t.radio_total_txrate != null ? `${t.radio_total_txrate} Мбит/с` : null],
    ["Доля радио", estimateShare],
  ], "Счётчики пакетов накопленные с момента старта роутера; у Wi-Fi они общие для радио, не персональные.");

  const rawRows = Object.keys(raw).sort((a, b) => a.localeCompare(b, "ru")).map((k) => [k, raw[k]]);
  const rawSection = renderKvSection("Все поля, полученные от роутера", rawRows,
    "Сырые данные страниц /wired-clients.asp и /wlan-clients.asp; поля зависят от прошивки TS-4022.");

  return `${overview}${activity}${traffic}${ifaceStats}
    <section class="device-section"><h4>События устройства</h4>${deviceEventsHtml(events)}</section>
    ${rawSection}`;
}

function currentDevice() {
  const mac = state.currentDevice;
  return ((state.snap && state.snap.devices) || []).find((x) => x.mac === mac) || null;
}

function renderCurrentDevice() {
  const d = currentDevice();
  if (!d) return;
  const display = d.note_name || d.name || "Без имени";
  const vendorName = vendor(d.mac);
  $("#deviceTitle").textContent = display;
  $("#deviceMeta").textContent = [d.connection, d.ip || "нет IP", d.mac, vendorName].filter(Boolean).join(" · ");
  $("#deviceBody").innerHTML = renderDeviceDetail(d, state.deviceEvents || []);
}

async function openDevice(mac) {
  state.currentDevice = mac;
  state.deviceEvents = [];
  renderCurrentDevice();
  $("#deviceModal").classList.remove("hidden");
  const local = ((state.events || []).filter((e) => (e.mac || "").toLowerCase() === mac.toLowerCase()));
  try {
    const data = await api(`/api/events?limit=200&mac=${encodeURIComponent(mac)}`);
    state.deviceEvents = (data.items || local).filter((e) => (e.mac || mac).toLowerCase() === mac.toLowerCase());
  } catch (err) {
    state.deviceEvents = local;
  }
  if (state.currentDevice === mac) renderCurrentDevice();
}

function closeDevice() {
  state.currentDevice = null;
  state.deviceEvents = [];
  $("#deviceModal").classList.add("hidden");
}

async function copyDeviceJson() {
  const d = currentDevice();
  if (!d) return;
  const text = JSON.stringify({ device: d, events: state.deviceEvents || [] }, null, 2);
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(text);
    } else {
      const ta = document.createElement("textarea");
      ta.value = text;
      document.body.appendChild(ta);
      ta.select();
      document.execCommand("copy");
      ta.remove();
    }
    toast("JSON устройства скопирован");
  } catch (err) {
    toast("Не удалось скопировать");
  }
}

function openNote(mac) {
  const d = (state.snap.devices || []).find((x) => x.mac === mac);
  if (!d) return;
  state.currentNote = mac;
  $("#noteTitle").textContent = d.note_name || d.name || "Устройство";
  $("#noteMeta").textContent = `${d.mac} · ${d.ip || "нет IP"} · ${d.connection}${vendor(d.mac) ? " · " + vendor(d.mac) : ""}`;
  $("#noteName").value = d.note_name || "";
  $("#noteText").value = d.note_text || "";
  $("#deviceModal").classList.add("hidden");
  $("#noteModal").classList.remove("hidden");
  $("#noteName").focus();
}

async function saveNote(remove = false) {
  const mac = state.currentNote;
  if (!mac) return;
  try {
    if (remove) {
      await api("/api/notes/delete", { method: "POST", body: JSON.stringify({ mac }) });
      toast("Заметка удалена");
    } else {
      await api("/api/notes", {
        method: "POST",
        body: JSON.stringify({ mac, name: $("#noteName").value.trim(), note: $("#noteText").value.trim() }),
      });
      toast("Сохранено");
    }
    $("#noteModal").classList.add("hidden");
    await loadSnapshot();
  } catch (err) { toast("Не удалось сохранить"); }
}

function openSettings() {
  const s = state.settings || {};
  $("#setHost").value = s.router_host || "192.168.0.1";
  $("#setUser").value = s.router_user || "admin";
  $("#setPass").value = "";
  $("#setInterval").value = s.poll_interval || "30";
  $("#settingsModal").classList.remove("hidden");
}

async function saveSettings() {
  const body = {
    router_host: $("#setHost").value.trim() || "192.168.0.1",
    router_user: $("#setUser").value.trim() || "admin",
    poll_interval: String($("#setInterval").value || 30),
  };
  if ($("#setPass").value) body.router_password = $("#setPass").value;
  try {
    await api("/api/settings", { method: "POST", body: JSON.stringify(body) });
    toast("Настройки сохранены");
    $("#settingsModal").classList.add("hidden");
    await loadSnapshot();
  } catch (err) { toast("Не удалось сохранить"); }
}

/* --------------------------------------------------------------------- тема */
function initTheme() {
  const saved = localStorage.getItem("theme") || "dark";
  document.documentElement.dataset.theme = saved;
}
function toggleTheme() {
  const next = document.documentElement.dataset.theme === "dark" ? "light" : "dark";
  document.documentElement.dataset.theme = next;
  localStorage.setItem("theme", next);
  document.querySelector('meta[name="theme-color"]').setAttribute("content", next === "dark" ? "#0b1020" : "#eef2f9");
  drawChart();
}

/* --------------------------------------------------------------- обработчики */
function bind() {
  $("#search").addEventListener("input", (e) => { state.search = e.target.value; renderDevices(); });
  $("#sortSelect").addEventListener("change", (e) => { state.sort = e.target.value; renderDevices(); });
  $("#btnSortDir").addEventListener("click", (e) => {
    state.dir = state.dir === "desc" ? "asc" : "desc";
    e.target.textContent = state.dir === "desc" ? "↓" : "↑";
    renderDevices();
  });
  $("#filterChips").addEventListener("click", (e) => {
    const btn = e.target.closest("[data-filter]");
    if (!btn) return;
    state.filter = btn.dataset.filter;
    renderChips();
    renderDevices();
  });
  $("#devBody").addEventListener("click", (e) => {
    const detail = e.target.closest("[data-detail]");
    if (detail) { openDevice(detail.dataset.detail); return; }
    const btn = e.target.closest("[data-note]");
    if (btn) openNote(btn.dataset.note);
  });
  $$("table.devices th[data-col]").forEach((th) => th.addEventListener("click", () => {
    const col = th.dataset.col;
    if (col === "status" || col === "mac") return;
    state.sort = col;
    $("#sortSelect").value = col;
    renderDevices();
  }));

  $("#btnRefresh").addEventListener("click", async () => {
    toast("Обновляю…", 1200);
    try { await api("/api/refresh", { method: "POST", body: "{}" }); } catch (e) {}
    await loadSnapshot();
    await loadHistory();
  });
  $("#btnPause").addEventListener("click", async () => {
    const paused = state.settings.paused === "1" ? "0" : "1";
    await api("/api/settings", { method: "POST", body: JSON.stringify({ paused }) });
    state.settings.paused = paused;
    updateStatusPill();
    if (paused === "1") { clearTimeout(state.timer); toast("Опрос приостановлен — панель роутера свободна"); }
    else { toast("Опрос возобновлён"); loadSnapshot(); }
  });
  $("#btnTheme").addEventListener("click", toggleTheme);
  $("#btnSettings").addEventListener("click", openSettings);

  $("#deviceClose").addEventListener("click", closeDevice);
  $("#deviceCloseBottom").addEventListener("click", closeDevice);
  $("#deviceEditNote").addEventListener("click", () => {
    const mac = state.currentDevice;
    closeDevice();
    if (mac) openNote(mac);
  });
  $("#deviceCopyJson").addEventListener("click", copyDeviceJson);

  $("#noteCancel").addEventListener("click", () => $("#noteModal").classList.add("hidden"));
  $("#noteSave").addEventListener("click", () => saveNote(false));
  $("#noteDelete").addEventListener("click", () => saveNote(true));
  $("#settingsCancel").addEventListener("click", () => $("#settingsModal").classList.add("hidden"));
  $("#settingsSave").addEventListener("click", saveSettings);

  $("#ifaceSelect").addEventListener("change", (e) => { state.chartIface = e.target.value; loadHistory(); });
  $("#rangeSelect").addEventListener("change", (e) => { state.chartRange = parseInt(e.target.value, 10); loadHistory(); });

  $("#btnExport").addEventListener("click", async () => {
    const data = await api("/api/export");
    const blob = new Blob([JSON.stringify(data, null, 2)], { type: "application/json" });
    const a = document.createElement("a");
    a.href = URL.createObjectURL(blob);
    a.download = "home-lan-notes.json";
    a.click();
    URL.revokeObjectURL(a.href);
  });
  $("#btnImport").addEventListener("change", async (e) => {
    const file = e.target.files[0];
    if (!file) return;
    try {
      const payload = JSON.parse(await file.text());
      await api("/api/import", { method: "POST", body: JSON.stringify(payload) });
      toast("Заметки импортированы");
      await loadSnapshot();
    } catch (err) { toast("Не удалось импортировать"); }
  });

  $$(".modal").forEach((m) => m.addEventListener("click", (e) => {
    if (e.target === m) m.classList.add("hidden");
  }));
  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape") { $$(".modal").forEach((m) => m.classList.add("hidden")); state.currentDevice = null; }
    if (e.key === "Enter" && !$("#noteModal").classList.contains("hidden") && e.target.id === "noteName") saveNote(false);
  });
  window.addEventListener("resize", drawChart);

  // установка как приложение
  let deferred = null;
  window.addEventListener("beforeinstallprompt", (e) => {
    e.preventDefault(); deferred = e;
    $("#btnInstall").classList.remove("hidden");
  });
  $("#btnInstall").addEventListener("click", async () => {
    if (!deferred) return;
    deferred.prompt();
    await deferred.userChoice;
    deferred = null;
    $("#btnInstall").classList.add("hidden");
  });
}

/* ---------------------------------------------------------------------- старт */
async function init() {
  initTheme();
  bind();
  if ("serviceWorker" in navigator) {
    try {
      navigator.serviceWorker.register("sw.js").catch(() => {});
    } catch (e) {
      /* в файловом режиме (Android-приложение) service worker недоступен */
    }
  }
  await loadSnapshot();
  await loadEvents();
  await loadHistory();
  state.historyTimer = setInterval(() => {
    loadEvents();
    if (state.chartIface) loadHistory();
  }, 30000);
}

init();
