"""Take-home Part A against the UK sandbox: hosted Link, then the calls in order.
    python part_a.py         # link a bank (opens the browser), then run every call
    python part_a.py         # run again: reuses the saved Item and repeats calls 3 to 6
    python part_a.py --new   # forget the saved Item and link again
Prints each answer with its request_id and appends the same text to part_a_results.txt.
Never prints the secret or the access_token."""
import json
import sys
import time
import webbrowser
from datetime import datetime
from pathlib import Path

import requests

HERE = Path(__file__).parent
env = dict(l.split("=", 1) for l in (HERE / ".env.txt").read_text().splitlines() if "=" in l)
env = {k.strip(): v.strip().strip('"') for k, v in env.items()}
BASE = "https://sandbox.plaid.com"
AUTH = {"client_id": env["PLAID_CLIENT_ID"], "secret": env["PLAID_SECRET"]}
STATE = HERE / ".part_a.json"          # holds the access_token, git-ignored
ACCOUNT = "Plaid Current Account"
lines, raw = [], {}


def say(text=""):
    print(text)
    lines.append(text)


def save():
    with open(HERE / "part_a_results.txt", "a", encoding="utf-8") as f:
        f.write(f"\n===== run {datetime.now():%Y-%m-%d %H:%M:%S} =====\n" + "\n".join(lines) + "\n")
    if raw:
        (HERE / "part_a_raw.json").write_text(json.dumps(raw, indent=1), encoding="utf-8")


def call(path, show=True, **body):
    r = requests.post(BASE + path, json={**AUTH, **body}, timeout=60)
    data = r.json()
    if show or r.status_code != 200:
        say(f"\n{path}  ->  {r.status_code}   request_id: {data.get('request_id')}")
    if r.status_code != 200:
        say(f"  {data.get('error_code')}: {data.get('error_message')}")
        save()
        sys.exit(1)
    return data


def link():
    # A1: hosted Link for a UK user
    t = call("/link/token/create", client_name="Rizvi Finance", language="en", country_codes=["GB"],
             user={"client_user_id": "takehome-user-1"}, products=["auth", "identity", "transactions"],
             hosted_link={})
    say(f"  hosted_link_url: {t['hosted_link_url']}")
    webbrowser.open(t["hosted_link_url"])
    print("\nFinish the bank flow in the browser (user_good / pass_good). Waiting, Ctrl+C to give up...")

    # A2: poll /link/token/get until the finished session shows a public_token, then exchange it
    for _ in range(300):               # 15 minutes
        got = call("/link/token/get", show=False, link_token=t["link_token"])
        adds = [a for s in got.get("link_sessions") or []
                for a in (s.get("results") or {}).get("item_add_results") or []]
        if adds:
            break
        time.sleep(3)
    else:
        say("  no finished Link session after 15 minutes")
        save()
        sys.exit(1)
    inst = adds[0].get("institution") or {}
    say(f"\n/link/token/get  ->  200   request_id: {got.get('request_id')}")
    say(f"  bank chosen: {inst.get('name')} ({inst.get('institution_id')})")
    say(f"  accounts shared: {[a.get('name') for a in adds[0].get('accounts') or []]}")
    ex = call("/item/public_token/exchange", public_token=adds[0]["public_token"])
    say(f"  item_id: {ex['item_id']}")
    STATE.write_text(json.dumps({"access_token": ex["access_token"], "item_id": ex["item_id"]}))
    return ex["access_token"]


def calls(token):
    # A3: account details
    auth = raw["auth"] = call("/auth/get", access_token=token)
    acc = next((a for a in auth["accounts"] if a["name"] == ACCOUNT), None)
    if not acc:
        say(f"  no account called {ACCOUNT!r}. Accounts on this Item: {[a['name'] for a in auth['accounts']]}")
        save()
        sys.exit(1)
    aid = acc["account_id"]
    say(f"  {ACCOUNT}: subtype = {acc['subtype']}")
    for fmt, rows in auth["numbers"].items():
        for n in rows:
            if n["account_id"] == aid:
                say(f"  number format '{fmt}': " + ", ".join(f"{k} = {v}" for k, v in n.items() if k != "account_id"))
    say(f"  formats returned empty: {[f for f, rows in auth['numbers'].items() if not rows]}")

    # A4: ownership
    ident = raw["identity"] = call("/identity/get", access_token=token)
    owners = next(a for a in ident["accounts"] if a["account_id"] == aid)["owners"]
    say(f"  {ACCOUNT} holder name(s): {[n for o in owners for n in o['names']]}")

    # A5: balances
    bal = raw["balance"] = call("/accounts/balance/get", access_token=token)
    b = next(a for a in bal["accounts"] if a["account_id"] == aid)["balances"]
    say(f"  {ACCOUNT}: current = {b['current']}, available = {b['available']} ({b.get('iso_currency_code')})")

    # A6: transactions, no cursor. The first pull is prepared in the background, so an empty first answer is retried.
    for attempt in range(1, 9):
        tx = raw["transactions"] = call("/transactions/sync", access_token=token)
        say(f"  attempt {attempt}: added = {len(tx['added'])}, has_more = {tx['has_more']}, "
            f"next_cursor returned = {bool(tx['next_cursor'])}")
        if tx["added"]:
            break
        time.sleep(4)


if __name__ == "__main__":
    if "--new" in sys.argv:
        STATE.unlink(missing_ok=True)
    if STATE.exists():
        s = json.loads(STATE.read_text())
        say(f"Reusing saved Item {s['item_id']} (run with --new to link again)")
        token = s["access_token"]
    else:
        token = link()
    calls(token)
    save()
