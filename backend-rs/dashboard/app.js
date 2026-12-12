// SkyBz dashboard. Plain JavaScript, no build step, served by the backend. Talks only to the backend's admin API with
// the token the user typed in (kept in localStorage). Every change is sent with X-Operator / X-Source: dashboard so
// it lands in the audit log under the user's name.
"use strict";

// --- small helpers -------------------------------------------------------------------------------------------------

const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => [...root.querySelectorAll(sel)];

class Raw { constructor(s) { this.s = s; } }
const raw = (s) => new Raw(s);
const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);
function toHtml(v) {
  if (v instanceof Raw) return v.s;
  if (Array.isArray(v)) return v.map(toHtml).join("");
  if (v === null || v === undefined || v === false) return "";
  return esc(v);
}
/** Tagged template: interpolated values are escaped unless wrapped in raw() or produced by html``. */
function html(strs, ...vals) {
  let out = strs[0];
  vals.forEach((v, i) => { out += toHtml(v) + strs[i + 1]; });
  return raw(out);
}
const put = (el, r) => { if (el) el.innerHTML = r.s; };

function coins(n, sign = false) {
  if (n === null || n === undefined || Number.isNaN(n)) return "—";
  const s = n < 0 ? "-" : sign && n > 0 ? "+" : "";
  const a = Math.abs(n);
  for (const [div, suf] of [[1e9, "B"], [1e6, "M"], [1e3, "K"]]) {
    if (a >= div) {
      const v = a / div;
      return s + (v < 10 ? v.toFixed(2) : v < 100 ? v.toFixed(1) : v.toFixed(0)) + suf;
    }
  }
  return s + (a < 100 && a % 1 ? a.toFixed(1) : Math.round(a));
}
function parseCoins(text) {
  let t = String(text || "").trim().toLowerCase().replace(/[,_\s]/g, "");
  if (!t) return null;
  let mult = 1;
  const last = t[t.length - 1];
  if ("kmb".includes(last)) { mult = { k: 1e3, m: 1e6, b: 1e9 }[last]; t = t.slice(0, -1); }
  const v = Number(t);
  return Number.isFinite(v) ? Math.round(v * mult) : null;
}
/** Exact price on the 0.1 grid, e.g. 8,888.6. */
const price = (v) => (v === null || v === undefined ? "—" : v.toLocaleString("en-US", { minimumFractionDigits: 0, maximumFractionDigits: 1 }));
const pct = (v, d = 1) => (v === null || v === undefined ? "—" : (v * 100).toFixed(d) + "%");
const int = (v) => (v === null || v === undefined ? "—" : Math.round(v).toLocaleString("en-US"));
function duration(ms) {
  let s = Math.max(0, Math.floor((ms || 0) / 1000));
  const d = Math.floor(s / 86400); s -= d * 86400;
  const h = Math.floor(s / 3600); s -= h * 3600;
  const m = Math.floor(s / 60); s -= m * 60;
  if (d) return `${d}d ${h}h`;
  if (h) return `${h}h ${m}m`;
  if (m) return `${m}m ${s}s`;
  return `${s}s`;
}
const ago = (ms) => (ms ? duration(Date.now() - ms) + " ago" : "—");
const clock = (ms) => new Date(ms).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
const dateTime = (ms) => new Date(ms).toLocaleString([], { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" });
const pretty = (id) => String(id || "?").split("_").map((w) => w.charAt(0) + w.slice(1).toLowerCase()).join(" ");
const signClass = (v) => (v > 0 ? "pos" : v < 0 ? "neg" : "");
function realized(f) {
  if (!f.boughtItems) return 0;
  return f.soldCoins - f.soldItems * (f.boughtCoins / f.boughtItems);
}

let toastTimer;
function toast(msg, kind = "ok") {
  const t = $("#toast");
  t.textContent = msg;
  t.className = "toast " + kind;
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.hidden = true; }, kind === "bad" ? 6000 : 3000);
}

// --- state & API ---------------------------------------------------------------------------------------------------

const S = {
  token: localStorage.getItem("skybz.token") || "",
  operator: localStorage.getItem("skybz.operator") || "dashboard",
  view: "overview",
  orders: null,
  health: null,
  profit: null,
  profitAt: 0,
  flips: null,
  flipsAt: 0,
  flipFilter: "",
  flipEligible: true,
  flipSort: { key: "score", dir: -1 },
  history: null,
  risk: null,
  notices: [],
  noticeSeq: 0,
  noticeBoot: null,
  logs: [],
  logSeq: 0,
  logLevel: "INFO",
  logFilter: "",
  logsPaused: false,
  logTab: "logs",
  audit: null,
  market: null,
  online: null,
  productIds: [],
};

class ApiError extends Error {
  constructor(status, message) { super(message); this.status = status; }
}

async function api(path, { method = "GET", body } = {}) {
  const headers = { "X-Admin-Token": S.token };
  if (method !== "GET") {
    headers["X-Operator"] = S.operator.replace(/[^\x20-\x7e]/g, "").slice(0, 60) || "dashboard";
    headers["X-Source"] = "dashboard";
  }
  if (body !== undefined) headers["Content-Type"] = "application/json";
  let res;
  try {
    res = await fetch(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body), cache: "no-store" });
  } catch (e) {
    setOnline(false);
    throw new ApiError(0, "backend unreachable");
  }
  setOnline(true);
  let data = null;
  try { data = await res.json(); } catch (_) { /* empty body */ }
  if (res.status === 401) { showLogin("The admin token was refused. Enter it again."); throw new ApiError(401, "unauthorized"); }
  if (!res.ok) throw new ApiError(res.status, (data && data.message) || `HTTP ${res.status}`);
  return data;
}

function setOnline(ok) {
  if (S.online === ok) return;
  S.online = ok;
  const c = $("#conn");
  c.textContent = ok ? "CONNECTED" : "OFFLINE";
  c.className = "pill " + (ok ? "ok" : "bad");
}

// --- login ---------------------------------------------------------------------------------------------------------

function showLogin(err) {
  S.token = "";
  localStorage.removeItem("skybz.token");
  $("#app").hidden = true;
  $("#login").hidden = false;
  $("#login-name").value = S.operator === "dashboard" ? "" : S.operator;
  const e = $("#login-error");
  e.hidden = !err;
  e.textContent = err || "";
  $("#login-token").focus();
}

$("#login-form").addEventListener("submit", async (ev) => {
  ev.preventDefault();
  S.token = $("#login-token").value.trim();
  S.operator = $("#login-name").value.trim() || "dashboard";
  try {
    await api("/api/v1/orders");
  } catch (e) {
    if (e.status !== 401) { const el = $("#login-error"); el.hidden = false; el.textContent = e.message; }
    return;
  }
  localStorage.setItem("skybz.token", S.token);
  localStorage.setItem("skybz.operator", S.operator);
  $("#login-token").value = "";
  start();
});

// --- confirm dialog ------------------------------------------------------------------------------------------------

function confirmBox({ title, body, ok = "Confirm", danger = true, reason = false }) {
  const d = $("#confirm");
  $("#confirm-title").textContent = title;
  put($("#confirm-body"), body instanceof Raw ? body : html`<p>${body}</p>`);
  $("#confirm-reason-row").hidden = !reason;
  $("#confirm-reason").value = "";
  const b = $("#confirm-ok");
  b.textContent = ok;
  b.className = danger ? "danger" : "primary";
  d.returnValue = "";
  d.showModal();
  return new Promise((resolve) => {
    d.addEventListener("close", () => resolve(d.returnValue === "ok" ? { reason: $("#confirm-reason").value.trim() } : null), { once: true });
  });
}

// --- routing & loop ------------------------------------------------------------------------------------------------

