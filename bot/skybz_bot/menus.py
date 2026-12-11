"""The bot's menus. Each slash command opens one, and the menus link to each other, so the near-duplicate commands
(start / pause / stop / resetkill / dryrun / resume, config show / set, blacklist & whitelist add / remove / list /
clear, feed channel / off / events / dm / threshold / digest, flips / product, orders / cancel / history / profit)
are buttons, selects and short forms instead.

    /status      the dashboard: mode buttons, paper/live, kill reset, executor resume, and a menu of every other page
    /market      best flips, with a product picker (or one product straight away)
    /orders      open flips; stop buying on one; history and profit
    /settings    risk settings (pick one, type the value), blacklist and whitelist
    /feed        where and what SkyBz posts, DMs, the big-flip threshold and the digest hour
    /diagnostic  backend health and the audit log
    /kill        the kill switch, kept as its own command so it is one step away

Every menu answers only the owner and the allowlist, and every change still goes through the backend (and its audit
log) with the Discord user as the operator."""

import logging

import discord

from . import embeds, logic
from .api import BackendError
from .store import EVENTS
from .views import ask_confirm, backend_error, confirm_kill, reply, run_control, who

log = logging.getLogger("skybz.menus")

PAGES = {
    "orders": ("📋", "Open orders", "Open flips; stop buying on one"),
    "market": ("🔎", "Market", "Best flips right now and any product"),
    "history": ("🧾", "History", "Recently finished flips"),
    "profit": ("💰", "Profit", "Day, week, month, all time"),
    "settings": ("⚙️", "Settings", "Risk settings, blacklist, whitelist"),
    "feed": ("📣", "Feed", "Where and what SkyBz posts"),
    "diagnostic": ("🩺", "Diagnostic", "Backend health and the audit log"),
}


class Menu(discord.ui.View):
    """A view only the owner and the allowlist can use."""

    def __init__(self, bot, timeout=600):
        super().__init__(timeout=timeout)
        self.bot = bot

    async def interaction_check(self, interaction: discord.Interaction) -> bool:
        if not self.bot.settings.allowed(interaction.user.id):
            await interaction.response.send_message("🚫 This bot only answers its owner.", ephemeral=True)
            return False
        return True

    async def on_error(self, interaction: discord.Interaction, error: Exception, _item):
        if isinstance(error, BackendError):
            return await backend_error(interaction, error)
        log.exception("menu failed", exc_info=error)
        await reply(interaction, "Something went wrong in that menu.")


class PageSelect(discord.ui.Select):
    """'Open a page…': the other menus, from any menu."""

    def __init__(self, bot, exclude=(), row=None):
        options = [discord.SelectOption(label=label, value=key, emoji=icon, description=desc) for key, (icon, label, desc) in PAGES.items() if key not in exclude]
        super().__init__(placeholder="Open a page…", options=options, row=row)
        self.bot = bot

    async def callback(self, interaction: discord.Interaction):
        await open_page(self.bot, interaction, self.values[0])


async def open_page(bot, interaction: discord.Interaction, page: str, **kw):
    """Sends one page as a new private message (from a command or another menu)."""
    if not interaction.response.is_done():
        await interaction.response.defer(ephemeral=True, thinking=True)
    embed, view = await PAGE_BUILDERS[page](bot, interaction, **kw)
    await reply(interaction, embed=embed, view=view)


async def refresh(interaction: discord.Interaction, embed, view):
    """Redraws the menu the button was pressed on."""
    await interaction.response.edit_message(embed=embed, view=view)


# --- /status --------------------------------------------------------------------------------------------------------


