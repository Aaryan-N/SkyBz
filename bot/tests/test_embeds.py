"""Builds every embed from real backend responses (tests/fixtures, captured from a running backend) and checks
Discord's size limits."""

import json
import os
import unittest

from skybz_bot import embeds

FIX = os.path.join(os.path.dirname(__file__), "fixtures")


def load(name):
    with open(os.path.join(FIX, name), encoding="utf-8") as f:
        return json.load(f)


class EmbedTest(unittest.TestCase):
    def check(self, e):
        d = e.to_dict()
        self.assertLessEqual(len(d.get("title", "")), 256)
        self.assertLessEqual(len(d.get("description") or ""), 4096)
        self.assertLessEqual(len(d.get("fields", [])), 25)
        for f in d.get("fields", []):
            self.assertLessEqual(len(f["name"]), 256)
            self.assertTrue(0 < len(f["value"]) <= 1024, f)
        self.assertLessEqual(len(e), 6000)
        return d

    def test_all_embeds_render_within_limits(self):
        orders, health, profit = load("orders.json"), load("health.json"), load("profit.json")
        self.check(embeds.status(orders, health, profit))
        self.check(embeds.status(orders, health, None))
        self.check(embeds.flips(load("flips.json")))
        self.check(embeds.product(load("product.json")))
        self.check(embeds.orders(orders))
        self.check(embeds.history(load("history.json")))
        self.check(embeds.profit(profit))
        self.check(embeds.risk(load("risk.json")))
        self.check(embeds.audit(load("audit.json")["entries"]))
        self.check(embeds.diagnostic(health, load("market_status.json")))
        self.check(embeds.big_flips(load("flips.json")["flips"]))
        for n in load("notices.json")["notices"]:
            self.check(embeds.notice(n))

    def test_killed_status_says_so(self):
        orders = load("orders.json")
        orders["manager"]["control"].update(killed=True, killReason="smoke test", killedAt=1796893618759)
        d = self.check(embeds.status(orders, load("health.json")))
        self.assertIn("KILLED", d["title"])
        self.assertIn("smoke test", d["description"])

    def test_live_status_shows_the_executor(self):
        orders = load("orders.json")
        orders["manager"]["control"]["dryRun"] = False
        d = self.check(embeds.status(orders, load("health.json")))
        self.assertTrue(any(f["name"] == "Executor" and "not connected" in f["value"] for f in d["fields"]))
        orders["executor"] = {"connected": True, "fault": "no answer from the executor for command 7 (place) in 120 s"}
        d = self.check(embeds.status(orders, load("health.json")))
        self.assertTrue(any("FAULT" in f["value"] and "Resume executor" in f["value"] for f in d["fields"]))

    def test_empty_states(self):
        self.check(embeds.flips({"flips": [], "lastUpdated": 0}))
        self.check(embeds.history({"flips": []}))
        self.check(embeds.profit({"paper": True, "windows": {}, "daily": [], "equity": []}))
        self.check(embeds.audit([]))

    def test_stop_loss_is_red(self):
        n = load("notices.json")["notices"][3]
        self.assertEqual(embeds.notice(n).color.value, embeds.RED)


if __name__ == "__main__":
    unittest.main()
