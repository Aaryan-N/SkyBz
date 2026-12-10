"""Background loops that post to the feed: the backend's notices (fills, sales, stop-losses, control changes,
errors), health changes, big flips (batched) and the daily digest. Each goes to every server channel that has the
event turned on, and to the owner's DMs when DM alerts are on."""

import asyncio
import datetime as dt
import logging
import time

import discord

from . import embeds, logic
from .api import BackendError

log = logging.getLogger("skybz.feed")

NOTICE_POLL_SECONDS = 5
HEALTH_POLL_SECONDS = 30
FLIPS_POLL_SECONDS = 60
# Failed health checks in a row before "backend unreachable" is posted.
DOWN_AFTER = 2


class Feed:
    def __init__(self, bot):
        self.bot = bot
        self.posted_flips = {}
        self.backend_up = None
        self.failures = 0
        self.last_status = None
        self.last_db = None

    def start(self):
        for coro in (self.poll_notices(), self.watch_health(), self.watch_flips(), self.digests()):
            asyncio.create_task(self._forever(coro.__name__, coro))

    async def _forever(self, name, coro):
        try:
            await coro
        except asyncio.CancelledError:
            raise
        except Exception:
            log.exception("%s crashed", name)

    # --- delivery ------------------------------------------------------------------------------------------------

    def channels(self, event):
        for guild_id, cfg in self.bot.store.guilds():
            if event in cfg["events"] and cfg["feed_channel"]:
                guild = self.bot.get_guild(guild_id)
                ch = guild.get_channel(cfg["feed_channel"]) if guild else None
                if ch is not None:
                    yield cfg, ch

    async def post(self, event, embed):
        for _cfg, ch in self.channels(event):
            try:
                await ch.send(embed=embed)
            except discord.HTTPException as e:
                log.warning("could not post %s to #%s: %s", event, ch, e)
        dm = self.bot.store.dm()
        if dm["enabled"] and event in dm["events"]:
            try:
                owner = self.bot.get_user(self.bot.settings.owner_id) or await self.bot.fetch_user(self.bot.settings.owner_id)
                await owner.send(embed=embed)
            except discord.HTTPException as e:
                log.warning("could not DM %s: %s", event, e)

    # --- notices -------------------------------------------------------------------------------------------------

    async def poll_notices(self):
        await self.bot.wait_until_ready()
        store = self.bot.store
        cursor = store.data["cursor"]
        while True:
            try:
                r = await self.bot.api.notices(cursor.get("seq", 0))
            except BackendError:
                await asyncio.sleep(NOTICE_POLL_SECONDS)
                continue
            start = logic.detect_restart(cursor, r.get("boot"), r.get("last", 0))
            if start != cursor.get("seq", 0) or cursor.get("boot") != r.get("boot"):
                cursor["boot"], cursor["seq"] = r.get("boot"), start
                await store.save()
                continue  # re-read from the right place
            for n in r.get("notices") or []:
                await self.post(logic.notice_event(n.get("kind")), embeds.notice(n, footer=self.bot.settings.name))
                cursor["seq"] = n["seq"]
            if r.get("notices"):
                await store.save()
            await asyncio.sleep(NOTICE_POLL_SECONDS)

    # --- health --------------------------------------------------------------------------------------------------

    async def watch_health(self):
        await self.bot.wait_until_ready()
        name = self.bot.settings.name
        while True:
            try:
                h = await self.bot.api.health()
                if self.backend_up is False:
                    await self.post("health", embeds.alert("✅ Backend is back", "The SkyBz backend answers again.", embeds.GREEN, footer=name))
                self.backend_up, self.failures = True, 0
                status, db = h.get("status"), h.get("database")
                if self.last_status is not None and status != self.last_status:
                    if status == "degraded":
                        age = h.get("marketAgeMs")
                        why = "market data is stale" + (f" ({embeds.duration(age)} old)" if age else "") if db != "down" else "the database is down"
                        await self.post("health", embeds.alert("⚠️ Backend degraded", f"SkyBz reports degraded: {why}.", footer=name))
                    else:
                        await self.post("health", embeds.alert("✅ Backend healthy", "Market data and database are fine again.", embeds.GREEN, footer=name))
                if self.last_db is not None and db != self.last_db and db == "down":
                    await self.post("health", embeds.alert("🗄️ Database down", "Flips and settings are not being saved.", embeds.RED, footer=name))
                self.last_status, self.last_db = status, db
            except BackendError as e:
                self.failures += 1
                if self.failures == DOWN_AFTER and self.backend_up is not False:
                    self.backend_up = False
                    await self.post("health", embeds.alert("🔌 Backend unreachable", f"{e.message}. Nothing is being traded or watched.", embeds.RED, footer=name))
            await asyncio.sleep(HEALTH_POLL_SECONDS)

    # --- big flips -----------------------------------------------------------------------------------------------

    async def watch_flips(self):
        await self.bot.wait_until_ready()
        while True:
            await asyncio.sleep(FLIPS_POLL_SECONDS)
            targets = list(self.channels("flips"))
            dm = self.bot.store.dm()
            if not targets and not (dm["enabled"] and "flips" in dm["events"]):
                continue
            try:
                data = await self.bot.api.flips(limit=25)
            except BackendError:
                continue
            # The lowest threshold among the servers decides what is new; each server then filters to its own.
            mins = [cfg["min_flip_profit_per_hour"] for cfg, _ in targets] or [5_000_000]
            fresh = logic.new_big_flips(data.get("flips") or [], min(mins), self.posted_flips, time.time())
            if not fresh:
                continue
            for cfg, ch in targets:
                mine = [f for f in fresh if f["profitPerHour"] >= cfg["min_flip_profit_per_hour"]][:8]
                if mine:
                    try:
                        await ch.send(embed=embeds.big_flips(mine, footer=self.bot.settings.name))
                    except discord.HTTPException as e:
                        log.warning("could not post flips to #%s: %s", ch, e)
            if dm["enabled"] and "flips" in dm["events"]:
                try:
                    owner = self.bot.get_user(self.bot.settings.owner_id) or await self.bot.fetch_user(self.bot.settings.owner_id)
                    await owner.send(embed=embeds.big_flips(fresh[:8], footer=self.bot.settings.name))
                except discord.HTTPException:
                    pass

    # --- daily digest --------------------------------------------------------------------------------------------

    async def digests(self):
        await self.bot.wait_until_ready()
        store = self.bot.store
        while True:
            now = dt.datetime.now(dt.timezone.utc)
            today = now.strftime("%Y-%m-%d")
            for guild_id, cfg in store.guilds():
                hour = cfg.get("digest_hour")
                if hour is None or "digest" not in cfg["events"] or not cfg["feed_channel"] or now.hour != hour:
                    continue
                if store.data["digests"].get(str(guild_id)) == today:
                    continue
                guild = self.bot.get_guild(guild_id)
                ch = guild.get_channel(cfg["feed_channel"]) if guild else None
                if ch is None:
                    continue
                try:
                    p = await self.bot.api.profit()
                    e = embeds.profit(p, footer=self.bot.settings.name)
                    e.title = "📅 Daily digest: " + e.title.removeprefix("💰 ")
                    await ch.send(embed=e)
                except (BackendError, discord.HTTPException) as e:
                    log.warning("digest failed: %s", e)
                    continue
                store.data["digests"][str(guild_id)] = today
                await store.save()
            await asyncio.sleep(300)
