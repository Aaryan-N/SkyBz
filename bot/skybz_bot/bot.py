"""The SkyBz bot: slash commands locked to the owner (plus the optional allowlist). Commands are added feature by
feature; every command that changes something goes through the backend, which writes it to the audit log."""

import logging

import discord
from discord import app_commands

from . import embeds
from .api import Backend, BackendError
from .store import Store

log = logging.getLogger("skybz.bot")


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
        self.api = Backend(settings.backend_url, settings.admin_token)
        self.store = Store(settings.data_dir)
        self.tree = Tree(self)
        self.tree.on_error = self.on_command_error
        register_commands(self)

    async def setup_hook(self):
        synced = await self.tree.sync()
        log.info("synced %d slash commands", len(synced))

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
        if interaction.response.is_done():
            await interaction.followup.send(msg, ephemeral=True)
        else:
            await interaction.response.send_message(msg, ephemeral=True)


def register_commands(bot: SkyBzBot):
    tree = bot.tree

    @tree.command(name="diagnostic", description="Backend health: version, uptime, database")
    async def diagnostic(interaction: discord.Interaction):
        h = await bot.api.health()
        await interaction.response.send_message(embed=embeds.health(h, footer=bot.settings.name), ephemeral=True)