class Dashboard(Menu):
    """Under /status. Mode buttons act at once; Kill, going live and the resets ask to confirm."""

    def __init__(self, bot, orders):
        super().__init__(bot)
        c = orders["manager"]["control"]
        x = orders.get("executor") or {}
        self.live.label = "Back to paper" if not c.get("dryRun") else "Go live"
        self.live.emoji = "📝" if not c.get("dryRun") else "💰"
        self.reset.disabled = not c.get("killed")
        self.resume.disabled = not x.get("fault")
        self.liquidate.disabled = bool(c.get("killed")) or c.get("mode") == "liquidating"
        self.add_item(PageSelect(bot, row=2))
        self.dry_run = bool(c.get("dryRun"))

    async def _redraw(self, interaction):
        embed, view = await build_status(self.bot, interaction)
        await interaction.edit_original_response(embed=embed, view=view)

    async def _control(self, interaction, action, **kw):
        # Acknowledge the click on the dashboard itself, report in a follow-up, then redraw the dashboard.
        await interaction.response.defer()
        await run_control(self.bot, interaction, action, **kw)
        try:
            await self._redraw(interaction)
        except discord.HTTPException:
            pass

    @discord.ui.button(label="Start", emoji="▶️", style=discord.ButtonStyle.success, row=0)
    async def start(self, interaction: discord.Interaction, _b):
        await self._control(interaction, "start")

    @discord.ui.button(label="Pause", emoji="⏸️", style=discord.ButtonStyle.secondary, row=0)
    async def pause(self, interaction: discord.Interaction, _b):
        await self._control(interaction, "pause")

    @discord.ui.button(label="Stop", emoji="⏹️", style=discord.ButtonStyle.secondary, row=0)
    async def stop_(self, interaction: discord.Interaction, _b):
        await self._control(interaction, "stop")

    @discord.ui.button(label="Kill", emoji="🛑", style=discord.ButtonStyle.danger, row=0)
    async def kill(self, interaction: discord.Interaction, _b):
        await confirm_kill(self.bot, interaction)

    @discord.ui.button(label="Refresh", emoji="🔄", style=discord.ButtonStyle.primary, row=0)
    async def refresh_(self, interaction: discord.Interaction, _b):
        embed, view = await build_status(self.bot, interaction)
        await refresh(interaction, embed, view)

    @discord.ui.button(label="Go live", style=discord.ButtonStyle.secondary, row=1)
    async def live(self, interaction: discord.Interaction, _b):
        if not self.dry_run:
            return await run_control(self.bot, interaction, "dryRun", value=True)

        async def go(i):
            await run_control(self.bot, i, "dryRun", value=False)

        await ask_confirm(
            interaction,
            "💰 **Live trading** places real orders with real coins through the in-game executor, starting with the conservative "
            "live limits (10M budget, 3 orders). Automating the game breaks Hypixel's rules and can get the account banned. Turn dry run off?",
            go,
            "Go live",
        )

    @discord.ui.button(label="Liquidate", emoji="🧹", style=discord.ButtonStyle.secondary, row=1)
    async def liquidate(self, interaction: discord.Interaction, _b):
        async def go(i):
            await run_control(self.bot, i, "liquidate")

        await ask_confirm(
            interaction,
            "Liquidate? SkyBz **buys nothing more**: it cancels what is left of every buy order, sells everything it holds "
            "(still at the best price above break-even) and collects it, then **stops by itself** once Manage Orders is empty. "
            "Press Start at any time to go back to normal.",
            go,
            "Liquidate",
            danger=False,
        )

    @discord.ui.button(label="Reset kill switch", emoji="🔓", style=discord.ButtonStyle.secondary, row=1)
    async def reset(self, interaction: discord.Interaction, _b):
        async def go(i):
            await run_control(self.bot, i, "resetKill")

        await ask_confirm(interaction, "Reset the kill switch? SkyBz stays **stopped** until you press Start.", go, "Reset", danger=False)

    @discord.ui.button(label="Resume executor", emoji="🎮", style=discord.ButtonStyle.secondary, row=1)
    async def resume(self, interaction: discord.Interaction, _b):
        async def go(i):
            await run_control(self.bot, i, "resumeExecutor")

        await ask_confirm(
            interaction,
            "The executor stopped because it could not tell what happened to an order. "
            "Whatever was in flight is settled from Manage Orders when it resumes. Resume?",
            go,
            "Resume",
            danger=False,
        )


async def build_status(bot, _interaction):
    orders = await bot.api.orders()
    health = await bot.api.health()
    try:
        profit = await bot.api.profit()
    except BackendError:
        profit = None
    return embeds.status(orders, health, profit), Dashboard(bot, orders)


# --- /market --------------------------------------------------------------------------------------------------------