const VIEWS = { overview: viewOverview, flips: viewFlips, orders: viewOrders, history: viewHistory, profit: viewProfit, config: viewConfig, logs: viewLogs };
const TITLES = { overview: "Overview", flips: "Flips", orders: "Orders", history: "History", profit: "Profit", config: "Config", logs: "Logs" };

function route() {
  const v = (location.hash || "#overview").slice(1);
  S.view = VIEWS[v] ? v : "overview";
  $$("#nav a").forEach((a) => a.classList.toggle("active", a.dataset.view === S.view));
  $("#crumb").textContent = "/ " + TITLES[S.view];
  closeDrawer();
  untip();
  $("#main").innerHTML = "";
  $("#main").scrollTop = 0;
  S.built = null;
  render(true);
}
window.addEventListener("hashchange", route);

async function refresh() {
  try {
    const [orders, health] = await Promise.all([api("/api/v1/orders"), api("/health")]);
    S.orders = orders;
    S.health = health;
    await pollNotices();
    const now = Date.now();
    if ((S.view === "overview" || S.view === "profit") && now - S.profitAt > 30000) {
      S.profitAt = now;
      S.profit = await api("/api/v1/profit").catch(() => null);
    }
    if (S.view === "flips" && now - S.flipsAt > 10000) await loadFlips();
    if (S.view === "logs" && !S.logsPaused) await pollLogs();
  } catch (e) {
    if (e.status === 401) return;
  }
  chrome();
  render(false);
}

async function loadFlips() {
  S.flipsAt = Date.now();
  const [flips, market] = await Promise.all([api(`/api/v1/flips?limit=5000&all=${!S.flipEligible}`), api("/api/v1/market/status")]);
  S.flips = flips;
  S.market = market.market;
  const ids = new Set([...S.productIds, ...flips.flips.map((f) => f.productId)]);
  S.productIds = [...ids].sort();
}

async function pollNotices() {
  const r = await api(`/api/v1/notices?since=${S.noticeBoot === null ? 0 : S.noticeSeq}`);
  if (r.boot !== S.noticeBoot) { S.noticeBoot = r.boot; S.notices = []; }
  for (const n of r.notices) S.notices.push(n);
  S.notices = S.notices.slice(-200);
  S.noticeSeq = r.last;
}

function chrome() {
  const o = S.orders, h = S.health;
  if (!o || !h) return;
  const c = o.manager.control;
  const p = $("#mode-pill");
  if (c.killed) { p.textContent = "KILLED"; p.className = "pill bad"; }
  else { p.textContent = c.mode.toUpperCase(); p.className = "pill " + (c.mode === "running" ? "ok" : c.mode === "paused" || c.mode === "liquidating" ? "warn" : ""); }
  $("#nav-orders").textContent = o.manager.open.length || "";
  $("#nav-flips").textContent = S.market ? int(S.market.eligible) : "";
  const age = h.marketAgeMs;
  $("#status-left").textContent = `backend ${h.status} · db ${h.database} · market data ${age === null || age === undefined ? "none yet" : duration(age) + " old"} · v${h.version} · up ${duration(h.uptimeMs)}`;
  const r = $("#status-right");
  r.textContent = c.dryRun ? "PAPER TRADING" : "LIVE TRADING";
  r.className = c.dryRun ? "paper" : "live";
}

function render(first) {
  if (!S.orders) return;
  // Build the view's skeleton the first time it renders with data; later refreshes only update its parts.
  const build = first || S.built !== S.view;
  S.built = S.view;
  VIEWS[S.view](build);
}

let loop;
function start() {
  $("#login").hidden = true;
  $("#app").hidden = false;
  S.online = null;
  clearInterval(loop);
  route();
  refresh();
  loop = setInterval(refresh, 5000);
}

// --- actions -------------------------------------------------------------------------------------------------------

async function control(action, extra = {}) {
  try {
    const r = await api("/api/v1/control", { method: "POST", body: { action, ...extra } });
    S.orders.manager.control = r.control;
    toast(action === "dryRun" ? (r.control.dryRun ? "Back to paper trading" : "LIVE trading on: press Start when ready") : `Done: ${r.control.killed ? "KILLED" : r.control.mode}`);
  } catch (e) {
    toast(e.message, "bad");
  }
  refresh();
}

const ACTIONS = {
  logout() { clearInterval(loop); showLogin(); },
  start: () => control("start"),
  pause: () => control("pause"),
  stop: () => control("stop"),
  liquidate: () => control("liquidate"),
  async kill() {
    const r = await confirmBox({
      title: "Kill switch",
      body: "This cancels every open order, claims everything filled, and blocks all trading until the kill switch is reset.",
      ok: "Kill everything",
      reason: true,
    });
    if (r) control("kill", { reason: r.reason || `kill switch from the dashboard by ${S.operator}` });
  },
  async resetKill() {
    const r = await confirmBox({ title: "Reset the kill switch", body: "SkyBz stays stopped until you start it.", ok: "Reset", danger: false });
    if (r) control("resetKill");
  },
  async goLive() {
    const r = await confirmBox({
      title: "Go live",
      body: "SkyBz will place real Bazaar orders with your real coins through the in-game executor, starting with the conservative live limits (10M budget, 3 orders, 1 new flip at a time). Automating the game breaks Hypixel's rules and can get the account banned or wiped. Press Start afterwards to begin.",
      ok: "Switch to live",
    });
    if (r) control("dryRun", { value: false, reason: `live trading switched on from the dashboard by ${S.operator}` });
  },
  goPaper: () => control("dryRun", { value: true }),
  resumeExecutor: async () => {
    const r = await confirmBox({ title: "Resume the executor", body: "Check Manage Orders in game first: the fault means SkyBz could not tell what happened to an order. An order it was placing is treated as not placed.", ok: "Resume", danger: false });
    if (r) control("resumeExecutor");
  },
  async cancelFlip(el) {
    const id = el.dataset.id;
    const r = await confirmBox({ title: "Stop buying", body: `Cancel the buy order for ${pretty(el.dataset.product)}? Anything already bought is still sold.`, ok: "Stop buying", danger: false });
    if (!r) return;
    try { await api(`/api/v1/flips/${encodeURIComponent(id)}/cancel`, { method: "POST" }); toast("Buying stopped"); } catch (e) { toast(e.message, "bad"); }
    refresh();
  },
  product(el) { openProduct(el.dataset.product); },
  closeDrawer,
  sort(el) {
    const k = el.dataset.sort;
    S.flipSort = S.flipSort.key === k ? { key: k, dir: -S.flipSort.dir } : { key: k, dir: k === "productId" || k === "cycleHours" || k === "risk" ? 1 : -1 };
    viewFlips(false, false);
  },
  async listAdd(el) { await editList(el.dataset.list, "add", el.dataset.product); },
  async listRemove(el) { await editList(el.dataset.list, "remove", el.dataset.product); },
  logTab(el) { S.logTab = el.dataset.tab; viewLogs(true); },
  logPause() { S.logsPaused = !S.logsPaused; viewLogs(true); },
  toggleTable(el) { const t = $("#" + el.dataset.target); t.hidden = !t.hidden; el.textContent = t.hidden ? "Show table" : "Hide table"; },
};

document.addEventListener("click", (ev) => {
  const el = ev.target.closest("[data-action]");
  if (!el || el.disabled) return;
  const fn = ACTIONS[el.dataset.action];
  if (fn) { ev.preventDefault(); fn(el); }
});
document.addEventListener("keydown", (ev) => { if (ev.key === "Escape") closeDrawer(); });

// --- overview ------------------------------------------------------------------------------------------------------

