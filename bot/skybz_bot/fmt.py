"""Formatting helpers shared by every embed (copied from Talon): coins with K/M/B, coin parsing, durations, Discord
timestamps, bars and sparklines. No discord import, so they are unit-tested without the library."""

def coins(n, sign=False) -> str:
    if n is None:
        return "—"
    n = int(n)
    s = "-" if n < 0 else ("+" if sign and n > 0 else "")
    a = abs(n)
    for div, suf in ((1_000_000_000, "B"), (1_000_000, "M"), (1_000, "K")):
        if a >= div:
            v = a / div
            return f"{s}{v:.2f}{suf}" if v < 10 else f"{s}{v:.1f}{suf}" if v < 100 else f"{s}{v:.0f}{suf}"
    return f"{s}{a}"


def parse_coins(text: str):
    """'10m', '2.5b', '750k' or '1,200,000' as coins; None when unparseable."""
    t = (text or "").strip().lower().replace(",", "").replace("_", "")
    if not t:
        return None
    mult = 1
    if t[-1] in "kmb":
        mult = {"k": 1_000, "m": 1_000_000, "b": 1_000_000_000}[t[-1]]
        t = t[:-1]
    try:
        return int(float(t) * mult)
    except ValueError:
        return None


def duration(ms) -> str:
    s = max(0, int((ms or 0) / 1000))
    d, s = divmod(s, 86400)
    h, s = divmod(s, 3600)
    m, s = divmod(s, 60)
    if d:
        return f"{d}d {h}h"
    if h:
        return f"{h}h {m}m"
    if m:
        return f"{m}m {s}s"
    return f"{s}s"


def size(b) -> str:
    if b is None:
        return "—"
    b = float(b)
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if b < 1024 or unit == "TB":
            return f"{b:.0f} {unit}" if unit in ("B", "KB") else f"{b:.1f} {unit}"
        b /= 1024


def ts(ms, style="R") -> str:
    return f"<t:{int(ms / 1000)}:{style}>" if ms else "—"


def bar(fraction, width=12) -> str:
    f = max(0.0, min(1.0, fraction or 0.0))
    full = round(f * width)
    return "█" * full + "░" * (width - full)


def sparkline(values) -> str:
    if not values:
        return ""
    ticks = "▁▂▃▄▅▆▇█"
    lo, hi = min(values), max(values)
    if hi == lo:
        return ticks[3] * len(values)
    return "".join(ticks[int((v - lo) / (hi - lo) * (len(ticks) - 1))] for v in values)
