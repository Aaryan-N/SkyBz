"""Rules the bot applies before calling the backend: reading setting values typed in Discord, deciding which changes
need a confirmation button, editing the white/blacklists, and routing backend notices to feed events. No discord
import, so it is unit-tested without the library."""

from . import fmt

# name -> (kind, label, needs confirmation when raised)
SETTINGS = {
    "budgetCap": ("coins", "Budget cap (coins tied up at once)", True),
    "perItemCap": ("coins", "Per-item cap", True),
    "dailyBuyCap": ("coins", "Daily cap (buy orders and sell offers)", True),
    "sellReserveShare": ("pct", "Share of the daily cap kept for selling", False),
    "maxOpenOrders": ("int", "Max open orders", True),
    "minOrderCoins": ("coins", "Smallest order", False),
    "minMargin": ("pct", "Min margin after tax", False),
    "maxRisk": ("pct", "Max manipulation risk", False),
    "stopLossPct": ("pct", "Stop-loss", False),
    "minItemsPerHour": ("number", "Min items/hour (slower side)", False),
    "maxBuyHours": ("number", "Cancel buy orders after (hours)", False),
    "maxSellHours": ("number", "Allow selling below break-even after (hours)", False),
    "lossCooldownMinutes": ("number", "Cooldown after a loss (minutes)", False),
    "productCooldownMinutes": ("number", "Cooldown after any flip (minutes)", False),
    "repriceIntervalSeconds": ("number", "Min seconds between reprices", False),
    "maxReprices": ("int", "Max re-bids per buy order (each counts against the daily limit; sells have no cap; 0: no cap)", False),
    "rebidMarginShare": ("pct", "Re-bid only while keeping this share of the opening margin (0: off)", False),
    "useFlipOrder": ("bool", "Use Flip Order on filled buy orders", False),
    "maxPerProduct": ("int", "Batches open per product", True),
    "maxOrderItems": ("number", "Largest order (items)", False),
    "maxNewPerUpdate": ("int", "New flips per market update", False),
}

# Backend notice kind -> feed event
NOTICE_EVENTS = {
    "opened": "opened",
    "filled": "fills",
    "flipped": "fills",
    "sold": "sold",
    "stopLoss": "stoploss",
    "control": "control",
    "rejected": "alerts",
    "action": "actions",
    "info": "actions",
    "staff": "staff",
    "rest": "staff",
    "error": "alerts",
}


def notice_event(kind):
    return NOTICE_EVENTS.get(kind, "alerts")


def parse_value(kind, raw):
    """Reads a typed value: coins ('10m', '2.5b'), percent ('2%', '2' or '0.02'), int or number. Raises ValueError
    with a plain message."""
    t = (raw or "").strip().lower()
    if kind == "bool":
        if t in ("on", "true", "yes", "1"):
            return True
        if t in ("off", "false", "no", "0"):
            return False
        raise ValueError("use `on` or `off`")
    if kind == "coins":
        v = fmt.parse_coins(t)
        if v is None or v < 0:
            raise ValueError("use an amount like `10m`, `2.5b` or `750k`")
        return v
    if kind == "pct":
        try:
            v = float(t.rstrip("%").strip())
        except ValueError:
            raise ValueError("use a percentage like `2%` or `0.5%`") from None
        if t.endswith("%") or v > 1:
            v /= 100
        if not 0 <= v <= 1:
            raise ValueError("a percentage must be between 0% and 100%")
        return round(v, 6)
    if kind == "int":
        if not t.isdigit():
            raise ValueError("use a whole number")
        return int(t)
    try:
        v = float(t)
    except ValueError:
        raise ValueError("use a number") from None
    if v < 0:
        raise ValueError("cannot be negative")
    return v


def format_value(kind, v):
    if v is None:
        return "—"
    if kind == "bool":
        return "on" if v else "off"
    if kind == "coins":
        return fmt.coins(v)
    if kind == "pct":
        return f"{v * 100:g}%"
    if kind == "int":
        return str(int(v))
    return f"{v:g}"


def needs_confirm(name, old, new):
    """Raising the budget, caps or order count needs a confirmation button."""
    spec = SETTINGS.get(name)
    return bool(spec and spec[2] and old is not None and new > old)


def norm_product(pid):
    return (pid or "").strip().upper().replace(" ", "_")


def edit_list(items, op, pid):
    """add / remove one product id. Returns (new list, message)."""
    items = list(items or [])
    pid = norm_product(pid)
    if not pid:
        raise ValueError("give a product id, like ENCHANTED_DIAMOND")
    if op == "add":
        if pid in items:
            return items, f"{pid} is already on it"
        return sorted(items + [pid]), f"added {pid}"
    if op == "remove":
        if pid not in items:
            return items, f"{pid} is not on it"
        return [x for x in items if x != pid], f"removed {pid}"
    raise ValueError(f"unknown operation {op}")


def pretty(pid):
    """ENCHANTED_DIAMOND -> Enchanted Diamond."""
    return " ".join(w.capitalize() for w in (pid or "").split("_")) or "?"


def new_big_flips(flips, min_pph, posted, now, quiet_seconds=3600):
    """Eligible flips worth at least `min_pph` profit/hour that were not posted in the last `quiet_seconds`.
    Updates `posted` (product id -> last posted time)."""
    out = []
    for f in flips:
        pid = f.get("productId")
        if not f.get("eligible") or (f.get("profitPerHour") or 0) < min_pph:
            continue
        if pid in posted and now - posted[pid] < quiet_seconds:
            continue
        posted[pid] = now
        out.append(f)
    return out


def detect_restart(cursor, boot, last):
    """Where to read notices from. First run: from now (no backlog). Backend restarted: from the beginning of the
    new log. Otherwise: where we were."""
    if cursor.get("boot") is None:
        return last
    if cursor.get("boot") != boot:
        return 0
    return cursor.get("seq", 0)