class MarketMenu(Menu):
    def __init__(self, bot, flips, count):
        super().__init__(bot)
        self.count = count
        if flips:
            self.pick.options = [
                discord.SelectOption(label=logic.pretty(f["productId"])[:100], value=f["productId"], description=embeds.flip_summary(f)[:100])
                for f in flips[:25]
            ]
        else:
            self.remove_item(self.pick)
        self.add_item(PageSelect(bot, exclude=("market",), row=2))

    @discord.ui.select(placeholder="Look at a product…", row=0)
    async def pick(self, interaction: discord.Interaction, select: discord.ui.Select):
        await open_product(self.bot, interaction, select.values[0])

    @discord.ui.button(label="Refresh", emoji="🔄", style=discord.ButtonStyle.primary, row=1)
    async def refresh_(self, interaction: discord.Interaction, _b):
        embed, view = await build_market(self.bot, interaction, count=self.count)
        await refresh(interaction, embed, view)

    @discord.ui.button(label="Any product…", emoji="🔍", style=discord.ButtonStyle.secondary, row=1)
    async def search(self, interaction: discord.Interaction, _b):
        await interaction.response.send_modal(ProductModal(self.bot))


class ProductModal(discord.ui.Modal, title="Look at a product"):
    product = discord.ui.TextInput(label="Product id or name", placeholder="ENCHANTED_DIAMOND or enchanted diamond", max_length=64)

    def __init__(self, bot):
        super().__init__()
        self.bot = bot

    async def on_submit(self, interaction: discord.Interaction):
        await open_product(self.bot, interaction, self.product.value)


async def open_product(bot, interaction: discord.Interaction, product: str):
    pid = logic.norm_product(product)
    try:
        d = await bot.api.product(pid)
    except BackendError as e:
        if e.status == 404:
            return await reply(interaction, f"No product called `{pid}` on the Bazaar.")
        raise
    await reply(interaction, embed=embeds.product(d))


async def build_market(bot, _interaction, count=10):
    data = await bot.api.flips(limit=count)
    return embeds.flips(data), MarketMenu(bot, data.get("flips") or [], count)


# --- /orders --------------------------------------------------------------------------------------------------------


class OrdersMenu(Menu):
    def __init__(self, bot, data):
        super().__init__(bot)
        buying = [f for f in data["manager"]["open"] if f["state"] == "buying"]
        if buying:
            self.stop_buying.options = [
                discord.SelectOption(
                    label=f"{logic.pretty(f['productId'])} ({f['id']})"[:100],
                    value=f["id"],
                    description=f"bought {f['buy']['filled']:,} of {f['buy']['amount']:,} at {embeds.coins(f['buy']['price'])}"[:100],
                )
                for f in buying[:25]
            ]
        else:
            self.remove_item(self.stop_buying)
        self.add_item(PageSelect(bot, exclude=("orders",), row=2))

    @discord.ui.select(placeholder="Stop buying on…  (what it bought is still sold)", row=0)
    async def stop_buying(self, interaction: discord.Interaction, select: discord.ui.Select):
        flip = select.values[0]
        try:
            await self.bot.api.cancel_flip(flip, by=who(interaction.user))
        except BackendError as e:
            return await backend_error(interaction, e)
        await reply(interaction, f"✅ Stopped buying on `{flip}`. Anything already bought will be sold.")

    @discord.ui.button(label="Refresh", emoji="🔄", style=discord.ButtonStyle.primary, row=1)
    async def refresh_(self, interaction: discord.Interaction, _b):
        embed, view = await build_orders(self.bot, interaction)
        await refresh(interaction, embed, view)

    @discord.ui.button(label="History", emoji="🧾", style=discord.ButtonStyle.secondary, row=1)
    async def history(self, interaction: discord.Interaction, _b):
        await open_page(self.bot, interaction, "history")

    @discord.ui.button(label="Profit", emoji="💰", style=discord.ButtonStyle.secondary, row=1)
    async def profit(self, interaction: discord.Interaction, _b):
        await open_page(self.bot, interaction, "profit")


async def build_orders(bot, _interaction):
    data = await bot.api.orders()
    return embeds.orders(data), OrdersMenu(bot, data)


async def build_history(bot, _interaction, count=20):
    return embeds.history(await bot.api.history(count)), None


async def build_profit(bot, _interaction):
    return embeds.profit(await bot.api.profit()), None


# --- /settings ------------------------------------------------------------------------------------------------------