function executorLine(c) {
  const x = S.orders.executor;
  if (!x) return "";
  const parts = [];
  if (x.connected) parts.push(`in game as ${x.player || "?"} · ${String(x.mode).toUpperCase()}`);
  else parts.push(x.lastSeen ? `not connected (last seen ${ago(x.lastSeen)})` : "not connected: start Minecraft with the SkyBz mod and set the executor to Assist or Auto");
  if (x.connected && x.purse != null) parts.push(`purse ${coins(x.purse)}`);
  if (x.connected && x.cookie === false) parts.push("NO COOKIE BUFF");
  if (x.queued) parts.push(`${x.queued} queued`);
  if (x.message && x.connected) parts.push(x.message);
  return html`
    <div class="exec-line ${x.fault ? "fault" : ""}">
      <span class="label">Executor</span>
      <span class="muted">${parts.join(" · ")}</span>
      ${x.fault ? html`<span class="bad">FAULT: ${x.fault}</span>` : ""}
      <span class="spacer"></span>
      ${x.fault ? html`<button data-action="resumeExecutor">Resume executor</button>` : ""}
      ${c.dryRun
        ? html`<button class="danger" data-action="goLive" ${!x.ready || c.mode !== "stopped" ? raw("disabled") : ""} title="Needs: stopped, no open flips, executor connected">Go live…</button>`
        : html`<button data-action="goPaper">Back to paper</button>`}
    </div>`;
}

function controlBanner(c) {
  const state = c.killed ? "killed" : c.mode;
  const label = c.killed ? "KILL SWITCH ON" : { running: "Running", paused: "Paused: selling only, opening nothing new", liquidating: "Liquidating: buying nothing, selling everything above break-even, then stopping", stopped: "Stopped: not touching orders" }[c.mode];
  return html`
    <div class="card banner ${c.killed ? "killbox" : ""}">
      <span class="state"><span class="dot ${state}"></span>${label}</span>
      ${c.killed ? html`<span class="muted">${c.killReason || ""} · ${ago(c.killedAt)}</span>` : ""}
      <span class="spacer"></span>
      ${c.killed
        ? html`<button class="primary" data-action="resetKill">Reset kill switch</button>`
        : html`
          <button class="primary" data-action="start" ${c.mode === "running" ? raw("disabled") : ""}>Start</button>
          <button data-action="pause" ${c.mode === "paused" ? raw("disabled") : ""}>Pause</button>
          <button data-action="liquidate" title="Buy nothing more, sell everything (still above break-even) and collect it, then stop" ${c.mode === "liquidating" ? raw("disabled") : ""}>Liquidate</button>
          <button data-action="stop" ${c.mode === "stopped" ? raw("disabled") : ""}>Stop</button>`}
      <button class="danger" data-action="kill" ${c.killed ? raw("disabled") : ""}>Kill switch</button>
      ${executorLine(c)}
    </div>`;
}

function tile(k, v, s, cls = "") {
  return html`<div class="tile"><div class="k">${k}</div><div class="v ${cls}">${v}</div><div class="s">${s}</div></div>`;
}

function viewOverview(first) {
  const m = S.orders.manager, p = S.orders.paper, c = m.control;
  const w = (S.profit && S.profit.windows) || {};
  const day = w.day || {}, week = w.week || {}, all = w.all || {};
  const gain = p.equity - p.startedWith;
  if (first) {
    put($("#main"), html`
      <div id="ov-banner"></div>
      <div class="tiles section" id="ov-tiles"></div>
      <div class="grid2 section">
        <div>
          <div class="card"><div class="chart-title"><h2 class="label">Equity, last 7 days (${S.orders.paper.live ? "live" : "paper"})</h2><span class="dim" id="ov-eq-note"></span></div><div class="chart" id="ov-equity"></div></div>
          <div class="section"><h2>Open flips</h2><div id="ov-open"></div></div>
        </div>
        <div class="card"><h2 class="label">Activity</h2><div class="feed" id="ov-feed"></div></div>
      </div>`);
  }
  put($("#ov-banner"), controlBanner(c));
  put($("#ov-tiles"), html`
    ${tile("Equity", coins(p.equity), html`<span class="${signClass(gain)}">${coins(gain, true)}</span> since start (${coins(p.startedWith)})`)}
    ${tile("Purse", coins(p.purse), `${coins(p.locked)} in buy orders`)}
    ${tile("Committed", coins(m.committed), `of ${coins(m.risk.budgetCap)} budget`)}
    ${tile("Order slots", `${m.slotsUsed} / ${m.slots}`, `${m.open.length} open flips`)}
    ${tile("Profit today", coins(day.profit, true), `${day.flips || 0} flips sold`, signClass(day.profit))}
    ${tile("Profit 7 days", coins(week.profit, true), `${week.flips || 0} flips`, signClass(week.profit))}
    ${tile("Win rate", all.flips ? Math.round((all.wins / all.flips) * 100) + "%" : "—", `${all.flips || 0} flips all time`)}
    ${tile("Placed today", coins(m.placedToday), `of ${coins(m.risk.dailyBuyCap)} daily cap`)}`);
  const eq = (S.profit && S.profit.equity) || [];
  lineChart($("#ov-equity"), eq.map((x) => ({ t: x.at, v: x.total })), { height: 200, empty: "Equity is recorded every 5 minutes while the backend runs. Check back soon." });
  $("#ov-eq-note").textContent = eq.length ? `${eq.length} snapshots` : "";
  put($("#ov-open"), openTable(m.open.slice(0, 12), true));
  put($("#ov-feed"), feedItems(S.notices.slice().reverse().slice(0, 60)));
}

function feedItems(list) {
  if (!list.length) return html`<div class="empty">Nothing yet. Openings, fills, sales and control changes appear here.</div>`;
  return html`${list.map((n) => html`
    <div class="item ${n.kind}"><span class="when">${clock(n.at)}</span>${n.productId ? html`<a href="#" data-action="product" data-product="${n.productId}">${pretty(n.productId)}</a>: ` : ""}${n.message}
    ${n.kind === "sold" || n.kind === "stopLoss" ? html` <b class="${signClass(n.coins)}">${coins(n.coins, true)}</b>` : ""}</div>`)}`;
}

// --- orders --------------------------------------------------------------------------------------------------------

const STATE_LABEL = { buying: "Buying", selling: "Selling", done: "Done" };

function openTable(list, compact) {
  if (!list.length) return html`<div class="card empty">No open flips.${S.orders.manager.control.mode !== "running" ? " Press Start to begin paper trading." : ""}</div>`;
  const rows = list.map((f) => {
    const b = f.buy;
    const s = f.sells.filter((x) => x.state === "open" || x.state === "placing").slice(-1)[0];
    const sold = f.sells.reduce((a, x) => a + x.filled, 0);
    return html`<tr class="click" data-action="product" data-product="${f.productId}">
      <td>${pretty(f.productId)}${f.stopLoss ? html` <span class="tag bad">stop-loss</span>` : ""}${f.stopBuying ? html` <span class="tag warn">buying stopped</span>` : ""}</td>
      <td>${STATE_LABEL[f.state] || f.state}</td>
      <td class="num">${price(b.price)}</td>
      <td class="num"><progress max="${b.amount}" value="${b.filled}"></progress> ${int(b.filled)}/${int(b.amount)}</td>
      <td class="num">${s ? price(s.price) : f.held ? html`<span class="dim">${int(f.held)} held</span>` : "—"}</td>
      <td class="num">${f.boughtItems ? html`<progress max="${f.boughtItems}" value="${sold}"></progress> ${int(sold)}/${int(f.boughtItems)}` : "—"}</td>
      ${compact ? "" : html`<td class="num">${b.reprices + f.sells.reduce((a, x) => a + x.reprices, 0)}</td><td class="num">${coins(f.expectedProfit, true)}</td><td class="num">${duration(Date.now() - f.openedAt)}</td>
      <td>${f.state === "buying" && !f.stopBuying ? html`<button class="small" data-action="cancelFlip" data-id="${f.id}" data-product="${f.productId}">Stop buying</button>` : ""}</td>`}
    </tr>`;
  });
  return html`<div class="table-wrap"><table><thead><tr><th>Product</th><th>State</th><th class="num">Buy at</th><th class="num">Bought</th><th class="num">Sell at</th><th class="num">Sold</th>
    ${compact ? "" : html`<th class="num">Reprices</th><th class="num">Expected</th><th class="num">Open for</th><th></th>`}</tr></thead><tbody>${rows}</tbody></table></div>`;
}

