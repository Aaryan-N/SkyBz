"""Buttons: the confirmation step for dangerous actions, and the control panel under /status."""

import logging

import discord

from . import embeds
from .api import BackendError

log = logging.getLogger("skybz.views")


def who(user) -> str:
    """How a Discord user appears in the backend's audit log."""
    return f"{user.name} ({user.id})"


async def reply(interaction: discord.Interaction, text=None, embed=None, view=None, ephemeral=True):
    kw = {"content": text, "embed": embed, "ephemeral": ephemeral}
    if view is not None:
        kw["view"] = view
    if interaction.response.is_done():
        await interaction.followup.send(**kw)
    else:
        await interaction.response.send_message(**kw)


async def backend_error(interaction: discord.Interaction, e: BackendError):
    await reply(interaction, f"⚠️ SkyBz backend: {e.message}")


class ConfirmView(discord.ui.View):
    """Two buttons, Confirm and Cancel, for the person who asked only. `action` is an async callable taking the
    interaction; it runs on Confirm. Nothing happens on Cancel or after 60 seconds."""

    def __init__(self, owner_id: int, action, confirm_label="Confirm", danger=True):
        super().__init__(timeout=60)
        self.owner_id = owner_id
        self.action = action
        self.message = None
        self.confirm.label = confirm_label
        self.confirm.style = discord.ButtonStyle.danger if danger else discord.ButtonStyle.success

    async def interaction_check(self, interaction: discord.Interaction) -> bool:
        if interaction.user.id != self.owner_id:
            await interaction.response.send_message("🚫 Only the person who asked can confirm this.", ephemeral=True)
            return False
        return True

    def _disable(self):
        for item in self.children:
            item.disabled = True

    async def on_timeout(self):
        self._disable()
        if self.message is not None:
            try:
                await self.message.edit(content="⌛ Not confirmed in time; nothing was changed.", view=self)
            except discord.HTTPException:
                pass

    @discord.ui.button(label="Confirm", style=discord.ButtonStyle.danger)
    async def confirm(self, interaction: discord.Interaction, _button: discord.ui.Button):
        self._disable()
        self.stop()
        await interaction.response.edit_message(view=self)
        try:
            await self.action(interaction)
        except BackendError as e:
            await backend_error(interaction, e)

    @discord.ui.button(label="Cancel", style=discord.ButtonStyle.secondary)
    async def cancel(self, interaction: discord.Interaction, _button: discord.ui.Button):
        self._disable()
        self.stop()
        await interaction.response.edit_message(content="Cancelled; nothing was changed.", view=self)


async def ask_confirm(interaction: discord.Interaction, text: str, action, confirm_label="Confirm", danger=True):
    """Shows `text` with Confirm/Cancel buttons; runs `action(interaction)` on Confirm."""
    view = ConfirmView(interaction.user.id, action, confirm_label, danger)
    await reply(interaction, text, view=view)
    try:
        view.message = await interaction.original_response()
    except discord.HTTPException:
        pass


async def run_control(bot, interaction: discord.Interaction, action: str, value=None, reason=None):
    """Sends a control action and reports the new state."""
    try:
        r = await bot.api.control(action, value=value, reason=reason, by=who(interaction.user))
    except BackendError as e:
        return await backend_error(interaction, e)
    icon, label, _ = embeds.mode_of(r.get("control") or {})
    log.info("%s: %s -> %s", who(interaction.user), action, label)
    await reply(interaction, f"{icon} Done: SkyBz is now **{label}**.")


async def confirm_kill(bot, interaction: discord.Interaction, reason=None):
    async def go(i):
        await run_control(bot, i, "kill", reason=reason or f"kill switch from Discord by {interaction.user.name}")

    await ask_confirm(
        interaction,
        "🛑 **Kill switch.** This cancels every open order, claims everything filled, and blocks all trading until you run `/resetkill`. Continue?",
        go,
        confirm_label="Kill everything",
    )


class ControlPanel(discord.ui.View):
    """Buttons under /status. Kill asks for confirmation; the others act at once."""

    def __init__(self, bot, owner_id: int):
        super().__init__(timeout=600)
        self.bot = bot
        self.owner_id = owner_id

    async def interaction_check(self, interaction: discord.Interaction) -> bool:
        if not self.bot.settings.allowed(interaction.user.id):
            await interaction.response.send_message("🚫 This bot only answers its owner.", ephemeral=True)
            return False
        return True

    @discord.ui.button(label="Start", emoji="▶️", style=discord.ButtonStyle.success)
    async def start(self, interaction: discord.Interaction, _b):
        await run_control(self.bot, interaction, "start")

    @discord.ui.button(label="Pause", emoji="⏸️", style=discord.ButtonStyle.secondary)
    async def pause(self, interaction: discord.Interaction, _b):
        await run_control(self.bot, interaction, "pause")

    @discord.ui.button(label="Stop", emoji="⏹️", style=discord.ButtonStyle.secondary)
    async def stop_(self, interaction: discord.Interaction, _b):
        await run_control(self.bot, interaction, "stop")

    @discord.ui.button(label="Kill", emoji="🛑", style=discord.ButtonStyle.danger)
    async def kill(self, interaction: discord.Interaction, _b):
        await confirm_kill(self.bot, interaction)

    @discord.ui.button(label="Refresh", emoji="🔄", style=discord.ButtonStyle.primary)
    async def refresh(self, interaction: discord.Interaction, _b):
        try:
            embed = await self.bot.status_embed()
        except BackendError as e:
            return await backend_error(interaction, e)
        await interaction.response.edit_message(embed=embed, view=self)
