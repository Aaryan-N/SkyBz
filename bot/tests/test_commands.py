"""Builds the bot offline (no Discord connection) and checks every slash command is valid for Discord."""

import asyncio
import tempfile
import unittest

from skybz_bot.config import load

EXPECTED = {
    "status", "start", "pause", "stop", "kill", "resetkill", "dryrun", "resume", "flips", "product", "orders", "cancel",
    "history", "profit", "config", "blacklist", "whitelist", "feed", "audit", "diagnostic",
}


class CommandsTest(unittest.TestCase):
    def test_command_tree(self):
        from skybz_bot.bot import SkyBzBot

        async def build():
            with tempfile.TemporaryDirectory() as d:
                env = {"DISCORD_TOKEN": "x", "BOT_OWNER_ID": "42", "ADMIN_TOKEN": "0123456789abcdef", "BOT_DATA_DIR": d}
                bot = SkyBzBot(load(env))
                try:
                    return [c.to_dict(bot.tree) for c in bot.tree.get_commands()]
                finally:
                    await bot.api.close()

        cmds = asyncio.run(build())
        self.assertEqual({c["name"] for c in cmds}, EXPECTED)
        self.assertLessEqual(len(cmds), 100)

        def walk(c):
            self.assertRegex(c["name"], r"^[-_a-z0-9]{1,32}$")
            self.assertTrue(1 <= len(c.get("description", "x")) <= 100, c["name"])
            for o in c.get("options", []):
                self.assertLessEqual(len(o.get("choices", [])), 25, o["name"])
                walk(o)

        for c in cmds:
            walk(c)


if __name__ == "__main__":
    unittest.main()