function viewOrders(first) {
  const m = S.orders.manager;
  if (first) put($("#main"), html`<div id="or-banner"></div><div class="section"><h2>Open flips <span class="dim" id="or-sum"></span></h2><div id="or-table"></div></div>`);
  put($("#or-banner"), controlBanner(m.control));
  $("#or-sum").textContent = `${m.open.length} open · ${m.slotsUsed}/${m.slots} slots · ${coins(m.committed)} committed`;
  // Don't redraw under the user's pointer (a click in progress would be lost).
  if (first || !$("#or-table").matches(":hover")) put($("#or-table"), openTable(m.open, false));
}

// --- history -------------------------------------------------------------------------------------------------------

async function viewHistory(first) {
  if (first) {
    put($("#main"), html`<div class="section"><h2>Finished flips <span class="dim">(newest first, up to 200)</span></h2><div id="hi-table"><div class="empty">Loading…</div></div></div>`);
  }
  if (!first && S.history && Date.now() - S.historyAt < 30000) return;
  S.historyAt = Date.now();
  try { S.history = await api("/api/v1/orders/history?limit=200"); } catch (e) { return toast(e.message, "bad"); }
  const list = S.history.flips;
  if (!list.length) return put($("#hi-table"), html`<div class="card empty">No finished flips yet.</div>`);
  const rows = list.map((f) => {
    const pnl = realized(f);
    const cost = f.boughtItems ? f.boughtCoins / f.boughtItems : 0;
    const sellAvg = f.soldItems ? f.soldCoins / f.soldItems : 0;
    return html`<tr class="click ${f.boughtItems ? "" : "off"}" data-action="product" data-product="${f.productId}">
      <td>${dateTime(f.closedAt)}</td><td>${pretty(f.productId)}</td><td>${f.closeReason || ""}</td>
      <td class="num">${int(f.boughtItems)}</td><td class="num">${f.boughtItems ? coins(cost) : "—"}</td><td class="num">${f.soldItems ? coins(sellAvg) : "—"}</td>
      <td class="num ${signClass(pnl)}">${f.boughtItems ? coins(pnl, true) : "—"}</td><td class="num">${coins(f.expectedProfit, true)}</td><td class="num">${duration(f.closedAt - f.openedAt)}</td></tr>`;
  });
  put($("#hi-table"), html`<div class="table-wrap"><table><thead><tr><th>Closed</th><th>Product</th><th>Why</th><th class="num">Items</th><th class="num">Avg buy</th><th class="num">Avg sell (after tax)</th><th class="num">Profit</th><th class="num">Expected</th><th class="num">Took</th></tr></thead><tbody>${rows}</tbody></table></div>`);
}

// --- flips ---------------------------------------------------------------------------------------------------------

const FLIP_COLS = [
  ["productId", "Product", false],
  ["buyAt", "Buy at", true],
  ["sellAt", "Sell at", true],
  ["margin", "Margin", true],
  ["quantity", "Qty", true],
  ["cycleHours", "Cycle", true],
  ["profitPerHour", "Profit/h", true],
  ["profitPerCoinHour", "Per coin/h", true],
  ["risk", "Risk", true],
  ["score", "Score", true],
];

async function viewFlips(first, auto = true) {
  if (first) {
    put($("#main"), html`
      <div class="row">
        <input type="search" id="fl-search" placeholder="Filter products…" value="${S.flipFilter}" aria-label="Filter products">
        <label class="inline"><input type="checkbox" id="fl-eligible" ${S.flipEligible ? raw("checked") : ""}> Eligible only</label>
        <span class="spacer"></span><span class="dim" id="fl-meta"></span>
      </div>
      <div class="section" id="fl-table"><div class="empty">Loading…</div></div>`);
    $("#fl-search").addEventListener("input", (e) => { S.flipFilter = e.target.value; viewFlips(false, false); });
    $("#fl-eligible").addEventListener("change", async (e) => {
      S.flipEligible = e.target.checked;
      try { await loadFlips(); } catch (err) { return toast(err.message, "bad"); }
      viewFlips(false, false);
    });
    if (!S.flips || Date.now() - S.flipsAt > 10000) {
      try { await loadFlips(); } catch (e) { return toast(e.message, "bad"); }
    }
  }
  if (!S.flips) return;
  // Rows must not move under the pointer: a refresh waits until it leaves the table (sorting and filtering still redraw).
  if (!first && auto && $("#fl-table").matches(":hover")) return;
  const q = S.flipFilter.trim().toUpperCase().replace(/ /g, "_");
  const { key, dir } = S.flipSort;
  const list = S.flips.flips
    .filter((f) => (!S.flipEligible || f.eligible) && (!q || f.productId.includes(q)))
    .sort((a, b) => (a[key] < b[key] ? -1 : a[key] > b[key] ? 1 : 0) * dir);
  const mk = S.market || {};
  $("#fl-meta").textContent = `${list.length} shown · ${int(mk.eligible)} eligible of ${int(mk.scored)} scored (${int(mk.products)} products) · data ${ago(S.flips.lastUpdated)}`;
  const active = new Set(S.orders.manager.open.map((f) => f.productId));
  const head = FLIP_COLS.map(([k, label, num]) => html`<th class="${num ? "num" : ""}" data-action="sort" data-sort="${k}" aria-sort="${key === k ? (dir > 0 ? "ascending" : "descending") : "none"}">${label}${key === k ? html` <span class="arrow">${dir > 0 ? "▲" : "▼"}</span>` : ""}</th>`);
  const rows = list.slice(0, 300).map((f) => html`<tr class="click ${f.eligible ? "" : "off"}" data-action="product" data-product="${f.productId}">
    <td>${pretty(f.productId)}${active.has(f.productId) ? html` <span class="tag">trading</span>` : ""}${(f.flags || []).map((x) => html` <span class="tag ${x.risk >= 0.3 ? "bad" : "warn"}" title="${x.reason}">${x.kind}</span>`)}</td>
    <td class="num">${coins(f.buyAt)}</td><td class="num">${coins(f.sellAt)}</td><td class="num">${pct(f.margin)}</td><td class="num">${int(f.quantity)}</td>
    <td class="num">${f.cycleHours.toFixed(2)}h</td><td class="num">${coins(f.profitPerHour)}</td><td class="num">${pct(f.profitPerCoinHour, 2)}</td>
    <td class="num">${pct(f.risk, 0)}</td><td class="num">${coins(f.score)}</td></tr>`);
  put($("#fl-table"), list.length
    ? html`<div class="table-wrap"><table><thead><tr>${head}</tr></thead><tbody>${rows}</tbody></table></div>`
    : html`<div class="card empty">No products match.</div>`);
}

// --- product drawer ------------------------------------------------------------------------------------------------

function closeDrawer() { $("#drawer").hidden = true; }

