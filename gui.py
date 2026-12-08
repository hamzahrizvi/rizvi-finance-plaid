"""Local Plaid sandbox GUI: real Link popup for a UK bank, then auth, identity, balances, transactions, break + fix via update mode.
    python gui.py   -> opens http://127.0.0.1:8765
Keys stay in this process (read from .env.txt); the browser and the phone app never see them.
GET /export.zip downloads every API call this server has made (web and phone), with tokens masked."""
import io
import json
import time
import uuid
import webbrowser
import zipfile
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import requests

HERE = Path(__file__).parent
env = dict(l.split("=", 1) for l in (HERE / ".env.txt").read_text().splitlines() if "=" in l)
env = {k.strip(): v.strip().strip('"') for k, v in env.items()}
BASE = f"https://{env.get('PLAID_ENV', 'sandbox')}.plaid.com"
AUTH = {"client_id": env["PLAID_CLIENT_ID"], "secret": env["PLAID_SECRET"]}
ANDROID_PACKAGE = "com.rizvifinance.connect"   # the phone app: must match its applicationId and be registered in the Plaid dashboard
# Linked banks (Items), access_tokens live here only (ponytail: one user, in memory; fine for a local demo).
ITEMS = {}          # item_id -> {"access_token", "institution"}
state = {}          # "current": the most recently linked item, the default when a call names none
LOG = []    # every call made through this server, already masked (ponytail: grows until restart, fine for a demo session)


def plaid(path, **body):
    t0 = time.perf_counter()
    r = requests.post(BASE + path, json={**AUTH, **body}, timeout=30)
    return {"call": f"POST {path}", "sent": body, "status": r.status_code, "response": r.json(),
            "ms": round((time.perf_counter() - t0) * 1000)}


def link_token(data):
    body = dict(client_name="Rizvi Finance", user={"client_user_id": "demo-user"},
                country_codes=["GB"], language="en")
    if data.get("android"):                  # native app: after the bank, Plaid sends the user back to this package
        body["android_package_name"] = ANDROID_PACKAGE
    if data.get("item_id") in ITEMS:         # update mode: repair that bank's login
        body["access_token"] = ITEMS[data["item_id"]]["access_token"]
    else:                                    # otherwise link another bank alongside the ones already linked
        body["products"] = ["auth", "identity", "transactions"]
    return plaid("/link/token/create", **body)


def exchange(data):
    out = plaid("/item/public_token/exchange", public_token=data["public_token"])
    if out["status"] == 200:
        item_id = out["response"]["item_id"]
        ITEMS[item_id] = {"access_token": out["response"]["access_token"], "institution": data.get("institution") or {}}
        state["current"] = item_id
    out["response"] = {k: ("<kept on server>" if k == "access_token" else v) for k, v in out["response"].items()}
    return out


def token(data):
    """access_token of the bank the call names, or of the most recently linked one."""
    return ITEMS[data.get("item_id") or state["current"]]["access_token"]


def transactions(data):
    """One page of /transactions/sync for one bank. The client keeps each bank's cursor and asks again while has_more is true."""
    body = {"access_token": token(data)}
    if data.get("cursor"):
        body["cursor"] = data["cursor"]
    for _ in range(6):                       # first pull is prepared in the background: retry only that empty case
        out = plaid("/transactions/sync", **body)
        r = out["response"]
        if out["status"] != 200 or "cursor" in body or r.get("added") or r.get("has_more"):
            break
        time.sleep(3)
    return out


def status(_):
    """Every linked bank, plus the latest one on its own so the desktop page can pick it up."""
    cur = state.get("current")
    return {"call": "status", "sent": {}, "status": 200, "response": {
        "connected": bool(cur), "item_id": cur, "institution": ITEMS[cur]["institution"] if cur else None,
        "items": [{"item_id": k, "institution": v["institution"]} for k, v in ITEMS.items()]}}


