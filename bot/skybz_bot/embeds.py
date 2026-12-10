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


def base(title, color=CYAN, description=None, footer=FOOTER) -> discord.Embed:
    e = discord.Embed(title=title, color=color, description=description)
    e.set_footer(text=footer)
    e.timestamp = discord.utils.utcnow()
    return e


def health(h, footer=FOOTER) -> discord.Embed:
    db = h.get("database", "?")
    e = base("🩺 SkyBz backend", GREEN if h.get("status") == "ok" and db != "down" else AMBER, footer=footer)
    e.add_field(name="Version", value=f"{h.get('version', '?')} (protocol {h.get('protocol', '?')})")
    e.add_field(name="Uptime", value=duration(h.get("uptimeMs")))
    e.add_field(name="Database", value=db)
    return e