async function openProduct(id) {
  const d = $("#drawer");
  d.hidden = false;
  put(d, html`<div class="empty">Loading ${pretty(id)}…</div>`);
  let p, risk;
  try { [p, risk] = await Promise.all([api(`/api/v1/products/${encodeURIComponent(id)}`), api("/api/v1/config/risk")]); }
  catch (e) { return put(d, html`<div class="row"><h2>${pretty(id)}</h2><span class="spacer"></span><button class="ghost" data-action="closeDrawer">Close</button></div><p class="error">${e.message}</p>`); }
  const f = p.flip, h = p.history || {};
  const black = risk.blacklist.includes(id), white = risk.whitelist.includes(id);
  const levels = (ls) => ls.length
    ? html`<table><thead><tr><th class="num">Price</th><th class="num">Items</th><th class="num">Orders</th></tr></thead><tbody>${ls.slice(0, 10).map((l) => html`<tr><td class="num">${price(l.price)}</td><td class="num">${int(l.amount)}</td><td class="num">${l.orders}</td></tr>`)}</tbody></table>`
    : html`<div class="empty">none</div>`;
  const flip = S.orders.manager.open.find((x) => x.productId === id);
  put(d, html`
    <div class="row"><h2>${pretty(id)}</h2><code>${id}</code><span class="spacer"></span><button class="ghost" data-action="closeDrawer" aria-label="Close">Close</button></div>
    <div class="row section">
      ${f ? (f.eligible ? html`<span class="tag">eligible</span>` : html`<span class="tag warn">not eligible</span>`) : html`<span class="tag warn">not scored</span>`}
      ${flip ? html`<span class="tag">trading: ${STATE_LABEL[flip.state]}</span>` : ""}
      <span class="spacer"></span>
      <button class="small" data-action="${black ? "listRemove" : "listAdd"}" data-list="blacklist" data-product="${id}">${black ? "Remove from blacklist" : "Blacklist"}</button>
      <button class="small" data-action="${white ? "listRemove" : "listAdd"}" data-list="whitelist" data-product="${id}">${white ? "Remove from whitelist" : "Whitelist"}</button>
    </div>
    ${f ? html`
      <div class="section"><h2>Flip</h2><dl class="kv">
        <dt>Buy order at</dt><dd>${price(f.buyAt)} <span class="dim">(best ${price(f.bestBid)})</span></dd>
        <dt>Sell offer at</dt><dd>${price(f.sellAt)} <span class="dim">(best ${price(f.bestAsk)})</span></dd>
        <dt>Profit per item</dt><dd>${coins(f.netPerItem, true)} (${pct(f.margin)} after tax)</dd>
        <dt>Quantity</dt><dd>${int(f.quantity)} items, ${coins(f.capital)} in</dd>
        <dt>Fill time</dt><dd>buy ${f.buyHours.toFixed(2)}h + sell ${f.sellHours.toFixed(2)}h = ${f.cycleHours.toFixed(2)}h</dd>
        <dt>Flow</dt><dd>${int(f.instaSellsPerHour)}/h instant-sells, ${int(f.instaBuysPerHour)}/h instant-buys</dd>
        <dt>Our share</dt><dd>${pct(f.bidShare, 0)} buy side (${f.bidCompetitors} near top), ${pct(f.askShare, 0)} sell side (${f.askCompetitors} near top)</dd>
        <dt>Queue ahead</dt><dd>${int(f.bidQueueAhead)} buy, ${int(f.askQueueAhead)} sell</dd>
        <dt>Profit</dt><dd><b>${coins(f.profitPerHour)}/h</b>, ${coins(f.profitPerCycle)} per cycle, ${pct(f.profitPerCoinHour, 2)} per coin per hour</dd>
        <dt>Confidence · risk</dt><dd>${pct(f.confidence, 0)} · ${pct(f.risk, 0)}</dd>
      </dl></div>
      ${(f.flags || []).length || (f.rejected || []).length ? html`<div class="section"><h2>Warnings</h2>
        ${(f.flags || []).map((x) => html`<div><span class="tag ${x.risk >= 0.3 ? "bad" : "warn"}">${x.kind} ${pct(x.risk, 0)}</span> ${x.reason}</div>`)}
        ${(f.rejected || []).map((r) => html`<div><span class="tag bad">gate</span> ${r}</div>`)}</div>` : ""}` : ""}
    <div class="section"><h2>Order book</h2><div class="book"><div><h2 class="label">Buy orders</h2>${levels(p.bids)}</div><div><h2 class="label">Sell offers</h2>${levels(p.asks)}</div></div></div>
    <div class="section"><h2>Market</h2><dl class="kv">
      <dt>Instant-sells / week</dt><dd>${int(p.instaSellsWeek)}</dd><dt>Instant-buys / week</dt><dd>${int(p.instaBuysWeek)}</dd>
      <dt>Median spread 24h</dt><dd>${h.medianSpread24h === null || h.medianSpread24h === undefined ? "—" : pct(h.medianSpread24h)}</dd>
      <dt>Median price 24h · 7d</dt><dd>${coins(h.medianMid24h)} · ${coins(h.medianMid7d)}</dd>
      <dt>Top taken (per hour)</dt><dd>${(h.bidChurnPerHour || 0).toFixed(1)} buy side, ${(h.askChurnPerHour || 0).toFixed(1)} sell side</dd>
      <dt>History held</dt><dd>${(h.coverageHours || 0).toFixed(1)} hours</dd>
      <dt>Data from</dt><dd>${ago(p.lastUpdated)}</dd>
    </dl></div>`);
}

async function editList(list, op, id) {
  try {
    const cfg = await api("/api/v1/config/risk");
    const items = new Set(cfg[list]);
    if (op === "add") items.add(id); else items.delete(id);
    if (op === "remove" && list === "whitelist" && items.size === 0) {
      const ok = await confirmBox({ title: "Empty the whitelist", body: "With an empty whitelist SkyBz may trade any product.", ok: "Empty it" });
      if (!ok) return;
    }
    const r = await api("/api/v1/config/risk", { method: "PUT", body: { ...cfg, [list]: [...items] } });
    S.risk = r.risk;
    toast(`${op === "add" ? "Added to" : "Removed from"} the ${list}: ${pretty(id)}`);
    if (!$("#drawer").hidden) openProduct(id);
    if (S.view === "config") viewConfig(true);
  } catch (e) {
    toast(e.message, "bad");
  }
}

// --- profit --------------------------------------------------------------------------------------------------------

async function viewProfit(first) {
  if (first) {
    put($("#main"), html`
      <div class="tiles" id="pr-tiles"></div>
      <div class="card section"><div class="chart-title"><h2 class="label">Realized profit per day, last 30 days (${S.orders.paper.live ? "live" : "paper"})</h2>
        <span><span class="key s1"></span><span class="muted">profit</span> <span class="key neg"></span><span class="muted">loss</span>
        <button class="small ghost" data-action="toggleTable" data-target="pr-daily-table">Show table</button></span></div>
        <div class="chart" id="pr-daily"></div><div id="pr-daily-table" hidden></div>
        <p class="chart-note">Days are UTC. Only finished flips count; open flips are in equity below.</p></div>
      <div class="card section"><div class="chart-title"><h2 class="label">Equity, last 7 days (${S.orders.paper.live ? "live" : "paper"}): purse + buy orders + unsold items at today's buy price</h2>
        <button class="small ghost" data-action="toggleTable" data-target="pr-eq-table">Show table</button></div>
        <div class="chart" id="pr-equity"></div><div id="pr-eq-table" hidden></div></div>`);
    if (!S.profit || Date.now() - S.profitAt > 10000) {
      S.profitAt = Date.now();
      try { S.profit = await api("/api/v1/profit"); } catch (e) { return put($("#pr-tiles"), html`<div class="card empty">${e.message}</div>`); }
    }
  }
  const p = S.profit;
  if (!p) return;
  const w = p.windows || {};
  put($("#pr-tiles"), html`${[["day", "24 hours"], ["week", "7 days"], ["month", "30 days"], ["all", "All time"]].map(([k, label]) => {
    const x = w[k] || {};
    return tile(label, coins(x.profit, true), `${x.flips || 0} flips · ${x.flips ? Math.round((x.wins / x.flips) * 100) : 0}% won · ${coins(x.volume)} traded`, signClass(x.profit));
  })}`);
  const daily = p.daily || [];
  barChart($("#pr-daily"), daily.map((d) => ({ t: d.day, v: d.profit, n: d.flips })), { height: 220 });
  put($("#pr-daily-table"), daily.length ? html`<table><thead><tr><th>Day (UTC)</th><th class="num">Flips</th><th class="num">Profit</th></tr></thead><tbody>${daily.map((d) => html`<tr><td>${new Date(d.day).toISOString().slice(0, 10)}</td><td class="num">${d.flips}</td><td class="num ${signClass(d.profit)}">${coins(d.profit, true)}</td></tr>`)}</tbody></table>` : html`<div class="empty">No data.</div>`);
  const eq = p.equity || [];
  lineChart($("#pr-equity"), eq.map((x) => ({ t: x.at, v: x.total })), { height: 260, empty: "Equity is recorded every 5 minutes while the backend runs." });
  put($("#pr-eq-table"), eq.length ? html`<table><thead><tr><th>Time</th><th class="num">Purse</th><th class="num">Buy orders</th><th class="num">Items</th><th class="num">Total</th></tr></thead><tbody>${eq.slice(-200).reverse().map((x) => html`<tr><td>${dateTime(x.at)}</td><td class="num">${coins(x.purse)}</td><td class="num">${coins(x.locked)}</td><td class="num">${coins(x.inventory)}</td><td class="num">${coins(x.total)}</td></tr>`)}</tbody></table>` : html`<div class="empty">No data.</div>`);
}

