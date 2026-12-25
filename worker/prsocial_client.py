#!/usr/bin/env python3
"""Client Python de reference pour la PR.SOCIAL Worker API v1.

Utile en secours sur le meme telephone via Termux (test des endpoints,
verification d'une cle, diagnostic) pendant que l'app Android fait le gros du travail.
Aucune dependance externe : urllib de la bibliotheque standard.

Exemples :
    export PRSOCIAL_API_KEY=prsa_...
    python3 prsocial_client.py health
    python3 prsocial_client.py services --instagram
    python3 prsocial_client.py accounts-add pseudo1 @pseudo2 --country MG
    python3 prsocial_client.py accounts-list
    python3 prsocial_client.py limits
    python3 prsocial_client.py confirm --post
    python3 prsocial_client.py get-order --service-id 12 --account pseudo1
    python3 prsocial_client.py get-orders --service-id 12 --count 5
    python3 prsocial_client.py check --order-id 123 --account pseudo1
    python3 prsocial_client.py report --order-id 123 --account pseudo1
    python3 prsocial_client.py ignore --order-id 123 --account pseudo1

ATTENTION : ce client ne fait PAS les likes/follows sur Instagram.
Il prend les ordres et les signale. L'action elle-meme se fait dans Instagram
(app Android / navigateur connecte au bon compte), puis seulement on signale.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request

BASE = "https://api.pr.social/api/v1"
USER_AGENT = "PR-Worker-IG-Android/1.0.0 (reference python)"
MAX_REPORT_PER_CALL = 500
MAX_GETORDERS_PER_CALL = 200
MAX_USERNAMES_PER_CALL = 1000


class ApiError(Exception):
    def __init__(self, code: str, retry_after: int = 0, raw: str = ""):
        super().__init__(f"[{code}] retry_after={retry_after}s {raw}".strip())
        self.code = code
        self.retry_after = retry_after
        self.raw = raw


_USERNAME_RE = re.compile(r"^[a-z0-9][a-z0-9._]*$")


def normalize_username(raw: str) -> str | None:
    """Normalisation officielle : minuscules, @ retire, URL -> dernier segment (IG: <=30 car.)."""
    if raw is None:
        return None
    s = str(raw).strip()
    if not s:
        return None
    if "/" in s:
        parts = [p for p in s.rstrip("/").split("/") if p]
        if parts:
            s = parts[-1]
    if s.startswith("@"):
        s = s[1:]
    s = s.lower()
    if not (1 <= len(s) <= 30):
        return None
    if not _USERNAME_RE.match(s):
        return None
    if s.endswith(".") or ".." in s:
        return None
    return s


def chunked(items, size):
    items = list(items)
    for i in range(0, len(items), size):
        yield items[i:i + size]


class PrSocialClient:
    def __init__(self, token: str | None = None, transport=None):
        self.token = (token if token is not None else os.environ.get("PRSOCIAL_API_KEY", "")).strip()
        self._transport = transport  # injectable pour les tests

    # ---------------------------------------------------------------- transport
    def request(self, method: str, path: str, query: dict | None = None,
                body: dict | None = None, auth: bool = True) -> dict:
        if self._transport is not None:
            return self._transport(method, path, query or {}, body, auth)

        params = {}
        if auth:
            if not self.token:
                raise ApiError("api_token_missing", 0, "Definis PRSOCIAL_API_KEY=prsa_...")
            params["api_token"] = self.token
        if query:
            params.update({k: str(v) for k, v in query.items() if v is not None})
        url = BASE + path
        if params:
            url += "?" + urllib.parse.urlencode(params)

        data = None
        headers = {"User-Agent": USER_AGENT, "Accept": "application/json"}
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                text = resp.read().decode("utf-8", "replace")
                status = resp.status
        except urllib.error.HTTPError as e:
            text = e.read().decode("utf-8", "replace")
            status = e.code
            if status == 429:
                try:
                    payload = json.loads(text or "{}")
                except json.JSONDecodeError:
                    payload = {}
                raise ApiError(payload.get("error", "flood"),
                                 int(payload.get("retry_after", 60) or 60), text[:300])
            raise ApiError("server_error", 30, f"HTTP {status}: {text[:200]}")
        except urllib.error.URLError as e:
            raise ApiError("server_error", 30, f"Reseau: {e}")

        try:
            payload = json.loads(text) if text.strip() else {}
        except json.JSONDecodeError:
            raise ApiError("server_error", 30, f"Reponse non-JSON ({status}): {text[:200]}")
        if isinstance(payload, dict) and payload.get("error"):
            raise ApiError(str(payload["error"]), int(payload.get("retry_after", 0) or 0), text[:300])
        return payload

    # ---------------------------------------------------------------- endpoints
    def health(self) -> dict:
        return self.request("GET", "/health", auth=False)

    def services(self) -> list:
        return self.request("GET", "/services").get("services", [])

    def instagram_services(self) -> list:
        return [s for s in self.services() if str(s.get("platform", "")).lower() == "instagram"]

    def add_accounts(self, usernames, platform="instagram", country=""):
        results = []
        for part in chunked(usernames, MAX_USERNAMES_PER_CALL):
            if country:
                payload_users = [{"username": u, "country": country.upper()} for u in part]
            else:
                payload_users = list(part)
            results.append(self.request("POST", "/accounts/add",
                                        body={"platform": platform, "usernames": payload_users}))
        return results

    def unlink_accounts(self, usernames, platform="instagram"):
        results = []
        for part in chunked(usernames, MAX_USERNAMES_PER_CALL):
            results.append(self.request("POST", "/accounts/unlink",
                                        body={"platform": platform, "usernames": list(part)}))
        return results

    def list_accounts(self, platform="instagram", page=1, limit=500, status=None):
        q = {"platform": platform, "page": page, "limit": min(limit, 500)}
        if status:
            q["status"] = status
        return self.request("GET", "/accounts", query=q)

    def list_all_accounts(self, platform="instagram"):
        out, page = [], 1
        while True:
            resp = self.list_accounts(platform=platform, page=page, limit=500)
            batch = resp.get("accounts", [])
            out.extend(batch)
            total = int(resp.get("total", 0) or 0)
            if not batch or (total and page * 500 >= total) or len(batch) < 500:
                break
            page += 1
        return out

    def confirm(self, usernames=None, post=False, fresh=False):
        q = {}
        if usernames:
            q["usernames"] = ",".join(usernames[:500])
        if post:
            q["post"] = "1"
        if fresh:
            q["fresh"] = "1"
        return self.request("GET", "/accounts/confirm", query=q)

    def limits(self, usernames=None, page=1):
        q = {}
        if usernames:
            q["usernames"] = ",".join(usernames[:500])
        else:
            q["page"] = page
        return self.request("GET", "/accounts/limits", query=q)

    def get_order(self, service_id, account):
        return self.request("GET", "/getOrder",
                            query={"service_id": service_id, "account_identity": account})

    def get_orders(self, service_id, count=1):
        return self.request("POST", "/getOrders",
                            body={"service_id": int(service_id),
                                  "count": max(1, min(int(count), MAX_GETORDERS_PER_CALL))})

    def check(self, order_id, account):
        return self.request("GET", "/check",
                            query={"order_id": order_id, "account_identity": account})

    def ignore(self, order_id, account):
        return self.request("GET", "/ignore",
                            query={"order_id": order_id, "account_identity": account})

    def cancel(self, order_id, account):
        return self.request("GET", "/cancel",
                            query={"order_id": order_id, "account_identity": account})

    def report(self, pairs):
        """pairs: iterable de (order_id, account). Decoupe par tranches de 500."""
        results = []
        for part in chunked(list(pairs), MAX_REPORT_PER_CALL):
            body = {"reports": [{"order_id": int(oid), "account": acc} for oid, acc in part]}
            results.append(self.request("POST", "/report", body=body))
        return results


def _print(obj):
    print(json.dumps(obj, indent=2, ensure_ascii=False))


def main(argv=None):
    p = argparse.ArgumentParser(description="Client PR.SOCIAL Worker API v1 (reference)")
    sub = p.add_subparsers(dest="cmd", required=True)

    sub.add_parser("health")
    sp = sub.add_parser("services")
    sp.add_argument("--instagram", action="store_true")

    sp = sub.add_parser("accounts-add")
    sp.add_argument("usernames", nargs="+")
    sp.add_argument("--country", default="")
    sp.add_argument("--platform", default="instagram")

    sp = sub.add_parser("accounts-list")
    sp.add_argument("--platform", default="instagram")

    sp = sub.add_parser("accounts-unlink")
    sp.add_argument("usernames", nargs="+")
    sp.add_argument("--platform", default="instagram")

    sp = sub.add_parser("limits")
    sp.add_argument("usernames", nargs="*")

    sp = sub.add_parser("confirm")
    sp.add_argument("usernames", nargs="*")
    sp.add_argument("--post", action="store_true")
    sp.add_argument("--fresh", action="store_true")

    sp = sub.add_parser("get-order")
    sp.add_argument("--service-id", type=int, required=True)
    sp.add_argument("--account", required=True)

    sp = sub.add_parser("get-orders")
    sp.add_argument("--service-id", type=int, required=True)
    sp.add_argument("--count", type=int, default=1)

    for name in ("check", "ignore", "cancel"):
        sp = sub.add_parser(name)
        sp.add_argument("--order-id", type=int, required=True)
        sp.add_argument("--account", required=True)

    sp = sub.add_parser("report")
    sp.add_argument("--order-id", type=int, required=True)
    sp.add_argument("--account", required=True)

    args = p.parse_args(argv)
    client = PrSocialClient()
    try:
        if args.cmd == "health":
            _print(client.health())
        elif args.cmd == "services":
            data = client.instagram_services() if args.instagram else client.services()
            _print(data)
        elif args.cmd == "accounts-add":
            names = [normalize_username(u) for u in args.usernames]
            valid = [n for n in names if n]
            invalid = [u for u, n in zip(args.usernames, names) if not n]
            if invalid:
                print(f"Ignores (invalides): {invalid}", file=sys.stderr)
            _print(client.add_accounts(valid, platform=args.platform, country=args.country))
        elif args.cmd == "accounts-list":
            _print(client.list_all_accounts(platform=args.platform))
        elif args.cmd == "accounts-unlink":
            names = [normalize_username(u) for u in args.usernames]
            _print(client.unlink_accounts([n for n in names if n], platform=args.platform))
        elif args.cmd == "limits":
            _print(client.limits(args.usernames or None))
        elif args.cmd == "confirm":
            _print(client.confirm(args.usernames or None, post=args.post, fresh=args.fresh))
        elif args.cmd == "get-order":
            _print(client.get_order(args.service_id, args.account))
        elif args.cmd == "get-orders":
            _print(client.get_orders(args.service_id, args.count))
        elif args.cmd == "check":
            _print(client.check(args.order_id, args.account))
        elif args.cmd == "ignore":
            _print(client.ignore(args.order_id, args.account))
        elif args.cmd == "cancel":
            _print(client.cancel(args.order_id, args.account))
        elif args.cmd == "report":
            _print(client.report([(args.order_id, args.account)]))
    except ApiError as e:
        print(str(e), file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
