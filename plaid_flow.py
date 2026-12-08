"""Plaid sandbox flow in plain Python, same steps as the Postman collection.
Reads PLAID_CLIENT_ID, PLAID_SECRET, PLAID_ENV from .env.txt. Never prints the keys.
    python plaid_flow.py          # link a test bank, show accounts and transactions
    python plaid_flow.py --break  # also force ITEM_LOGIN_REQUIRED
"""
import sys
import time
from pathlib import Path

import requests

env = dict(
    line.split("=", 1) for line in (Path(__file__).parent / ".env.txt").read_text().splitlines() if "=" in line
)
env = {k.strip(): v.strip().strip('"') for k, v in env.items()}
BASE = f"https://{env.get('PLAID_ENV', 'sandbox')}.plaid.com"
AUTH = {"client_id": env["PLAID_CLIENT_ID"], "secret": env["PLAID_SECRET"]}


def call(path, **body):
    r = requests.post(BASE + path, json={**AUTH, **body}, timeout=30)
    data = r.json()
    if r.status_code != 200:
        print(f"  {path} -> {r.status_code} {data.get('error_code')}: {data.get('error_message')}")
    return data


print("1. create sandbox public_token")
public_token = call("/sandbox/public_token/create", institution_id="ins_109508",
                    initial_products=["transactions"])["public_token"]

print("2. exchange for access_token")
access_token = call("/item/public_token/exchange", public_token=public_token)["access_token"]

print("3. accounts")
for a in call("/accounts/get", access_token=access_token)["accounts"]:
    print(f"   {a['name']:<28} {a['subtype']:<12} balance {a['balances']['current']}")

print("4. transactions (data is async, so retry until ready)")
for attempt in range(6):
    added = call("/transactions/sync", access_token=access_token).get("added", [])
    if added:
        break
    time.sleep(3)
print(f"   {len(added)} transactions, first 5:")
for t in added[:5]:
    print(f"   {t['date']}  {t['name'][:30]:<30} {t['amount']}")

if "--break" in sys.argv:
    print("5. reset login, then call accounts again")
    call("/sandbox/item/reset_login", access_token=access_token)
    call("/accounts/get", access_token=access_token)  # expect ITEM_LOGIN_REQUIRED