// --- charts --------------------------------------------------------------------------------------------------------
// Hand-drawn SVG: 2px line, recessive grid, one y-axis, hover crosshair/tooltip. Bars: 4px rounded data end anchored
// at the zero baseline, 2px gaps, the whole column is the hover target.

const SVG = "http://www.w3.org/2000/svg";
function niceTicks(lo, hi, n = 4) {
  if (lo === hi) { lo -= Math.abs(lo) * 0.05 || 1; hi += Math.abs(hi) * 0.05 || 1; }
  const step0 = (hi - lo) / n;
  const mag = Math.pow(10, Math.floor(Math.log10(step0)));
  const step = [1, 2, 2.5, 5, 10].map((m) => m * mag).find((s) => s >= step0) || step0;
  const start = Math.floor(lo / step) * step;
  const ticks = [];
  for (let v = start; v <= hi + step * 0.5; v += step) ticks.push(+v.toFixed(10));
  return ticks;
}

function tip(ev, content) {
  const t = $("#tooltip");
  put(t, content);
  t.hidden = false;
  const r = t.getBoundingClientRect();
  let x = ev.clientX + 14, y = ev.clientY + 14;
  if (x + r.width > innerWidth - 8) x = ev.clientX - r.width - 14;
  if (y + r.height > innerHeight - 8) y = ev.clientY - r.height - 14;
  t.style.left = x + "px";
  t.style.top = y + "px";
}
const untip = () => { $("#tooltip").hidden = true; };

function frame(el, height, pts, includeZero) {
  const W = Math.max(320, el.clientWidth || 600), H = height;
  const m = { l: 58, r: 12, t: 10, b: 24 };
  let lo = Math.min(...pts.map((p) => p.v)), hi = Math.max(...pts.map((p) => p.v));
  if (includeZero) { lo = Math.min(lo, 0); hi = Math.max(hi, 0); }
  const ticks = niceTicks(lo, hi);
  const y0 = ticks[0], y1 = ticks[ticks.length - 1];
  const sy = (v) => m.t + (H - m.t - m.b) * (1 - (v - y0) / (y1 - y0 || 1));
  const svg = document.createElementNS(SVG, "svg");
  svg.setAttribute("viewBox", `0 0 ${W} ${H}`);
  svg.setAttribute("height", H);
  svg.setAttribute("role", "img");
  const g = document.createElementNS(SVG, "g");
  g.setAttribute("class", "axis");
  for (const v of ticks) {
    const y = sy(v);
    g.insertAdjacentHTML("beforeend", `<line class="gridline" x1="${m.l}" x2="${W - m.r}" y1="${y}" y2="${y}"></line><text x="${m.l - 6}" y="${y + 4}" text-anchor="end">${esc(coins(v))}</text>`);
  }
  svg.appendChild(g);
  return { svg, W, H, m, sy, g };
}

/** True when the chart already shows this data at this width (so a refresh doesn't redraw under the pointer). */
function unchanged(el, pts) {
  const key = `${pts.length}:${pts.length ? pts[pts.length - 1].t + "/" + pts[pts.length - 1].v : ""}:${el.clientWidth}`;
  if (el.dataset.key === key) return true;
  el.dataset.key = key;
  return false;
}

function lineChart(el, pts, { height = 200, empty = "No data." } = {}) {
  if (!el || unchanged(el, pts)) return;
  if (pts.length < 2) { put(el, html`<div class="empty">${empty}</div>`); return; }
  const f = frame(el, height, pts, false);
  const t0 = pts[0].t, t1 = pts[pts.length - 1].t;
  const sx = (t) => f.m.l + (f.W - f.m.l - f.m.r) * ((t - t0) / (t1 - t0 || 1));
  const days = (t1 - t0) > 36 * 3600e3;
  for (let i = 0; i < 5; i++) {
    const t = t0 + ((t1 - t0) * i) / 4;
    const lbl = days ? new Date(t).toLocaleDateString([], { month: "short", day: "numeric" }) : new Date(t).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
    f.g.insertAdjacentHTML("beforeend", `<text x="${sx(t)}" y="${f.H - 6}" text-anchor="${i === 0 ? "start" : i === 4 ? "end" : "middle"}">${esc(lbl)}</text>`);
  }
  const d = pts.map((p, i) => `${i ? "L" : "M"}${sx(p.t).toFixed(1)},${f.sy(p.v).toFixed(1)}`).join("");
  f.svg.insertAdjacentHTML("beforeend", `<path class="line" d="${d}"></path><line class="cross" y1="${f.m.t}" y2="${f.H - f.m.b}" visibility="hidden"></line><circle class="marker" r="4.5" visibility="hidden"></circle><rect class="hit" x="${f.m.l}" y="0" width="${f.W - f.m.l - f.m.r}" height="${f.H}"></rect>`);
  f.svg.setAttribute("aria-label", `Line chart from ${coins(pts[0].v)} to ${coins(pts[pts.length - 1].v)}`);
  const cross = f.svg.querySelector(".cross"), dot = f.svg.querySelector(".marker"), hit = f.svg.querySelector(".hit");
  hit.addEventListener("mousemove", (ev) => {
    const box = f.svg.getBoundingClientRect();
    const x = ((ev.clientX - box.left) / box.width) * f.W;
    const t = t0 + ((x - f.m.l) / (f.W - f.m.l - f.m.r)) * (t1 - t0);
    let best = pts[0];
    for (const p of pts) if (Math.abs(p.t - t) < Math.abs(best.t - t)) best = p;
    const px = sx(best.t), py = f.sy(best.v);
    cross.setAttribute("x1", px); cross.setAttribute("x2", px); cross.setAttribute("visibility", "visible");
    dot.setAttribute("cx", px); dot.setAttribute("cy", py); dot.setAttribute("visibility", "visible");
    tip(ev, html`<div class="dim">${dateTime(best.t)}</div><b>${coins(best.v)}</b>`);
  });
  hit.addEventListener("mouseleave", () => { cross.setAttribute("visibility", "hidden"); dot.setAttribute("visibility", "hidden"); untip(); });
  el.replaceChildren(f.svg);
}

