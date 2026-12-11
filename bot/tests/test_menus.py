"""Builds every menu offline from the captured backend responses and checks Discord's component limits: at most five
rows, five buttons or one select per row, 25 options per select, and labels and descriptions within 100 characters."""

import asyncio
import json
import os
import tempfile
import unittest

import discord

from skybz_bot import menus
from skybz_bot.config import load as load_settings
from skybz_bot.store import Store

FIX = os.path.join(os.path.dirname(__file__), "fixtures")


def load(name):
    with open(os.path.join(FIX, name), encoding="utf-8") as f:
        return json.load(f)


class FakeBot:
    def __init__(self, data_dir):
        env = {"DISCORD_TOKEN": "x", "BOT_OWNER_ID": "42", "ADMIN_TOKEN": "0123456789abcdef", "BOT_DATA_DIR": data_dir}
        self.settings = load_settings(env)
        self.store = Store(data_dir)


class MenuTest(unittest.TestCase):
    def check(self, view):
        rows = {}
        for item in view.children:
            rows.setdefault(item.row, []).append(item)
            if isinstance(item, discord.ui.Select) and not isinstance(item, discord.ui.ChannelSelect):
                self.assertTrue(1 <= len(item.options) <= 25, item.placeholder)
                self.assertLessEqual(item.max_values, len(item.options))
                for o in item.options:
                    self.assertLessEqual(len(o.label), 100)
                    self.assertLessEqual(len(o.description or ""), 100)
            if isinstance(item, discord.ui.Button):
                self.assertLessEqual(len(item.label or ""), 80)
        self.assertLessEqual(len(rows), 5)
        for row, items in rows.items():
            selects = [i for i in items if isinstance(i, discord.ui.Select)]
            self.assertTrue(len(selects) <= 1 and (not selects or len(items) == 1), f"row {row}")
            self.assertLessEqual(len(items), 5, f"row {row}")
        view.to_components()
        return view

    def test_every_menu_fits(self):
        async def build():
            with tempfile.TemporaryDirectory() as d:
                bot = FakeBot(d)
                orders = load("orders.json")
                self.check(menus.Dashboard(bot, orders))
                self.check(menus.MarketMenu(bot, load("flips.json")["flips"], 10))
                self.check(menus.MarketMenu(bot, [], 10))
                self.check(menus.OrdersMenu(bot, orders))
                self.check(menus.SettingsMenu(bot, load("risk.json")))
                self.check(menus.ListMenu(bot, "blacklist", ["ENCHANTED_DIAMOND"]))
                self.check(menus.ListMenu(bot, "whitelist", []))
                self.check(menus.FeedMenu(bot, 123))
                self.check(menus.FeedMenu(bot, None))
                self.check(menus.DiagnosticMenu(bot))
                menus.SettingModal(bot, "budgetCap", load("risk.json"))
                menus.FeedNumbersModal(bot, 123)
                self.assertIn("server", menus.feed_embed(bot, 123).title)

        asyncio.run(build())

    def test_dashboard_buttons_follow_the_state(self):
        async def build():
            with tempfile.TemporaryDirectory() as d:
                bot = FakeBot(d)
                orders = load("orders.json")
                orders["manager"]["control"].update(dryRun=True, killed=False)
                v = menus.Dashboard(bot, orders)
                self.assertEqual(v.live.label, "Go live")
                self.assertTrue(v.reset.disabled)
                self.assertTrue(v.resume.disabled)
                orders["manager"]["control"].update(dryRun=False, killed=True)
                orders["executor"] = {"connected": True, "fault": "lost track of an order"}
                v = menus.Dashboard(bot, orders)
                self.assertEqual(v.live.label, "Back to paper")
                self.assertFalse(v.reset.disabled)
                self.assertFalse(v.resume.disabled)

        asyncio.run(build())

    def test_the_coin_setting_form_keeps_the_exact_value(self):
        async def build():
            with tempfile.TemporaryDirectory() as d:
                m = menus.SettingModal(FakeBot(d), "budgetCap", {"budgetCap": 1_234_567_890})
                self.assertEqual(m.value.default, "1,234,567,890")

        asyncio.run(build())


if __name__ == "__main__":
    unittest.main()
