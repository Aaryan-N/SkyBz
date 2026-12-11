"""Every embed the bot posts. Colours and helpers follow Talon's, with the bot's own footer."""

import discord

from .fmt import coins, duration  # noqa: F401  (re-exported for the views)

GOLD = 0xF5B82E
CYAN = 0x5EE7FF
GREEN = 0x3DDC84
RED = 0xFF5C5C
AMBER = 0xFFB020
SLATE = 0x343C5C

FOOTER = "SkyBz"


def base(title, color=CYAN, description=None, footer=None) -> discord.Embed:
    e = discord.Embed(title=title, color=color, description=description)
    e.set_footer(text=footer or FOOTER)
    e.timestamp = discord.utils.utcnow()
    return e


def health(h, footer=None) -> discord.Embed:
    db = h.get("database", "?")
    e = base("🩺 SkyBz backend", GREEN if h.get("status") == "ok" and db != "down" else AMBER, footer=footer)
    e.add_field(name="Version", value=f"{h.get('version', '?')} (protocol {h.get('protocol', '?')})")
    e.add_field(name="Uptime", value=duration(h.get("uptimeMs")))
    e.add_field(name="Database", value=db)
    return e


# --- shared -------------------------------------------------------------------------------------------------------

from .fmt import ts  # noqa: E402
from .logic import SETTINGS, format_value, pretty  # noqa: E402

MODE_LABEL = {
    "running": ("🟢", "Running", GREEN),
    "paused": ("⏸️", "Paused (selling only)", AMBER),
    "liquidating": ("🧹", "Liquidating (selling everything, then stopping)", AMBER),
    "stopped": ("⏹️", "Stopped", SLATE),
}


def _clip(lines, limit=3900):
    out, n = [], 0
    for line in lines:
        if n + len(line) + 1 > limit:
            out.append("…")
            break
        out.append(line)
        n += len(line) + 1
    return "\n".join(out)


def mode_of(control):
    if control.get("killed"):
        return ("🛑", "KILLED", RED)
    return MODE_LABEL.get(control.get("mode"), ("❔", control.get("mode", "?"), SLATE))


# --- status -------------------------------------------------------------------------------------------------------


def status(orders, health, profit=None, footer=None):
    m, p = orders["manager"], orders["paper"]
    c = m["control"]
    icon, label, color = mode_of(c)
    e = base(f"{icon} SkyBz: {label}", color, footer=footer)
    if c.get("killed"):
        e.description = f"Kill switch: **{c.get('killReason') or 'no reason given'}** ({ts(c.get('killedAt'))}). Reset it with the button below."
    e.add_field(name="Mode", value=("📝 Paper trading" if c.get("dryRun") else "💰 LIVE"))
    x = orders.get("executor") or {}
    if x.get("fault"):
        e.add_field(name="Executor", value=f"⚠️ FAULT: {x['fault']} (check the game, then Resume executor below)", inline=False)
    elif x.get("connected"):
        e.add_field(name="Executor", value=f"🎮 {x.get('player') or '?'} · {str(x.get('mode')).upper()}")
        if x.get("freeSlots") is not None:
            stash = f" · {x['stash']:,} stashed" if x.get("stash") else ""
            e.add_field(name="Inventory", value=f"{x['freeSlots']} free slots{stash}")
    elif not c.get("dryRun"):
        e.add_field(name="Executor", value="❌ not connected: live trading is waiting")
    e.add_field(name="Order slots", value=f"{m['slotsUsed']} / {m['slots']}")
    e.add_field(name="Open flips", value=str(len(m["open"])))
    e.add_field(name="Equity", value=f"{coins(p['equity'])}  ({coins(p['equity'] - p['startedWith'], sign=True)})")
    e.add_field(name="Purse", value=coins(p["purse"]))
    e.add_field(name="Committed", value=f"{coins(m['committed'])} of {coins(m['risk']['budgetCap'])}")
    if profit:
        d = (profit.get("windows") or {}).get("day") or {}
        e.add_field(name="Profit today", value=f"{coins(d.get('profit'), sign=True)} on {d.get('flips', 0)} flips")
    age = health.get("marketAgeMs")
    e.add_field(name="Market data", value="none yet" if age is None else f"{duration(age)} old")
    e.add_field(name="Backend", value=f"{health.get('status', '?')}, db {health.get('database', '?')}")
    return e


# --- market -------------------------------------------------------------------------------------------------------


def flip_line(f):
    flags = " ".join(f"`{x['kind']}`" for x in f.get("flags") or [])
    return (
        f"**{pretty(f['productId'])}** · {coins(f['buyAt'])} → {coins(f['sellAt'])} · {f['margin'] * 100:.1f}% · "
        f"**{coins(f['profitPerHour'])}/h** · {f['cycleHours']:.1f}h cycle · risk {f['risk'] * 100:.0f}% {flags}"
    ).strip()