function barPath(x, w, yBase, yEnd, r) {
  const h = Math.abs(yEnd - yBase);
  r = Math.min(r, h, w / 2);
  if (h < 0.5) return "";
  if (yEnd < yBase) {
    return `M${x},${yBase}V${yEnd + r}Q${x},${yEnd} ${x + r},${yEnd}H${x + w - r}Q${x + w},${yEnd} ${x + w},${yEnd + r}V${yBase}Z`;
  }
  return `M${x},${yBase}V${yEnd - r}Q${x},${yEnd} ${x + r},${yEnd}H${x + w - r}Q${x + w},${yEnd} ${x + w},${yEnd - r}V${yBase}Z`;
}

function barChart(el, items, { height = 200 } = {}) {
  if (!el || unchanged(el, items)) return;
  if (!items.length) { put(el, html`<div class="empty">No finished flips in the last 30 days yet.</div>`); return; }
  const f = frame(el, height, items, true);
  const n = Math.max(items.length, 7);
  const slot = (f.W - f.m.l - f.m.r) / n;
  const bw = Math.max(3, Math.min(36, slot - 2));
  const zero = f.sy(0);
  f.svg.insertAdjacentHTML("beforeend", `<line class="baseline" x1="${f.m.l}" x2="${f.W - f.m.r}" y1="${zero}" y2="${zero}"></line>`);
  const labelEvery = Math.ceil(items.length / 8);
  items.forEach((it, i) => {
    const x = f.m.l + i * slot + (slot - bw) / 2;
    const cls = it.v >= 0 ? "bar-pos" : "bar-neg";
    f.svg.insertAdjacentHTML("beforeend", `<rect class="hit" data-i="${i}" x="${f.m.l + i * slot}" y="${f.m.t}" width="${slot}" height="${f.H - f.m.t - f.m.b}"></rect><path class="${cls}" d="${barPath(x, bw, zero, f.sy(it.v), 4)}"></path>`);
    if (i % labelEvery === 0) {
      f.g.insertAdjacentHTML("beforeend", `<text x="${x + bw / 2}" y="${f.H - 6}" text-anchor="middle">${esc(new Date(it.t).toLocaleDateString([], { month: "short", day: "numeric", timeZone: "UTC" }))}</text>`);
    }
  });
  f.svg.setAttribute("aria-label", `Bar chart of daily profit over ${items.length} days`);
  f.svg.addEventListener("mousemove", (ev) => {
    const h = ev.target.closest(".hit[data-i]");
    if (!h) return untip();
    const it = items[+h.dataset.i];
    tip(ev, html`<div class="dim">${new Date(it.t).toISOString().slice(0, 10)} (UTC)</div><b class="${signClass(it.v)}">${coins(it.v, true)}</b> · ${it.n} flips`);
  });
  f.svg.addEventListener("mouseleave", untip);
  el.replaceChildren(f.svg);
}

// --- config --------------------------------------------------------------------------------------------------------

const SETTINGS = [
  ["Budget and caps", [
    ["budgetCap", "coins", "Budget cap", "Most coins tied up at once: live buy orders plus the cost of unsold items.", true],
    ["perItemCap", "coins", "Per-item cap", "Most coins in one product.", true],
    ["dailyBuyCap", "coins", "Daily cap", "Coins set up in buy orders and sell offers per day, re-bids and re-lists included (Hypixel's limit is 15B; Flip Order doesn't count).", true],
    ["sellReserveShare", "pct", "Kept for selling", "Share of the daily cap buying leaves for sell offers, so what was bought can still be listed.", false],
    ["maxOpenOrders", "int", "Max open orders", "Also capped by your Bazaar Flipper slots (14 / 21 / 28).", true],
    ["minOrderCoins", "coins", "Smallest order", "Buy orders worth less than this are skipped.", false],
  ]],
  ["Entry rules", [
    ["minMargin", "pct", "Min margin", "Profit after tax as a share of the buy price, when opening and repricing.", false],
    ["maxRisk", "pct", "Max manipulation risk", "Products flagged riskier than this are not opened.", false],
    ["minItemsPerHour", "number", "Min items per hour", "On the slower side of the market.", false],
    ["maxNewPerUpdate", "int", "New flips per update", "At most this many opened per market update (~20 s).", false],
  ]],
  ["Order handling", [
    ["stopLossPct", "pct", "Stop-loss", "Sell at market once the best listing price, after tax, is this far below cost.", false],
    ["maxBuyHours", "number", "Cancel buy orders after (hours)", "What was bought is still sold.", false],
    ["maxSellHours", "number", "Sell below break-even after (hours)", "Down to the stop-loss price.", false],
    ["repriceIntervalSeconds", "number", "Min seconds between reprices", "", false],
    ["maxReprices", "int", "Max re-bids per order", "Each re-bid is a new buy order and counts against the daily limit again. Sell offers have no cap. 0: no cap.", false],
    ["rebidMarginShare", "pct", "Re-bid margin kept", "Re-bid only while the margin stays at least this share of what the flip opened with (0: off).", false],
    ["useFlipOrder", "bool", "Use Flip Order", "Turn filled buy orders straight into sell offers, without claiming.", false],
    ["maxPerProduct", "int", "Batches per product", "A new buy order can go up while earlier batches still sell.", true],
    ["maxOrderItems", "number", "Largest order (items)", "Cancelled part-filled orders are claimed into the inventory (~2,240 items fit).", false],
    ["lossCooldownMinutes", "number", "Cooldown after a loss (minutes)", "", false],
    ["productCooldownMinutes", "number", "Cooldown after any flip (minutes)", "", false],
  ]],
];

const fmtSetting = (kind, v) => (kind === "bool" ? (v ? "on" : "off") : kind === "coins" ? coins(v) : kind === "pct" ? +(v * 100).toFixed(4) + "%" : String(v));
function parseSetting(kind, rawv) {
  const t = String(rawv).trim();
  if (kind === "bool") {
    const b = t.toLowerCase();
    if (["on", "true", "yes", "1"].includes(b)) return true;
    if (["off", "false", "no", "0"].includes(b)) return false;
    throw new Error("use on or off");
  }
  if (kind === "coins") { const v = parseCoins(t); if (v === null || v < 0) throw new Error("use an amount like 10m, 2.5b or 750k"); return v; }
  if (kind === "pct") {
    let v = Number(t.replace("%", "").trim());
    if (!Number.isFinite(v)) throw new Error("use a percentage like 2%");
    if (t.endsWith("%") || v > 1) v /= 100;
    if (v < 0 || v > 1) throw new Error("must be between 0% and 100%");
    return +v.toFixed(6);
  }
  if (kind === "int") { if (!/^\d+$/.test(t)) throw new Error("use a whole number"); return Number(t); }
  const v = Number(t);
  if (!Number.isFinite(v) || v < 0) throw new Error("use a number, 0 or more");
  return v;
}