class SettingsMenu(Menu):
    def __init__(self, bot, cfg):
        super().__init__(bot)
        self.cfg = cfg
        self.pick.options = [
            discord.SelectOption(label=label[:100], value=name, description=f"now {logic.format_value(kind, cfg.get(name))}"[:100])
            for name, (kind, label, _c) in logic.SETTINGS.items()
        ][:25]
        self.add_item(PageSelect(bot, exclude=("settings",), row=2))

    @discord.ui.select(placeholder="Change a setting…", row=0)
    async def pick(self, interaction: discord.Interaction, select: discord.ui.Select):
        await interaction.response.send_modal(SettingModal(self.bot, select.values[0], self.cfg))

    @discord.ui.button(label="Blacklist", emoji="⛔", style=discord.ButtonStyle.secondary, row=1)
    async def blacklist(self, interaction: discord.Interaction, _b):
        await open_list(self.bot, interaction, "blacklist")

    @discord.ui.button(label="Whitelist", emoji="✅", style=discord.ButtonStyle.secondary, row=1)
    async def whitelist(self, interaction: discord.Interaction, _b):
        await open_list(self.bot, interaction, "whitelist")

    @discord.ui.button(label="Refresh", emoji="🔄", style=discord.ButtonStyle.primary, row=1)
    async def refresh_(self, interaction: discord.Interaction, _b):
        embed, view = await build_settings(self.bot, interaction)
        await refresh(interaction, embed, view)


class SettingModal(discord.ui.Modal):
    def __init__(self, bot, name, cfg):
        kind, label, _ = logic.SETTINGS[name]
        super().__init__(title=label[:45])
        self.bot, self.name = bot, name
        hint = {"coins": "e.g. 50m, 2.5b, 750k", "pct": "e.g. 2% or 0.5%", "int": "a whole number", "bool": "on or off"}.get(kind, "a number")
        old = cfg.get(name)
        # Coins in full, so submitting the form unchanged does not round the value.
        default = f"{int(old):,}" if kind == "coins" and old is not None else logic.format_value(kind, old)
        self.value = discord.ui.TextInput(label=f"New value ({hint})"[:45], default=default, max_length=32)
        self.add_item(self.value)

    async def on_submit(self, interaction: discord.Interaction):
        await set_setting(self.bot, interaction, self.name, self.value.value)


async def set_setting(bot, interaction: discord.Interaction, name: str, raw: str):
    """Reads and applies one typed setting; raising a limit asks to confirm."""
    kind, label, _ = logic.SETTINGS[name]
    try:
        new = logic.parse_value(kind, raw)
    except ValueError as e:
        return await reply(interaction, f"Couldn't read `{raw}` for {label}: {e}.")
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


async def build_settings(bot, _interaction):
    cfg = await bot.api.risk()
    return embeds.risk(cfg), SettingsMenu(bot, cfg)


LISTS = {
    "blacklist": ("⛔ Blacklist", "Products SkyBz never trades."),
    "whitelist": ("✅ Whitelist", "When not empty, the only products SkyBz trades."),
}


class ListMenu(Menu):
    def __init__(self, bot, field, items):
        super().__init__(bot)
        self.field = field
        if items:
            self.remove.options = [discord.SelectOption(label=logic.pretty(p)[:100], value=p) for p in items[:25]]
        else:
            self.remove_item(self.remove)
            self.clear.disabled = True

    @discord.ui.select(placeholder="Remove…", row=0)
    async def remove(self, interaction: discord.Interaction, select: discord.ui.Select):
        await edit_list(self.bot, interaction, self.field, "remove", select.values[0])

    @discord.ui.button(label="Add…", emoji="➕", style=discord.ButtonStyle.success, row=1)
    async def add(self, interaction: discord.Interaction, _b):
        await interaction.response.send_modal(ListAddModal(self.bot, self.field))

    @discord.ui.button(label="Clear", emoji="🗑️", style=discord.ButtonStyle.danger, row=1)
    async def clear(self, interaction: discord.Interaction, _b):
        field = self.field

        async def go(i):
            cfg = await self.bot.api.risk()
            await self.bot.api.set_risk({**cfg, field: []}, by=who(i.user))
            await reply(i, f"✅ {field.capitalize()} emptied.")

        extra = " SkyBz may then trade **any** product." if field == "whitelist" else ""
        await ask_confirm(interaction, f"Empty the {field}?{extra}", go, "Empty it")

    @discord.ui.button(label="Refresh", emoji="🔄", style=discord.ButtonStyle.primary, row=1)
    async def refresh_(self, interaction: discord.Interaction, _b):
        embed, view = await build_list(self.bot, self.field)
        await refresh(interaction, embed, view)


class ListAddModal(discord.ui.Modal):
    def __init__(self, bot, field):
        super().__init__(title=f"Add to the {field}")
        self.bot, self.field = bot, field
        self.product = discord.ui.TextInput(label="Product id or name", placeholder="ENCHANTED_DIAMOND", max_length=64)
        self.add_item(self.product)

    async def on_submit(self, interaction: discord.Interaction):
        await edit_list(self.bot, interaction, self.field, "add", self.product.value)


