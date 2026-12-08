# Plaid sandbox practice

Keys live in `.env.txt` (git-ignored): copy `.env.example` to `.env.txt` and fill in your Sandbox `PLAID_CLIENT_ID` and `PLAID_SECRET`. Needs Python 3 with `requests`; `run_postman.py` also needs Node.js (it runs Newman through npx). The Android APK (`Rizvi-Finance-debug.apk` in the zip) talks to `gui.py` on the PC over `adb reverse tcp:8765 tcp:8765`, and its package name must be allowed on the Plaid dashboard.

**GUI:** `python gui.py` opens http://127.0.0.1:8765, the web version of the phone app. Sign in with PIN `1234` or `user_good` / `pass_good` (fingerprint is phone-only; nothing is stored). Desktop width gives a sidebar, a dashboard (total cash across banks, linked banks, recent activity, spending) and tables; under 900px it switches to the phone layout with the floating bottom bar. Link several banks with Plaid Link (web), then Accounts (per-bank refresh / reconnect via update mode / expire login / remove), Activity with search, Insights, a Profile drawer with Personal info from `/identity/get`, Deposit / Withdraw / Transfer sheets (sandbox drafts only, no money moves), and Advanced (every item_id, Link events, API requests with request_ids, Export logs). Banks linked from the phone show up on the page within a few seconds. `?shot=<home|accounts|activity|insights|advanced|lock>[&sheet=details|deposit|transfer|review|withdraw|more|personal|bank|remove|pick][&profile=1]` skips the PIN and opens that view, for doc screenshots (`docs/screenshots/web-*.png`).

**Take-home Part A (UK):** `python part_a.py` opens hosted Link, then runs auth, identity, balance and transactions and saves the answers with request_ids to `part_a_results.txt`. `--new` links a fresh Item.

**Python:** `python plaid_flow.py` (add `--break` to force `ITEM_LOGIN_REQUIRED`).

**Postman, automated Part A:** `python run_postman.py` runs `plaid_part_a.postman_collection.json` with Newman on Monzo (create Link token, get it, sandbox public_token if no browser session, exchange, auth, identity, balance, transactions sync with paging, remove) and prints each result with its request_id. In the Postman app, import the same collection and use the Runner; results show as test lines.

**Postman:** import `plaid_sandbox.postman_collection.json`, make an environment with `client_id`, `secret`, `env_url` = `https://sandbox.plaid.com` and `webhook_url` (from webhook.site), run requests 1 to 6 in order.

Flow: public_token (short-lived, safe in the app) -> exchange -> access_token (server only) -> product calls. Webhooks say when async data is ready. Broken consent = `ITEM_LOGIN_REQUIRED`, fixed by sending the user through Link update mode.

## Android app (`android/`)

A banking app on top of Plaid Link. Sign-in screen (PIN `1234`, fingerprint, or the sandbox login `user_good` / `pass_good`; a demo lock, nothing stored). Full-screen dot field, floating bottom bar you can drag sideways (Home, Accounts, Activity, Insights, Advanced), search in the top bar, profile page from the avatar with Personal info from `/identity/get`. Deposit shows copyable sort code, account number and IBAN; Withdraw and Transfer draft a payment and explain Payment Initiation, no money moves. Advanced holds the connection details, Expire login / Reconnect (update mode), the Link event timeline and Export logs (.zip).

One-time setup:

1. In the Plaid dashboard, open the API page, find "Allowed Android package names", choose Configure and add `com.rizvifinance.connect` (steps: https://plaid.com/docs/link/android/#register-your-app-id). Until this is done `/link/token/create` answers `INVALID_FIELD`.
2. On the phone, turn on Developer options > USB debugging (or Wireless debugging) and accept the prompt.

Each time:

    python gui.py
    adb reverse tcp:8765 tcp:8765
    cd android
    .\gradlew.bat installDebug

`adb reverse` makes the phone's own `127.0.0.1:8765` reach the PC. Building needs Java 17: set `JAVA_HOME` to Android Studio's `jbr` folder if the build complains.

**Log export:** the web page's Export .zip (or http://127.0.0.1:8765/export.zip) gives every call the server made, from web and phone, with request_ids. The phone's own export adds the Link SDK events. Neither contains the secret or an access_token.
