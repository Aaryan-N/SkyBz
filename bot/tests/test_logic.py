import unittest

from skybz_bot import logic


class ParseTest(unittest.TestCase):
    def test_coins_pct_int_number(self):
        self.assertEqual(logic.parse_value("coins", "50m"), 50_000_000)
        self.assertEqual(logic.parse_value("pct", "2%"), 0.02)
        self.assertEqual(logic.parse_value("pct", "2"), 0.02)
        self.assertEqual(logic.parse_value("pct", "0.5"), 0.5)
        self.assertEqual(logic.parse_value("int", "14"), 14)
        self.assertEqual(logic.parse_value("number", "1.5"), 1.5)

    def test_bad_values_explain_themselves(self):
        for kind, raw in (("coins", "lots"), ("pct", "150%"), ("int", "2.5"), ("number", "-1"), ("coins", "-5m")):
            with self.assertRaises(ValueError, msg=(kind, raw)):
                logic.parse_value(kind, raw)

    def test_format(self):
        self.assertEqual(logic.format_value("pct", 0.025), "2.5%")
        self.assertEqual(logic.format_value("coins", 100_000_000), "100M")
        self.assertEqual(logic.format_value("int", 14), "14")


class ConfirmTest(unittest.TestCase):
    def test_raising_limits_needs_confirmation_lowering_does_not(self):
        self.assertTrue(logic.needs_confirm("budgetCap", 100_000_000, 200_000_000))
        self.assertFalse(logic.needs_confirm("budgetCap", 100_000_000, 50_000_000))
        self.assertTrue(logic.needs_confirm("maxOpenOrders", 14, 21))
        self.assertFalse(logic.needs_confirm("minMargin", 0.02, 0.05))
        self.assertFalse(logic.needs_confirm("nonsense", 1, 2))

    def test_every_setting_has_a_known_kind(self):
        for name, (kind, label, _) in logic.SETTINGS.items():
            self.assertIn(kind, ("coins", "pct", "int", "number", "bool"), name)
            self.assertLessEqual(len(label), 100)
        self.assertLessEqual(len(logic.SETTINGS), 25)  # Discord's limit on choices


class ListTest(unittest.TestCase):
    def test_edit_list(self):
        items, msg = logic.edit_list([], "add", " enchanted diamond")
        self.assertEqual(items, ["ENCHANTED_DIAMOND"])
        self.assertEqual(logic.edit_list(items, "add", "ENCHANTED_DIAMOND")[1], "ENCHANTED_DIAMOND is already on it")
        self.assertEqual(logic.edit_list(items, "remove", "enchanted_diamond")[0], [])
        with self.assertRaises(ValueError):
            logic.edit_list(items, "add", "  ")


class FeedTest(unittest.TestCase):
    def test_notice_routing(self):
        self.assertEqual(logic.notice_event("stopLoss"), "stoploss")
        self.assertEqual(logic.notice_event("filled"), "fills")
        self.assertEqual(logic.notice_event("something new"), "alerts")
        self.assertEqual(logic.notice_event("action"), "actions")
        self.assertEqual(logic.notice_event("staff"), "staff")
        self.assertEqual(logic.notice_event("rest"), "staff")

    def test_big_flips_are_posted_once_an_hour(self):
        flips = [
            {"productId": "A", "eligible": True, "profitPerHour": 9e6},
            {"productId": "B", "eligible": True, "profitPerHour": 1e6},
            {"productId": "C", "eligible": False, "profitPerHour": 9e9},
        ]
        posted = {}
        self.assertEqual([f["productId"] for f in logic.new_big_flips(flips, 5e6, posted, 1000)], ["A"])
        self.assertEqual(logic.new_big_flips(flips, 5e6, posted, 2000), [])
        self.assertEqual(len(logic.new_big_flips(flips, 5e6, posted, 1000 + 3600)), 1)

    def test_notice_cursor(self):
        self.assertEqual(logic.detect_restart({"boot": None, "seq": 0}, 5, 40), 40)  # first run: no backlog
        self.assertEqual(logic.detect_restart({"boot": 5, "seq": 12}, 5, 40), 12)  # carry on
        self.assertEqual(logic.detect_restart({"boot": 5, "seq": 12}, 6, 3), 0)  # backend restarted


if __name__ == "__main__":
    unittest.main()


class BoolSettingTest(unittest.TestCase):
    def test_on_and_off(self):
        self.assertIs(logic.parse_value("bool", "On"), True)
        self.assertIs(logic.parse_value("bool", "no"), False)
        self.assertEqual(logic.format_value("bool", True), "on")
        with self.assertRaises(ValueError):
            logic.parse_value("bool", "maybe")
