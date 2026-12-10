"""The SkyBz bot: slash commands locked to the owner (plus the optional allowlist). Every command that changes
something goes through the backend, which writes it to the audit log with the Discord user as the operator.
Dangerous actions (kill switch, live trading, raising the budget or caps) ask for a confirmation button first."""

import logging
import time

import discord
from discord import app_commands

from . import embeds, logic
from .api import Backend, BackendError
from .feed import Feed
from .store import EVENTS, Store
from .views import ControlPanel, ask_confirm, backend_error, confirm_kill, reply, run_control, who

log = logging.getLogger("skybz.bot")

AUTOCOMPLETE_CACHE_SECONDS = 120


class Tree(app_commands.CommandTree):
    async def interaction_check(self, interaction: discord.Interaction) -> bool:
        """One gate for every command: only the owner and the allowlist. Everyone else is refused and logged."""
        if self.client.settings.allowed(interaction.user.id):
            return True
        log.warning("refused %s (%s) for /%s", interaction.user, interaction.user.id, getattr(interaction.command, "name", "?"))
        await interaction.response.send_message("🚫 This bot only answers its owner.", ephemeral=True)
        return False


class SkyBzBot(discord.Client):
    def __init__(self, settings):
        super().__init__(intents=discord.Intents.default())
        self.settings = settings
        embeds.FOOTER = settings.name
        self.api = Backend(settings.backend_url, settings.admin_token)
        self.store = Store(settings.data_dir)
        self.tree = Tree(self)
        self.tree.on_error = self.on_command_error
        self.feed = Feed(self)
        self._products = (0.0, [])
        register_commands(self)

    async def setup_hook(self):
        synced = await self.tree.sync()
        log.info("synced %d slash commands", len(synced))
        self.feed.start()

    async def close(self):
        await self.api.close()
        await super().close()

    async def on_ready(self):
        log.info("logged in as %s; backend %s", self.user, self.settings.backend_url)

    async def on_command_error(self, interaction: discord.Interaction, error: app_commands.AppCommandError):
        original = getattr(error, "original", error)
        if isinstance(error, app_commands.CheckFailure):
            return
        if isinstance(original, BackendError):
            msg = f"⚠️ SkyBz backend: {original.message}"
        else:
            log.exception("command failed", exc_info=original)
            msg = "Something went wrong running that command."
        await reply(interaction, msg)

    async def status_embed(self):
        orders = await self.api.orders()
        health = await self.api.health()
        try:
            profit = await self.api.profit()
        except BackendError:
            profit = None
        return embeds.status(orders, health, profit)

    async def product_ids(self):
        at, ids = self._products
        if time.monotonic() - at > AUTOCOMPLETE_CACHE_SECONDS or not ids:
            try:
                data = await self.api.flips(limit=500, all_=True)
                ids = sorted({f["productId"] for f in data.get("flips") or []})
                self._products = (time.monotonic(), ids)
            except BackendError:
                pass
        return ids


class EventsView(discord.ui.View):
    """Picks which events go to a server's feed channel, or to the owner's DMs (`guild_id=None`)."""

    def __init__(self, bot, guild_id):
        super().__init__(timeout=300)
        self.bot, self.guild_id = bot, guild_id
        current = set(bot.store.guild(guild_id)["events"] if guild_id else bot.store.dm()["events"])
        self.pick.options = [discord.SelectOption(label=label, value=key, default=key in current) for key, label in EVENTS.items()]
        self.pick.max_values = len(EVENTS)

    @discord.ui.select(placeholder="Events to post", min_values=0)
    async def pick(self, interaction: discord.Interaction, select: discord.ui.Select):
        if self.guild_id:
            await self.bot.store.update_guild(self.guild_id, events=list(select.values))
        else:
            await self.bot.store.update_dm(events=list(select.values))
        log.info("%s set feed events for %s: %s", who(interaction.user), self.guild_id or "DMs", select.values)
        names = ", ".join(EVENTS[v] for v in select.values) or "nothing"
        await interaction.response.send_message(f"✅ Now posting: {names}.", ephemeral=True)


