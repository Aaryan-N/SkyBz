import unittest

from skybz_bot import fmt
from skybz_bot.config import load


class FmtTest(unittest.TestCase):
    def test_coins(self):
        self.assertEqual(fmt.coins(1_234_567), "1.23M")
        self.assertEqual(fmt.coins(-25_000, sign=True), "-25.0K")
        self.assertEqual(fmt.coins(None), "—")

    def test_parse_coins(self):
        self.assertEqual(fmt.parse_coins("2.5b"), 2_500_000_000)
        self.assertEqual(fmt.parse_coins("1,200,000"), 1_200_000)
        self.assertIsNone(fmt.parse_coins("lots"))


class ConfigTest(unittest.TestCase):
    ENV = {"DISCORD_TOKEN": "x", "BOT_OWNER_ID": "42", "ADMIN_TOKEN": "0123456789abcdef", "BOT_ALLOWED_USER_IDS": "7, 8"}

    def test_only_owner_and_allowlist(self):
        s = load(self.ENV)
        self.assertTrue(s.allowed(42))
        self.assertTrue(s.allowed(7))
        self.assertFalse(s.allowed(9))

    def test_refuses_to_start_without_owner(self):
        with self.assertRaises(SystemExit):
            load({**self.ENV, "BOT_OWNER_ID": ""})


if __name__ == "__main__":
    unittest.main()
