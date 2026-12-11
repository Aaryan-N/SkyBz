"""The bot's own small state (setup, the activity cursor, digests), kept as one JSON file in
the data volume and written atomically."""

import asyncio
import json
import os
import tempfile

EVENTS = {
    "opened": "New flips opened",
    "fills": "Buy orders filled",
    "actions": "Every executor action (placed, re-bid, cancelled, claimed)",
    "staff": "Staff checks and rest-cycle breaks",
    "sold": "Flips sold, with profit",
    "stoploss": "Stop-losses",
    "flips": "Big flips spotted (batched)",
    "control": "Commands and config changes",
    "health": "Backend health (down, recovered, stale market)",
    "alerts": "Rejected orders and errors",
    "digest": "Daily profit digest",
}

# Quiet by default: openings and spotted flips are chatty, so they are opt-in.
DEFAULT_EVENTS = ["fills", "sold", "stoploss", "control", "health", "alerts", "digest", "staff"]

GUILD_DEFAULTS = {
    "feed_channel": None,
    "events": DEFAULT_EVENTS,
    "min_flip_profit_per_hour": 5_000_000,
    "digest_hour": 0,
}

DM_DEFAULTS = {"enabled": False, "events": ["stoploss", "control", "health", "alerts", "staff"]}


class Store:
    def __init__(self, data_dir: str):
        os.makedirs(data_dir, exist_ok=True)
        self.path = os.path.join(data_dir, "bot.json")
        self.lock = asyncio.Lock()
        try:
            with open(self.path, encoding="utf-8") as f:
                self.data = json.load(f)
        except (OSError, ValueError):
            self.data = {}
        self.data.setdefault("guilds", {})
        self.data.setdefault("cursor", {"boot": None, "seq": 0})
        self.data.setdefault("digests", {})
        self.data.setdefault("dm", dict(DM_DEFAULTS))

    def guild(self, guild_id: int) -> dict:
        g = self.data["guilds"].get(str(guild_id))
        out = dict(GUILD_DEFAULTS)
        if g:
            out.update(g)
        return out

    def guilds(self):
        return [(int(k), self.guild(int(k))) for k in self.data["guilds"]]

    async def update_guild(self, guild_id: int, **changes):
        async with self.lock:
            g = self.data["guilds"].setdefault(str(guild_id), {})
            g.update(changes)
            self._write()
        return self.guild(guild_id)

    def dm(self) -> dict:
        out = dict(DM_DEFAULTS)
        out.update(self.data.get("dm") or {})
        return out

    async def update_dm(self, **changes):
        async with self.lock:
            self.data.setdefault("dm", {}).update(changes)
            self._write()
        return self.dm()

    async def save(self):
        async with self.lock:
            self._write()

    def _write(self):
        fd, tmp = tempfile.mkstemp(dir=os.path.dirname(self.path), prefix=".bot-", suffix=".json")
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(self.data, f, indent=2)
        os.replace(tmp, self.path)