def remove(data):
    """Unlink a bank: /item/remove invalidates its access_token at Plaid, then forget it here."""
    item_id = data.get("item_id") or state["current"]
    out = plaid("/item/remove", access_token=ITEMS[item_id]["access_token"])
    if out["status"] == 200:
        ITEMS.pop(item_id)
        state["current"] = next(reversed(ITEMS), None)
    return out


# --- Repay by bank (VRP): a separate Link flow, payment_initiation can't share a session with auth/identity/transactions.
VRP = {}            # "recipient_id", "user_id", "client_user_id", "consent_id", "loan", "payments" (ponytail: one borrower, in memory)


def vrp_start(data):
    """Recipient once, Plaid user once, then a COMMERCIAL consent with the limits the page sends, then a link token for it."""
    if "recipient_id" not in VRP:            # our collections account; idempotent at Plaid, so a restart is harmless
        r = plaid("/payment_initiation/recipient/create", name="Rizvi Finance Collections",
                  bacs={"account": "26207729", "sort_code": "560029"},
                  address={"street": ["1 High Street"], "city": "London", "postal_code": "EC1A 1BB", "country": "GB"})
        if r["status"] >= 300:
            return r
        VRP["recipient_id"] = r["response"]["recipient_id"]
    if "user_id" not in VRP:                 # VRP needs a Plaid user; the link token's client_user_id must match it
        VRP["client_user_id"] = "rizvi-borrower-1"
        r = plaid("/user/create", client_user_id=VRP["client_user_id"],
                  identity={"name": {"given_name": "Abbey", "family_name": "Caddington"},
                            "emails": [{"data": "abbey@example.com", "primary": True}]})
        if r["status"] >= 300:
            return r
        VRP["user_id"] = r["response"]["user_id"]
    per_payment, per_month = float(data.get("max_payment", 200)), float(data.get("per_month", 200))
    c = plaid("/payment_initiation/consent/create", recipient_id=VRP["recipient_id"], user_id=VRP["user_id"],
              reference="RIZVILOAN1",        # alphanumeric only: Plaid rejects hyphens here
              type="COMMERCIAL",
              constraints={"valid_date_time": {"to": data.get("until", "2027-12-31") + "T00:00:00Z"},
                           "max_payment_amount": {"currency": "GBP", "value": per_payment},
                           "periodic_amounts": [{"amount": {"currency": "GBP", "value": per_month},
                                                 "interval": "MONTH", "alignment": "CONSENT"}]})
    if c["status"] >= 300:
        return c
    VRP["consent_id"] = c["response"]["consent_id"]
    VRP["loan"] = data.get("loan") and {**data["loan"], "start": datetime.now().date().isoformat()}   # amount, months, per
    VRP["payments"] = []
    body = dict(client_name="Rizvi Finance", user={"client_user_id": VRP["client_user_id"]}, user_id=VRP["user_id"],
                country_codes=["GB"], language="en", products=["payment_initiation"],
                payment_initiation={"consent_id": VRP["consent_id"]})
    if data.get("android"):
        body["android_package_name"] = ANDROID_PACKAGE
    lt = plaid("/link/token/create", **body)
    lt["sent"] = {"consent": c["sent"], "link_token": body}      # show both calls on the page
    lt["response"] = {**lt["response"], "consent_id": VRP["consent_id"], "consent_status": c["response"]["status"],
                      "consent_request_id": c["response"]["request_id"]}
    return lt


def vrp_pay(data):
    """Collect one repayment under the consent. A fresh idempotency_key per attempt; Plaid de-duplicates a repeat for 48h."""
    r = plaid("/payment_initiation/consent/payment/execute", consent_id=VRP["consent_id"],
              amount={"currency": "GBP", "value": float(data["amount"])},
              idempotency_key=data.get("idempotency_key") or uuid.uuid4().hex, reference="RIZVILOAN1")
    if r["status"] < 300:                    # kept so the borrower's Loans page can show their payment history
        VRP["payments"].append({"payment_id": r["response"]["payment_id"], "amount": float(data["amount"]),
                                "time": datetime.now().isoformat(timespec="seconds"), "status": r["response"]["status"]})
    return r