def flip_summary(f):
    """One short line for a select option: prices, margin and profit per hour."""
    return f"{coins(f['buyAt'])} → {coins(f['sellAt'])} · {f['margin'] * 100:.1f}% · {coins(f['profitPerHour'])}/h"


def flips(data, title="🔎 Best flips right now", footer=None):
    lst = data.get("flips") or []
    e = base(title, GOLD, footer=footer)
    e.description = _clip([f"`{i + 1:>2}` {flip_line(f)}" for i, f in enumerate(lst)]) or "No eligible flips right now."
    e.add_field(name="Data from", value=ts(data.get("lastUpdated")))
    return e


def product(d, footer=None):
    f = d.get("flip")
    e = base(f"📦 {pretty(d['productId'])}", GOLD if f and f.get("eligible") else SLATE, footer=footer)
    bids = "\n".join(f"{coins(l['price'])} × {l['amount']:,} ({l['orders']})" for l in d["bids"][:5]) or "none"
    asks = "\n".join(f"{coins(l['price'])} × {l['amount']:,} ({l['orders']})" for l in d["asks"][:5]) or "none"
    e.add_field(name="Buy orders", value=bids)
    e.add_field(name="Sell offers", value=asks)
    h = d.get("history") or {}
    spread = h.get("medianSpread24h")
    e.add_field(
        name="History",
        value=f"{h.get('coverageHours', 0):.1f}h held\nmedian spread {'—' if spread is None else f'{spread * 100:.1f}%'}\n"
        f"instant-sells/wk {d.get('instaSellsWeek', 0):,}\ninstant-buys/wk {d.get('instaBuysWeek', 0):,}",
    )
    if f:
        e.add_field(
            name="Flip",
            value=f"buy {coins(f['buyAt'])} → sell {coins(f['sellAt'])}, {f['margin'] * 100:.1f}% after tax\n"
            f"{f['quantity']:,} items, {coins(f['capital'])} in, {f['cycleHours']:.1f}h cycle\n"
            f"**{coins(f['profitPerHour'])}/h**, confidence {f['confidence'] * 100:.0f}%, risk {f['risk'] * 100:.0f}%",
            inline=False,
        )
        reasons = [x["reason"] for x in f.get("flags") or []] + [f"✖ {r}" for r in f.get("rejected") or []]
        if reasons:
            e.add_field(name="Warnings", value=_clip(reasons, 1000), inline=False)
    return e


# --- orders -------------------------------------------------------------------------------------------------------

STATE_ICON = {"buying": "🛒", "selling": "🏷️", "done": "✅"}


def flip_order_line(f):
    b = f["buy"]
    parts = [f"{STATE_ICON.get(f['state'], '•')} **{pretty(f['productId'])}** `{f['id']}`"]
    if f["state"] == "buying":
        parts.append(f"buy {b['filled']:,}/{b['amount']:,} @ {coins(b['price'])}")
    live = [s for s in f["sells"] if s["state"] in ("open", "placing")]
    if live:
        s = live[-1]
        parts.append(f"sell {s['filled']:,}/{s['amount']:,} @ {coins(s['price'])}")
    elif f["state"] == "selling" and f["held"]:
        parts.append(f"{f['held']:,} held")
    if f.get("stopLoss"):
        parts.append("⚠️ stop-loss")
    return " · ".join(parts)


def orders(data, footer=None):
    m = data["manager"]
    icon, label, color = mode_of(m["control"])
    e = base(f"📋 Open flips ({len(m['open'])})", color, footer=footer)
    e.description = _clip([flip_order_line(f) for f in m["open"]]) or "Nothing open."
    e.add_field(name="Status", value=f"{icon} {label}")
    e.add_field(name="Slots", value=f"{m['slotsUsed']} / {m['slots']}")
    e.add_field(name="Committed", value=coins(m["committed"]))
    return e


def history(data, footer=None):
    lst = [f for f in data.get("flips") or [] if f.get("boughtItems")]
    e = base("🧾 Recent flips", CYAN, footer=footer)
    lines = []
    for f in lst:
        pnl = f["soldCoins"] - f["soldItems"] * (f["boughtCoins"] / f["boughtItems"])
        held = duration((f.get("closedAt") or 0) - f["openedAt"])
        icon = "🟢" if pnl >= 0 else "🔴"
        lines.append(f"{icon} **{pretty(f['productId'])}** {coins(pnl, sign=True)} · {f['soldItems']:,} items · {held} · {f.get('closeReason') or ''} {ts(f.get('closedAt'))}")
    e.description = _clip(lines) or "No finished flips yet."
    return e


