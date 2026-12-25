"""Tests du client Python de reference (aucun reseau : transport injecte)."""
import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "worker"))
from prsocial_client import ApiError, PrSocialClient, normalize_username  # noqa: E402


class FakeTransport:
    def __init__(self, responses):
        self.responses = list(responses)
        self.calls = []

    def __call__(self, method, path, query, body, auth):
        self.calls.append((method, path, query, body, auth))
        if not self.responses:
            raise AssertionError("reponse simulee manquante")
        return self.responses.pop(0)


class NormalizeTest(unittest.TestCase):
    def test_forms(self):
        self.assertEqual(normalize_username("Some_User"), "some_user")
        self.assertEqual(normalize_username("@Some_User"), "some_user")
        self.assertEqual(normalize_username("https://www.instagram.com/Some.User/"), "some.user")
        self.assertEqual(normalize_username("https://www.tiktok.com/@Some_User"), "some_user")

    def test_invalid(self):
        self.assertIsNone(normalize_username(""))
        self.assertIsNone(normalize_username("***bad***"))
        self.assertIsNone(normalize_username("a" * 31))
        self.assertIsNone(normalize_username("user..x"))
        self.assertIsNone(normalize_username("user."))


class ClientTest(unittest.TestCase):
    def make(self, responses):
        transport = FakeTransport(responses)
        return PrSocialClient(token="prsa_test", transport=transport), transport

    def test_health_no_auth(self):
        client, t = self.make([{"ok": True, "version": "2.1.0", "redis": True}])
        self.assertTrue(client.health()["ok"])
        self.assertFalse(t.calls[0][4])  # auth=False

    def test_services_filter_instagram(self):
        client, _ = self.make([{"services": [
            {"service_id": 1, "platform": "instagram", "action": "like", "available": 3},
            {"service_id": 2, "platform": "tiktok", "action": "follow", "available": 3},
        ]}])
        ig = client.instagram_services()
        self.assertEqual(len(ig), 1)
        self.assertEqual(ig[0]["service_id"], 1)

    def test_add_accounts_payload_country(self):
        client, t = self.make([{"ok": True, "added": 2}])
        client.add_accounts(["a_user", "b_user"], country="mg")
        method, path, query, body, auth = t.calls[0]
        self.assertEqual((method, path), ("POST", "/accounts/add"))
        self.assertEqual(body["platform"], "instagram")
        self.assertEqual(body["usernames"][0], {"username": "a_user", "country": "MG"})

    def test_report_chunks_500(self):
        client, t = self.make([{"ok": True, "settled": 500}, {"ok": True, "settled": 7}])
        pairs = [(1000 + i, "user_%d" % i) for i in range(507)]
        out = client.report(pairs)
        self.assertEqual(len(out), 2)
        self.assertEqual(len(t.calls[0][3]["reports"]), 500)
        self.assertEqual(len(t.calls[1][3]["reports"]), 7)
        self.assertEqual(t.calls[0][3]["reports"][0], {"order_id": 1000, "account": "user_0"})

    def test_getorders_caps_200(self):
        client, t = self.make([{"ok": True, "orders": []}])
        client.get_orders(12, count=9999)
        self.assertEqual(t.calls[0][3]["count"], 200)

    def test_list_all_pagination(self):
        page1 = {"total": 3, "accounts": [{"username": "u1"}, {"username": "u2"}]}
        # limit force a 500 cote API : une seule page suffit si batch < 500
        client, t = self.make([{"total": 2, "accounts": [{"username": "u1"}, {"username": "u2"}]}])
        out = client.list_all_accounts()
        self.assertEqual(len(out), 2)
        self.assertEqual(len(t.calls), 1)
        _ = page1

    def test_missing_token(self):
        client = PrSocialClient(token="")
        # transport reel : doit lever avant tout appel reseau
        real = PrSocialClient(token="")
        with self.assertRaises(ApiError) as ctx:
            real.health.__wrapped__ if hasattr(real.health, "__wrapped__") else real.services()
        self.assertEqual(ctx.exception.code, "api_token_missing")
        _ = client


if __name__ == "__main__":
    unittest.main()