def vrp_payment(data):
    """Latest status from Plaid (stands in for the PAYMENT_STATUS_UPDATE webhook), saved on the stored payment."""
    r = plaid("/payment_initiation/payment/get", payment_id=data["payment_id"])
    for p in VRP.get("payments", []):
        if p["payment_id"] == data["payment_id"] and r["status"] < 300:
            p["status"] = r["response"]["status"]
    return r


def sandbox_borrower(data):
    """Sandbox only: link a made-up borrower on Barclays UK (user_custom), so affordability has realistic data.
    Per month: salary 2,000, outgoings 1,816, so 184 spare. The check approves an instalment up to half of that (92),
    which makes 1,000 over 12 months (91.59 a month) the largest loan it approves."""
    import datetime as dt
    day = lambda n: (dt.date.today() - dt.timedelta(days=n)).isoformat()
    month = [(0, -2000, "ACME LTD SALARY"), (1, 950, "RENT HOMES LTD"), (2, 150, "CAMDEN COUNCIL TAX"),
             (4, 110, "OCTOPUS ENERGY"), (6, 35, "VODAFONE UK"), (5, 120, "TESCO STORES"), (12, 120, "TESCO STORES"),
             (19, 120, "TESCO STORES"), (8, 120, "TFL TRAVEL CHARGE"), (14, 11, "NETFLIX.COM"), (20, 80, "KLARNA REPAYMENT")]
    tx = [{"date_transacted": day(start - off), "date_posted": day(start - off), "amount": amt, "description": name, "currency": "GBP"}
          for start in (85, 55, 25) for off, amt, name in month]   # Plaid Sandbox only keeps about the last 90 days
    cfg = {"override_accounts": [{"type": "depository", "subtype": "checking", "starting_balance": 1450, "currency": "GBP",
                                  "meta": {"name": "Current account"}, "transactions": tx}]}
    r = plaid("/sandbox/public_token/create", institution_id="ins_59", initial_products=["transactions"],
              options={"override_username": "user_custom", "override_password": json.dumps(cfg)})
    if r["status"] != 200:
        return r
    out = exchange({"public_token": r["response"]["public_token"], "institution": {"name": "Test borrower (Barclays)", "institution_id": "ins_59"}})
    if out["status"] == 200:
        at = ITEMS[out["response"]["item_id"]]["access_token"]
        for _ in range(12):   # wait for Plaid to finish loading the history, so the first sync isn't empty
            st = plaid("/transactions/sync", access_token=at, count=1)["response"].get("transactions_update_status")
            if st == "HISTORICAL_UPDATE_COMPLETE":
                break
            time.sleep(2.5)
    return out


ROUTES = {
    "sandbox_borrower": sandbox_borrower,
    "vrp_start": vrp_start,
    "vrp_consent": lambda d: plaid("/payment_initiation/consent/get", consent_id=VRP["consent_id"]),
    "vrp_pay": vrp_pay,
    "vrp_payment": vrp_payment,
    "vrp_loan": lambda d: {"call": "loan", "sent": {}, "status": 200,
                           "response": {"loan": VRP.get("loan"), "payments": VRP.get("payments", [])}},
    "vrp_simulate": lambda d: plaid("/sandbox/payment/simulate", payment_id=d["payment_id"], status=d["status"],
                                    webhook="https://127.0.0.1:8765/no-webhook-in-local-demo"),
    "vrp_revoke": lambda d: plaid("/payment_initiation/consent/revoke", consent_id=VRP["consent_id"]),
    "status": status,
    "link_token": link_token,
    "exchange": exchange,
    "auth": lambda d: plaid("/auth/get", access_token=token(d)),
    "identity": lambda d: plaid("/identity/get", access_token=token(d)),
    "balance": lambda d: plaid("/accounts/balance/get", access_token=token(d)),
    "transactions": transactions,
    "break": lambda d: plaid("/sandbox/item/reset_login", access_token=token(d)),
    "remove": remove,
}