async def edit_list(bot, interaction, field, op, product):
    cfg = await bot.api.risk()
    try:
        items, msg = logic.edit_list(cfg.get(field), op, product)
    except ValueError as e:
        return await reply(interaction, str(e))
    if items != cfg.get(field):
        await bot.api.set_risk({**cfg, field: items}, by=who(interaction.user))
    await reply(interaction, f"✅ {field.capitalize()}: {msg}. Now: {', '.join(items) or 'empty'}.")


async def build_list(bot, field):
    cfg = await bot.api.risk()
    items = cfg.get(field) or []
    title, desc = LISTS[field]
    e = embeds.base(title, embeds.CYAN, description=desc)
    e.add_field(name=f"{len(items)} products", value=", ".join(logic.pretty(p) for p in items)[:1000] or "empty", inline=False)
    return e, ListMenu(bot, field, items)


async def open_list(bot, interaction, field):
    await interaction.response.defer(ephemeral=True, thinking=True)
    embed, view = await build_list(bot, field)
    await reply(interaction, embed=embed, view=view)


# --- /feed ----------------------------------------------------------------------------------------------------------


def feed_embed(bot, guild_id):
    dm = bot.store.dm()
    if guild_id:
        g = bot.store.guild(guild_id)
        e = embeds.base("📣 Feed for this server", embeds.CYAN)
        e.add_field(name="Channel", value=f"<#{g['feed_channel']}>" if g.get("feed_channel") else "off")
        e.add_field(name="Big flips from", value=f"{embeds.coins(g['min_flip_profit_per_hour'])}/h")
        e.add_field(name="Daily digest", value="off" if g.get("digest_hour") is None else f"{g['digest_hour']:02d}:00 UTC")
        e.add_field(name="Events posted", value=", ".join(EVENTS[k] for k in g["events"] if k in EVENTS) or "nothing", inline=False)
    else:
        e = embeds.base("📣 Alerts in your DMs", embeds.CYAN)
    e.add_field(name="DM alerts", value="on" if dm.get("enabled") else "off")
    if not guild_id:
        e.add_field(name="Events sent to DMs", value=", ".join(EVENTS[k] for k in dm["events"] if k in EVENTS) or "nothing", inline=False)
    return e


class FeedMenu(Menu):
    """Channel, events, DM alerts, threshold and digest: in a server for that server's feed, in DMs for the DM alerts."""

    def __init__(self, bot, guild_id):
        super().__init__(bot)
        self.guild_id = guild_id
        current = set(bot.store.guild(guild_id)["events"] if guild_id else bot.store.dm()["events"])
        self.events.options = [discord.SelectOption(label=label[:100], value=key, default=key in current) for key, label in EVENTS.items()]
        self.events.max_values = len(EVENTS)
        self.dm.label = "DM alerts: on" if bot.store.dm().get("enabled") else "DM alerts: off"
        if not guild_id:
            for item in (self.channel, self.off, self.numbers):
                self.remove_item(item)

    async def _redraw(self, interaction):
        await interaction.edit_original_response(embed=feed_embed(self.bot, self.guild_id), view=FeedMenu(self.bot, self.guild_id))

    @discord.ui.select(cls=discord.ui.ChannelSelect, channel_types=[discord.ChannelType.text, discord.ChannelType.news], placeholder="Post the feed to…", row=0)
    async def channel(self, interaction: discord.Interaction, select: discord.ui.ChannelSelect):
        channel = interaction.guild.get_channel(select.values[0].id)
        perms = channel.permissions_for(interaction.guild.me) if channel else None
        if not (perms and perms.send_messages and perms.embed_links):
            return await reply(interaction, f"I can't post embeds in <#{select.values[0].id}>: give me Send Messages and Embed Links there.")
        await self.bot.store.update_guild(self.guild_id, feed_channel=channel.id)
        log.info("%s set the feed channel to #%s", who(interaction.user), channel)
        await refresh(interaction, feed_embed(self.bot, self.guild_id), FeedMenu(self.bot, self.guild_id))

    @discord.ui.select(placeholder="Events to post", min_values=0, row=1)
    async def events(self, interaction: discord.Interaction, select: discord.ui.Select):
        if self.guild_id:
            await self.bot.store.update_guild(self.guild_id, events=list(select.values))
        else:
            await self.bot.store.update_dm(events=list(select.values))
        log.info("%s set feed events for %s: %s", who(interaction.user), self.guild_id or "DMs", select.values)
        await refresh(interaction, feed_embed(self.bot, self.guild_id), FeedMenu(self.bot, self.guild_id))

    @discord.ui.button(label="Feed off", emoji="🔕", style=discord.ButtonStyle.secondary, row=2)
    async def off(self, interaction: discord.Interaction, _b):
        await self.bot.store.update_guild(self.guild_id, feed_channel=None)
        await refresh(interaction, feed_embed(self.bot, self.guild_id), FeedMenu(self.bot, self.guild_id))

    @discord.ui.button(label="DM alerts", emoji="✉️", style=discord.ButtonStyle.secondary, row=2)
    async def dm(self, interaction: discord.Interaction, _b):
        on = not self.bot.store.dm().get("enabled")
        if on:
            try:
                await interaction.user.send("✅ SkyBz will DM you alerts here. Pick which with `/feed` in this DM.")
            except discord.HTTPException:
                return await reply(interaction, "I can't DM you: allow direct messages from server members, then try again.")
        await self.bot.store.update_dm(enabled=on)
        await refresh(interaction, feed_embed(self.bot, self.guild_id), FeedMenu(self.bot, self.guild_id))

    @discord.ui.button(label="Threshold & digest…", emoji="🔢", style=discord.ButtonStyle.secondary, row=2)
    async def numbers(self, interaction: discord.Interaction, _b):
        await interaction.response.send_modal(FeedNumbersModal(self.bot, self.guild_id))