def profit(p, footer=None):
    from .fmt import sparkline

    w = p.get("windows") or {}
    e = base("💰 Profit" + (" (paper)" if p.get("paper") else ""), GREEN, footer=footer)
    for key, label in (("day", "24 hours"), ("week", "7 days"), ("month", "30 days"), ("all", "All time")):
        x = w.get(key) or {}
        n = x.get("flips", 0)
        rate = f", {x.get('wins', 0) * 100 // n}% won" if n else ""
        e.add_field(name=label, value=f"**{coins(x.get('profit'), sign=True)}**\n{n} flips{rate}\n{coins(x.get('volume'))} traded")
    daily = p.get("daily") or []
    if daily:
        e.add_field(name="Daily (30 days)", value=f"`{sparkline([d['profit'] for d in daily])}`", inline=False)
    eq = p.get("equity") or []
    if len(eq) >= 2:
        vals = [x["total"] for x in eq][-60:]
        e.add_field(name="Equity (7 days)", value=f"`{sparkline(vals)}` {coins(vals[0])} → {coins(vals[-1])}", inline=False)
    return e


def risk(cfg, footer=None):
    e = base("⚙️ Risk settings", CYAN, footer=footer)
    for name, (kind, label, _) in SETTINGS.items():
        e.add_field(name=label, value=f"{format_value(kind, cfg.get(name))}\n`{name}`")
    e.add_field(name="Whitelist", value=", ".join(cfg.get("whitelist") or []) or "off (any product)", inline=False)
    e.add_field(name="Blacklist", value=", ".join(cfg.get("blacklist") or []) or "empty", inline=False)
    return e


def audit(entries, footer=None):
    e = base("📜 Audit log", SLATE, footer=footer)
    lines = []
    for a in entries:
        ok = "✅" if a.get("ok") else "🚫"
        msg = "" if a.get("ok") else f" · {a.get('message')}"
        lines.append(f"{ok} {ts(a.get('at'))} **{a.get('actor')}** ({a.get('source')}) `{a.get('action')}`{' ' + a['target'] if a.get('target') else ''}{msg}")
    e.description = _clip(lines) or "Empty."
    return e


def diagnostic(h, ms, footer=None):
    e = health(h, footer=footer)
    mk, po, hi = ms.get("market") or {}, ms.get("poller") or {}, ms.get("history") or {}
    e.add_field(name="Market", value=f"{mk.get('products', 0):,} products\n{mk.get('scored', 0):,} scored, {mk.get('eligible', 0):,} eligible")
    e.add_field(name="Poller", value=f"{po.get('snapshots', 0):,} snapshots\nperiod {po.get('periodMs', 0) / 1000:.1f}s\nfetch {po.get('lastFetchMs', 0)}ms, score {po.get('lastScoreMs', 0)}ms")
    fails = po.get("consecutiveFailures", 0)
    e.add_field(name="Errors", value=f"{fails} in a row" + (f"\n{po.get('lastError')}" if po.get("lastError") else "") if fails else "none")
    e.add_field(name="History rows", value=f"{hi.get('rowsWritten', 0):,} written, {hi.get('rowsDropped', 0):,} dropped")
    return e


# --- feed ---------------------------------------------------------------------------------------------------------

NOTICE_STYLE = {
    "opened": ("🛒", CYAN),
    "filled": ("📥", CYAN),
    "sold": ("💰", GREEN),
    "stopLoss": ("🩸", RED),
    "control": ("🎛️", AMBER),
    "rejected": ("⚠️", AMBER),
    "error": ("❗", RED),
    "action": ("⚙️", SLATE),
    "info": ("👁️", SLATE),
    "warning": ("⚠️", AMBER),
    "staff": ("🚨", RED),
    "rest": ("💤", SLATE),
}


def notice(n, footer=None):
    icon, color = NOTICE_STYLE.get(n.get("kind"), ("•", SLATE))
    if n.get("kind") == "sold" and (n.get("coins") or 0) < 0:
        color = RED
    title = f"{icon} {pretty(n['productId'])}" if n.get("productId") else f"{icon} SkyBz"
    e = base(title, color, description=n.get("message"), footer=footer)
    if n.get("kind") in ("sold", "stopLoss") and n.get("coins") is not None:
        e.add_field(name="Profit", value=coins(n["coins"], sign=True))
    return e


def big_flips(lst, footer=None):
    e = base("✨ Big flips spotted", GOLD, footer=footer)
    e.description = _clip([flip_line(f) for f in lst])
    return e


def alert(title, text, color=AMBER, footer=None):
    return base(title, color, description=text, footer=footer)