def mask(sent):
    """Never let a token leave the server: access_token always, public_token cut to its prefix."""
    return {k: "<access_token>" if k == "access_token" else (v[:15] + "...") if k == "public_token" else v
            for k, v in sent.items()}


def export_zip():
    lines = [f"{e['time']}  {e['client']:<7} {e['call']:<34} {e['status']}  {e['ms']:>5} ms  "
             f"request_id {e['response'].get('request_id', '-')}  {e['response'].get('error_code') or ''}" for e in LOG]
    banks = ", ".join(f"{v['institution'].get('name', '-')} ({k})" for k, v in ITEMS.items()) or "-"
    readme = "\n".join([
        "Rizvi Finance - Plaid API log",
        f"Exported: {datetime.now():%Y-%m-%d %H:%M:%S}",
        f"Environment: {BASE}",
        f"Linked banks: {banks}",
        f"Calls: {len(LOG)}",
        "",
        "api_calls.txt   one line per call: time, client (web/android), endpoint, HTTP status, duration, request_id, error",
        "api_calls.json  the same calls with the request body and full response",
        "The client secret and access_token are never written here; public tokens are cut short.",
    ])
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("README.txt", readme + "\n")
        z.writestr("api_calls.txt", "\n".join(lines) + "\n")
        z.writestr("api_calls.json", json.dumps(LOG, indent=1))
    return buf.getvalue()


class H(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.startswith("/export.zip"):
            name = f"plaid-api-log-{datetime.now():%Y%m%d-%H%M%S}.zip"
            return self._send(200, export_zip(), "application/zip", {"Content-Disposition": f'attachment; filename="{name}"'})
        pages = {"/loans": "loans.html", "/collections": "collections.html", "/repay": "collections.html"}
        page = (HERE / next((f for path, f in pages.items() if self.path.startswith(path)), "gui.html")).read_text(encoding="utf-8")
        page = page.replace("{{LOGO}}", (HERE / "plaid-logo.svg").read_text(encoding="utf-8"))
        self._send(200, page.encode("utf-8"), "text/html; charset=utf-8")

    def do_POST(self):
        name = self.path.strip("/").removeprefix("api/")
        data = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)) or b"{}")
        if name not in ROUTES:
            return self._send(404, json.dumps({"error": f"Unknown call {name}"}).encode(), "application/json")
        if name.startswith("vrp_") and name != "vrp_start" and "consent_id" not in VRP:
            return self._send(400, json.dumps({"error": "Set up repayments first"}).encode(), "application/json")
        if name not in ("link_token", "exchange", "status", "sandbox_borrower") and not name.startswith("vrp_") and not ITEMS:
            return self._send(400, json.dumps({"error": "Connect a bank first"}).encode(), "application/json")
        if data.get("item_id") and data["item_id"] not in ITEMS:
            return self._send(400, json.dumps({"error": "That bank is no longer linked"}).encode(), "application/json")
        out = ROUTES[name](data)
        out["sent"] = mask(out["sent"])
        if name not in ("status", "vrp_loan"):
            LOG.append({"time": datetime.now().isoformat(timespec="seconds"),
                        "client": self.headers.get("X-Client", "web"), **out})
        self._send(200, json.dumps(out).encode(), "application/json")

    def _send(self, code, body, ctype, headers=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *a):
        pass


if __name__ == "__main__":
    url = "http://127.0.0.1:8765"
    # Windows lets a second server share the port and old copies keep answering, so refuse to start instead
    ThreadingHTTPServer.allow_reuse_address = False
    try:
        server = ThreadingHTTPServer(("127.0.0.1", 8765), H)
    except OSError:
        raise SystemExit("Port 8765 is already in use: another gui.py is still running. Stop it first.")
    print("Plaid demo running at", url, "(Ctrl+C to stop)")
    webbrowser.open(url)
    server.serve_forever()