class FeedNumbersModal(discord.ui.Modal, title="Feed numbers"):
    def __init__(self, bot, guild_id):
        super().__init__()
        self.bot, self.guild_id = bot, guild_id
        g = bot.store.guild(guild_id)
        self.threshold = discord.ui.TextInput(label="Post big flips from (profit per hour)", default=embeds.coins(g["min_flip_profit_per_hour"]), max_length=16)
        self.digest = discord.ui.TextInput(
            label="Daily digest hour, UTC 0-23 (blank: off)", default="" if g.get("digest_hour") is None else str(g["digest_hour"]), required=False, max_length=2
        )
        self.add_item(self.threshold)
        self.add_item(self.digest)

    async def on_submit(self, interaction: discord.Interaction):
        try:
            v = logic.parse_value("coins", self.threshold.value)
        except ValueError as e:
            return await reply(interaction, f"Couldn't read `{self.threshold.value}`: {e}.")
        raw = self.digest.value.strip()
        if raw and not (raw.isdigit() and 0 <= int(raw) <= 23):
            return await reply(interaction, f"The digest hour is 0-23 or blank, not `{raw}`.")
        hour = int(raw) if raw else None
        await self.bot.store.update_guild(self.guild_id, min_flip_profit_per_hour=v, digest_hour=hour)
        digest = "off" if hour is None else f"at {hour:02d}:00 UTC"
        await reply(interaction, f"✅ Big flips from {embeds.coins(v)}/h; digest {digest}.")


async def build_feed(bot, interaction):
    return feed_embed(bot, interaction.guild_id), FeedMenu(bot, interaction.guild_id)


# --- /diagnostic ----------------------------------------------------------------------------------------------------


class DiagnosticMenu(Menu):
    def __init__(self, bot):
        super().__init__(bot)
        self.add_item(PageSelect(bot, exclude=("diagnostic",), row=1))

    @discord.ui.button(label="Audit log", emoji="📜", style=discord.ButtonStyle.secondary, row=0)
    async def audit(self, interaction: discord.Interaction, _b):
        data = await self.bot.api.audit(20)
        await reply(interaction, embed=embeds.audit(data.get("entries") or []))

    @discord.ui.button(label="Refresh", emoji="🔄", style=discord.ButtonStyle.primary, row=0)
    async def refresh_(self, interaction: discord.Interaction, _b):
        embed, view = await build_diagnostic(self.bot, interaction)
        await refresh(interaction, embed, view)


async def build_diagnostic(bot, _interaction):
    h = await bot.api.health()
    try:
        ms = await bot.api.market_status()
    except BackendError:
        ms = {}
    return embeds.diagnostic(h, ms), DiagnosticMenu(bot)


PAGE_BUILDERS = {
    "status": build_status,
    "orders": build_orders,
    "market": build_market,
    "history": build_history,
    "profit": build_profit,
    "settings": build_settings,
    "feed": build_feed,
    "diagnostic": build_diagnostic,
}
