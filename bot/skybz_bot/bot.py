"""The SkyBz bot: seven slash commands locked to the owner (plus the optional allowlist), each opening a menu (see
menus.py). Every change goes through the backend, which writes it to the audit log with the Discord user as the
operator. Dangerous actions (kill switch, live trading, raising the budget or caps) ask for a confirmation button first."""

import logging
import time

import discord
from discord import app_commands

from . import embeds, logic
from .api import Backend, BackendError
from .feed import Feed
from . import menus
from .store import Store
from .views import confirm_kill, reply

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


def register_commands(bot: SkyBzBot):
    tree = bot.tree

    async def product_autocomplete(_interaction: discord.Interaction, current: str):
        cur = logic.norm_product(current)
        ids = await bot.product_ids()
        hits = [i for i in ids if cur in i][:25]
        return [app_commands.Choice(name=logic.pretty(i)[:100], value=i) for i in hits]

    @tree.command(name="status", description="Dashboard: mode, equity, profit; start, pause, stop, go live, and every other page")
    async def status(interaction: discord.Interaction):
        await menus.open_page(bot, interaction, "status")

    @tree.command(name="market", description="The best flips right now, or one product's order book and score")
    @app_commands.describe(product="One product (leave empty for the best flips)", count="How many flips (default 10)")
    @app_commands.autocomplete(product=product_autocomplete)
    async def market(interaction: discord.Interaction, product: str = None, count: app_commands.Range[int, 1, 25] = 10):
        if product:
            await interaction.response.defer(ephemeral=True, thinking=True)
            return await menus.open_product(bot, interaction, product)
        await menus.open_page(bot, interaction, "market", count=count)

    @tree.command(name="orders", description="Open flips; stop buying on one; history and profit")
    async def orders(interaction: discord.Interaction):
        await menus.open_page(bot, interaction, "orders")

    @tree.command(name="settings", description="Risk settings, blacklist and whitelist (raising a limit asks to confirm)")
    async def settings(interaction: discord.Interaction):
        await menus.open_page(bot, interaction, "settings")

    @tree.command(name="feed", description="Where and what SkyBz posts: channel, events, DMs, threshold, digest")
    async def feed(interaction: discord.Interaction):
        await menus.open_page(bot, interaction, "feed")

    @tree.command(name="diagnostic", description="Backend health and the audit log")
    async def diagnostic(interaction: discord.Interaction):
        await menus.open_page(bot, interaction, "diagnostic")

    @tree.command(name="kill", description="KILL SWITCH: cancel every order and block trading until reset")
    @app_commands.describe(reason="Why (kept in the audit log)")
    async def kill(interaction: discord.Interaction, reason: str = None):
        await confirm_kill(bot, interaction, reason)