async function viewConfig(first) {
  if (!first) return; // never redraw under the user's typing
  put($("#main"), html`<div class="empty">Loading…</div>`);
  try { S.risk = await api("/api/v1/config/risk"); } catch (e) { return put($("#main"), html`<div class="card empty">${e.message}</div>`); }
  if (!S.productIds.length) loadFlips().catch(() => {});
  const r = S.risk;
  const groups = SETTINGS.map(([title, fields]) => html`
    <div class="card section"><h2 class="label">${title}</h2><div class="form-grid">
      ${fields.map(([key, kind, label, help, guarded]) => html`<label data-key="${key}">${label}${guarded ? html` <span class="dim">(raising asks to confirm)</span>` : ""}
        <input name="${key}" data-kind="${kind}" value="${fmtSetting(kind, r[key])}" autocomplete="off">
        <span class="help">${help}</span></label>`)}
    </div></div>`);
  const chips = (list) => html`<div class="chips">${r[list].length ? r[list].map((id) => html`<span class="chip">${pretty(id)} <button type="button" data-action="listRemove" data-list="${list}" data-product="${id}" aria-label="Remove ${id}">×</button></span>`) : html`<span class="dim">empty</span>`}</div>`;
  put($("#main"), html`
    <form id="cfg-form">
      <div class="row"><p class="muted">Changes apply from the next market update and go to the audit log as <b>${S.operator}</b>.</p><span class="spacer"></span>
        <button type="button" class="ghost" id="cfg-reset">Undo changes</button><button type="submit" class="primary">Save</button></div>
      ${groups}
    </form>
    <div class="grid2">
      <div class="card section"><h2 class="label">Blacklist: never traded</h2>${chips("blacklist")}
        <form class="row list-add" data-list="blacklist"><input list="product-ids" placeholder="PRODUCT_ID" aria-label="Product to blacklist"><button>Add</button></form></div>
      <div class="card section"><h2 class="label">Whitelist: when not empty, the only products traded</h2>${chips("whitelist")}
        <form class="row list-add" data-list="whitelist"><input list="product-ids" placeholder="PRODUCT_ID" aria-label="Product to whitelist"><button>Add</button></form></div>
    </div>
    <datalist id="product-ids">${S.productIds.map((id) => html`<option value="${id}">`)}</datalist>`);
  $("#cfg-reset").addEventListener("click", () => viewConfig(true));
  $$(".list-add").forEach((f) => f.addEventListener("submit", (ev) => {
    ev.preventDefault();
    const id = f.querySelector("input").value.trim().toUpperCase().replace(/ /g, "_");
    if (id) editList(f.dataset.list, "add", id);
  }));
  $("#cfg-form").addEventListener("submit", saveConfig);
}

async function saveConfig(ev) {
  ev.preventDefault();
  const old = S.risk, next = { ...old }, raised = [], errors = [];
  $$("#cfg-form label[data-key]").forEach((l) => l.classList.remove("field-error"));
  for (const [, fields] of SETTINGS) {
    for (const [key, kind, label, , guarded] of fields) {
      const input = $(`#cfg-form input[name="${key}"]`);
      try {
        next[key] = parseSetting(kind, input.value);
        if (guarded && next[key] > old[key]) raised.push(html`<li>${label}: ${fmtSetting(kind, old[key])} → <b>${fmtSetting(kind, next[key])}</b></li>`);
      } catch (e) {
        errors.push(`${label}: ${e.message}`);
        input.closest("label").classList.add("field-error");
      }
    }
  }
  if (errors.length) return toast(errors.join(" · "), "bad");
  if (raised.length) {
    const ok = await confirmBox({ title: "Raise limits", body: html`<p>This raises:</p><ul>${raised}</ul><p>More coins can be at risk at once.</p>`, ok: "Raise them" });
    if (!ok) return;
  }
  try {
    const r = await api("/api/v1/config/risk", { method: "PUT", body: next });
    S.risk = r.risk;
    toast("Saved");
    viewConfig(true);
  } catch (e) {
    toast(e.message, "bad");
  }
}

// --- logs ----------------------------------------------------------------------------------------------------------

async function pollLogs() {
  const r = await api(`/api/v1/logs?since=${S.logSeq}&limit=500`);
  if (r.last < S.logSeq) { S.logs = []; S.logSeq = 0; return; } // backend restarted
  S.logs.push(...r.lines);
  S.logs = S.logs.slice(-2000);
  S.logSeq = r.last;
}

const LEVEL_RANK = { ERROR: 0, WARN: 1, INFO: 2, DEBUG: 3, TRACE: 4 };

async function viewLogs(first) {
  if (first) {
    put($("#main"), html`
      <div class="tabs" role="tablist">
        ${[["logs", "Backend logs"], ["notices", "Activity"], ["audit", "Audit log"]].map(([k, l]) => html`<button role="tab" class="${S.logTab === k ? "active" : ""}" data-action="logTab" data-tab="${k}" aria-selected="${S.logTab === k}">${l}</button>`)}
      </div>
      <div id="lg-body"></div>`);
    if (S.logTab === "logs") {
      put($("#lg-body"), html`
        <div class="row">
          <select id="lg-level" aria-label="Lowest level">${["ERROR", "WARN", "INFO", "DEBUG"].map((l) => html`<option ${S.logLevel === l ? raw("selected") : ""}>${l}</option>`)}</select>
          <input type="search" id="lg-filter" placeholder="Filter (text or category)…" value="${S.logFilter}" aria-label="Filter logs">
          <button data-action="logPause">${S.logsPaused ? "Resume" : "Pause"}</button><span class="spacer"></span><span class="dim" id="lg-count"></span>
        </div>
        <div class="logbox section" id="lg-box" tabindex="0" aria-label="Backend log"></div>`);
      $("#lg-level").addEventListener("change", (e) => { S.logLevel = e.target.value; drawLogs(true); });
      $("#lg-filter").addEventListener("input", (e) => { S.logFilter = e.target.value; drawLogs(true); });
      if (!S.logs.length) await pollLogs().catch(() => {});
      drawLogs(true);
    } else if (S.logTab === "audit") {
      put($("#lg-body"), html`<div class="empty">Loading…</div>`);
      try { S.audit = await api("/api/v1/audit?limit=200"); } catch (e) { return put($("#lg-body"), html`<div class="card empty">${e.message}</div>`); }
      const rows = S.audit.entries.map((a) => html`<tr><td>${dateTime(a.at)}</td><td>${a.actor}</td><td>${a.source}</td><td><code>${a.action}</code>${a.target ? " " + a.target : ""}</td>
        <td>${a.ok ? html`<span class="tag">ok</span>` : html`<span class="tag bad">refused</span> ${a.message}`}</td><td class="dim">${auditDiff(a)}</td></tr>`);
      put($("#lg-body"), rows.length ? html`<div class="table-wrap"><table><thead><tr><th>When</th><th>Who</th><th>From</th><th>Action</th><th>Result</th><th>Changed</th></tr></thead><tbody>${rows}</tbody></table></div>` : html`<div class="card empty">Empty.</div>`);
    }
  }
  if (S.logTab === "notices") put($("#lg-body"), html`<div class="card"><div class="feed" id="lg-feed">${feedItems(S.notices.slice().reverse())}</div></div>`);
  if (S.logTab === "logs" && !first) drawLogs(false);
}

function auditDiff(a) {
  const o = a.oldValue, n = a.newValue;
  if (!o || !n || typeof o !== "object") return "";
  const keys = Object.keys(n).filter((k) => JSON.stringify(o[k]) !== JSON.stringify(n[k]));
  return keys.map((k) => `${k}: ${JSON.stringify(o[k])} → ${JSON.stringify(n[k])}`).join("; ");
}

function drawLogs(full) {
  const box = $("#lg-box");
  if (!box) return;
  const max = LEVEL_RANK[S.logLevel];
  const q = S.logFilter.trim().toLowerCase();
  const lines = S.logs.filter((l) => LEVEL_RANK[l.level] <= max && (!q || l.message.toLowerCase().includes(q) || l.category.toLowerCase().includes(q)));
  const atBottom = box.scrollTop + box.clientHeight >= box.scrollHeight - 30;
  put(box, html`${lines.slice(-1000).map((l) => html`<div class="l-${l.level}">${clock(l.at)} ${l.level.padEnd(5)} <span class="cat">[${l.category}]</span> ${l.message}</div>`)}`);
  $("#lg-count").textContent = `${lines.length} lines${S.logsPaused ? " · paused" : ""}`;
  if (full || atBottom) box.scrollTop = box.scrollHeight;
}

// --- boot ----------------------------------------------------------------------------------------------------------

if (S.token) start(); else showLogin();