def register_commands(bot: SkyBzBot):
    tree = bot.tree

    async def product_autocomplete(_interaction: discord.Interaction, current: str):
        cur = logic.norm_product(current)
        ids = await bot.product_ids()
        hits = [i for i in ids if cur in i][:25]
        return [app_commands.Choice(name=logic.pretty(i)[:100], value=i) for i in hits]

    async def flip_autocomplete(_interaction: discord.Interaction, current: str):
        try:
            data = await bot.api.orders()
        except BackendError:
            return []
        cur = current.lower()
        out = []
        for f in data["manager"]["open"]:
            if f["state"] != "buying":
                continue
            label = f"{logic.pretty(f['productId'])} ({f['id']})"
            if cur in label.lower():
                out.append(app_commands.Choice(name=label[:100], value=f["id"]))
        return out[:25]

    # --- control --------------------------------------------------------------------------------------------------

    @tree.command(name="status", description="What SkyBz is doing: mode, slots, equity, profit today")
    async def status(interaction: discord.Interaction):
        await interaction.response.defer(ephemeral=True)
        embed = await bot.status_embed()
        await interaction.followup.send(embed=embed, view=ControlPanel(bot, interaction.user.id), ephemeral=True)

    @tree.command(name="start", description="Start trading: open new flips and manage open ones")
    async def start(interaction: discord.Interaction):
        await run_control(bot, interaction, "start")

    @tree.command(name="pause", description="Open no new flips; keep selling what is open")
    async def pause(interaction: discord.Interaction):
        await run_control(bot, interaction, "pause")

    @tree.command(name="stop", description="Stop touching orders (open orders stay as they are)")
    async def stop(interaction: discord.Interaction):
        await run_control(bot, interaction, "stop")

    @tree.command(name="kill", description="KILL SWITCH: cancel every order and block trading until reset")
    @app_commands.describe(reason="Why (kept in the audit log)")
    async def kill(interaction: discord.Interaction, reason: str = None):
        await confirm_kill(bot, interaction, reason)

    @tree.command(name="resetkill", description="Turn the kill switch off (trading stays stopped until /start)")
    async def resetkill(interaction: discord.Interaction):
        async def go(i):
            await run_control(bot, i, "resetKill")

        await ask_confirm(interaction, "Reset the kill switch? SkyBz stays **stopped** until you `/start` it.", go, "Reset", danger=False)

    @tree.command(name="dryrun", description="Paper trading (default) or live trading")
    @app_commands.describe(mode="paper = simulated coins; live = real orders in game")
    @app_commands.choices(mode=[app_commands.Choice(name="paper", value="paper"), app_commands.Choice(name="live", value="live")])
    async def dryrun(interaction: discord.Interaction, mode: app_commands.Choice[str]):
        if mode.value == "paper":
            return await run_control(bot, interaction, "dryRun", value=True)

        async def go(i):
            await run_control(bot, i, "dryRun", value=False)

        await ask_confirm(
            interaction,
            "💰 **Live trading** places real orders with real coins through the in-game executor, starting with the conservative "
            "live limits (10M budget, 3 orders). Automating the game breaks Hypixel's rules and can get the account banned. Turn dry run off?",
            go,
            "Go live",
        )

    @tree.command(name="resume", description="Clear an executor fault (check Manage Orders in game first)")
    async def resume(interaction: discord.Interaction):
        async def go(i):
            await run_control(bot, i, "resumeExecutor")

        await ask_confirm(
            interaction,
            "The executor stopped because it could not tell what happened to an order. **Check Manage Orders in game first.** "
            "An order it was placing counts as not placed. Resume?",
            go,
            "Resume",
            danger=False,
        )

    # --- market ---------------------------------------------------------------------------------------------------

    @tree.command(name="flips", description="The best flips right now")
    @app_commands.describe(count="How many (default 10)")
    async def flips(interaction: discord.Interaction, count: app_commands.Range[int, 1, 25] = 10):
        data = await bot.api.flips(limit=count)
        await reply(interaction, embed=embeds.flips(data))

    @tree.command(name="product", description="One product: order book, history and how its flip scores")
    @app_commands.describe(product="Product id, e.g. ENCHANTED_DIAMOND")
    @app_commands.autocomplete(product=product_autocomplete)
    async def product(interaction: discord.Interaction, product: str):
        try:
            d = await bot.api.product(logic.norm_product(product))
        except BackendError as e:
            if e.status == 404:
                return await reply(interaction, f"No product called `{logic.norm_product(product)}` on the Bazaar.")
            raise
        await reply(interaction, embed=embeds.product(d))

    # --- orders ---------------------------------------------------------------------------------------------------

    @tree.command(name="orders", description="Open flips and their orders")
    async def orders(interaction: discord.Interaction):
        await reply(interaction, embed=embeds.orders(await bot.api.orders()))

    @tree.command(name="cancel", description="Stop buying on one flip (what it bought is still sold)")
    @app_commands.describe(flip="The flip, from the list")
    @app_commands.autocomplete(flip=flip_autocomplete)
    async def cancel(interaction: discord.Interaction, flip: str):
        try:
            await bot.api.cancel_flip(flip.strip(), by=who(interaction.user))
        except BackendError as e:
            return await backend_error(interaction, e)
        await reply(interaction, f"✅ Stopped buying on `{flip}`. Anything already bought will be sold.")

    @tree.command(name="history", description="Recently finished flips")
    @app_commands.describe(count="How many (default 15)")
    async def history(interaction: discord.Interaction, count: app_commands.Range[int, 1, 50] = 15):
        await reply(interaction, embed=embeds.history(await bot.api.history(count)))

    @tree.command(name="profit", description="Profit for the day, week, month and all time")
    async def profit(interaction: discord.Interaction):
        await reply(interaction, embed=embeds.profit(await bot.api.profit()))

    # --- config ---------------------------------------------------------------------------------------------------

    config = app_commands.Group(name="config", description="Risk settings")

    @config.command(name="show", description="Show every risk setting")
    async def config_show(interaction: discord.Interaction):
        await reply(interaction, embed=embeds.risk(await bot.api.risk()))

    @config.command(name="set", description="Change one risk setting (raising the budget or caps asks to confirm)")
    @app_commands.describe(setting="Which setting", value="New value: 50m, 2%, 6...")
    @app_commands.choices(setting=[app_commands.Choice(name=label[:100], value=name) for name, (_k, label, _c) in logic.SETTINGS.items()])
    async def config_set(interaction: discord.Interaction, setting: app_commands.Choice[str], value: str):
        name = setting.value
        kind, label, _ = logic.SETTINGS[name]
        try:
            new = logic.parse_value(kind, value)
        except ValueError as e:
            return await reply(interaction, f"Couldn't read `{value}` for {label}: {e}.")
        cfg = await bot.api.risk()
        old = cfg.get(name)
        text = f"**{label}**: {logic.format_value(kind, old)} → **{logic.format_value(kind, new)}**"

        async def go(i):
            try:
                await bot.api.set_risk({**cfg, name: new}, by=who(i.user))
            except BackendError as e:
                return await backend_error(i, e)
            log.info("%s set %s %s -> %s", who(i.user), name, old, new)
            await reply(i, f"✅ {text}")

        if logic.needs_confirm(name, old, new):
            await ask_confirm(interaction, f"⚠️ Raising a limit. {text}. Confirm?", go, "Raise it")
        else:
            await go(interaction)

    tree.add_command(config)

    def list_group(name, field, description):
        group = app_commands.Group(name=name, description=description)

        async def edit(interaction, op, product):
            cfg = await bot.api.risk()
            try:
                items, msg = logic.edit_list(cfg.get(field), op, product)
            except ValueError as e:
                return await reply(interaction, str(e))
            if items != cfg.get(field):
                await bot.api.set_risk({**cfg, field: items}, by=who(interaction.user))
            await reply(interaction, f"✅ {name.capitalize()}: {msg}. Now: {', '.join(items) or 'empty'}.")

        @group.command(name="add", description=f"Add a product to the {name}")
        @app_commands.autocomplete(product=product_autocomplete)
        async def add(interaction: discord.Interaction, product: str):
            await edit(interaction, "add", product)

        @group.command(name="remove", description=f"Remove a product from the {name}")
        @app_commands.autocomplete(product=product_autocomplete)
        async def remove(interaction: discord.Interaction, product: str):
            await edit(interaction, "remove", product)

        @group.command(name="list", description=f"Show the {name}")
        async def show(interaction: discord.Interaction):
            cfg = await bot.api.risk()
            await reply(interaction, f"{name.capitalize()}: {', '.join(cfg.get(field) or []) or 'empty'}")

        @group.command(name="clear", description=f"Empty the {name}")
        async def clear(interaction: discord.Interaction):
            async def go(i):
                cfg = await bot.api.risk()
                await bot.api.set_risk({**cfg, field: []}, by=who(i.user))
                await reply(i, f"✅ {name.capitalize()} emptied.")

            extra = " SkyBz may then trade **any** product." if field == "whitelist" else ""
            await ask_confirm(interaction, f"Empty the {name}?{extra}", go, "Empty it")

        tree.add_command(group)

    list_group("blacklist", "blacklist", "Products SkyBz never trades")
    list_group("whitelist", "whitelist", "When not empty, the only products SkyBz trades")

    # --- feed -----------------------------------------------------------------------------------------------------

    feed = app_commands.Group(name="feed", description="Where SkyBz posts fills, sales, alerts and the digest")

    @feed.command(name="channel", description="Post this server's feed to a channel")
    @app_commands.guild_only()
    async def feed_channel(interaction: discord.Interaction, channel: discord.TextChannel):
        perms = channel.permissions_for(interaction.guild.me)
        if not (perms.send_messages and perms.embed_links):
            return await reply(interaction, f"I can't post embeds in {channel.mention}: give me Send Messages and Embed Links there.")
        await bot.store.update_guild(interaction.guild_id, feed_channel=channel.id)
        log.info("%s set the feed channel to #%s", who(interaction.user), channel)
        await reply(interaction, f"✅ Feed goes to {channel.mention}. Pick events with `/feed events`.")

    @feed.command(name="off", description="Stop posting this server's feed")
    @app_commands.guild_only()
    async def feed_off(interaction: discord.Interaction):
        await bot.store.update_guild(interaction.guild_id, feed_channel=None)
        await reply(interaction, "✅ Feed off for this server.")

    @feed.command(name="events", description="Pick which events are posted (here, or to your DMs when used in DMs)")
    async def feed_events(interaction: discord.Interaction):
        where = "this server's feed" if interaction.guild_id else "your DMs"
        await reply(interaction, f"Events for {where}:", view=EventsView(bot, interaction.guild_id))

    @feed.command(name="dm", description="Also send alerts to your DMs")
    @app_commands.choices(state=[app_commands.Choice(name="on", value="on"), app_commands.Choice(name="off", value="off")])
    async def feed_dm(interaction: discord.Interaction, state: app_commands.Choice[str]):
        await bot.store.update_dm(enabled=state.value == "on")
        if state.value == "on":
            try:
                await interaction.user.send("✅ SkyBz will DM you alerts here. Pick which with `/feed events` in this DM.")
            except discord.HTTPException:
                return await reply(interaction, "I can't DM you: allow direct messages from server members, then try again.")
        await reply(interaction, f"✅ DM alerts {state.value}.")

    @feed.command(name="threshold", description="Post spotted flips worth at least this much profit per hour")
    @app_commands.guild_only()
    async def feed_threshold(interaction: discord.Interaction, per_hour: str):
        try:
            v = logic.parse_value("coins", per_hour)
        except ValueError as e:
            return await reply(interaction, f"Couldn't read `{per_hour}`: {e}.")
        await bot.store.update_guild(interaction.guild_id, min_flip_profit_per_hour=v)
        await reply(interaction, f"✅ Spotted flips from {embeds.coins(v)}/h.")

    @feed.command(name="digest", description="Daily profit digest hour (UTC 0-23), or off")
    @app_commands.guild_only()
    async def feed_digest(interaction: discord.Interaction, hour: app_commands.Range[int, 0, 23] = None):
        await bot.store.update_guild(interaction.guild_id, digest_hour=hour)
        await reply(interaction, "✅ Digest off." if hour is None else f"✅ Digest at {hour:02d}:00 UTC.")

    tree.add_command(feed)

    # --- diagnostics ----------------------------------------------------------------------------------------------

    @tree.command(name="audit", description="Recent changes: who did what, from where")
    async def audit(interaction: discord.Interaction, count: app_commands.Range[int, 1, 30] = 15):
        data = await bot.api.audit(count)
        await reply(interaction, embed=embeds.audit(data.get("entries") or []))

    @tree.command(name="diagnostic", description="Backend health: version, uptime, database, market poller")
    async def diagnostic(interaction: discord.Interaction):
        h = await bot.api.health()
        try:
            ms = await bot.api.market_status()
        except BackendError:
            ms = {}
        await reply(interaction, embed=embeds.diagnostic(h, ms))
