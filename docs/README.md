# Rizvi Finance: a Plaid UK sandbox demo

A small banking app built on Plaid's UK Sandbox, made for the Plaid Client Engineering (Europe) interview. It shows a full Plaid integration end to end: linking banks with Plaid Link, exchanging tokens, reading account details, ownership, live balances and transactions, handling a broken bank login with update mode, and exporting logs with every `request_id`.

There are two front ends over one small server:

- **Android app** (`android/`): the main demo, on a phone.
- **Web app** (`gui.html`): the same integration in the browser.

Everything is sandbox data. No real bank, no real money.

## How it fits together

```
 Android app ──(adb reverse, phone's 127.0.0.1:8765)──┐
                                                      ├──>  gui.py on the PC  ──>  Plaid Sandbox API
 Web app (browser, 127.0.0.1:8765) ───────────────────┘     keys + access_tokens      (sandbox.plaid.com)
                                                             never leave here
```

- `gui.py` is a stdlib Python server. It holds the Plaid `client_id` and secret (read from `.env.txt`) and every bank's `access_token`, in memory.
- The phone and the browser only ever see `item_id`s, `link_token`s and short-lived `public_token`s, which is the split Plaid recommends: tokens that grant data access stay on the backend.
- Any number of banks can be linked. Each is a Plaid **Item** with its own `access_token`, transaction cursor and login state.

| What the user does | What happens at Plaid |
|---|---|
| Connect a bank / Add bank | `/link/token/create` (GB, auth + identity + transactions, `android_package_name` for the app), Link opens, then `/item/public_token/exchange` |
| See accounts, sort code, IBAN | `/auth/get` (BACS and international numbers) |
| See the account holder and Personal info | `/identity/get` |
| See balances | `/accounts/balance/get` (fetched live, not the cached balance in `/auth/get`) |
| See transactions | `/transactions/sync` with a cursor per bank, looping while `has_more` |
| Expire login (sandbox tool) | `/sandbox/item/reset_login`, so the next call returns `ITEM_LOGIN_REQUIRED` |
| Reconnect | `/link/token/create` with that Item's `access_token` (update mode). Same Item, nothing to exchange |
| Remove bank | `/item/remove` |
| Export logs | zip of every call with `request_id`, status, timing and masked request/response |

## Running it

```
python gui.py                      # starts http://127.0.0.1:8765 and opens the web app
adb reverse tcp:8765 tcp:8765      # lets the phone reach it
cd android && .\gradlew.bat installDebug
```

One-time: the app's package name `com.rizvifinance.connect` must be added under "Allowed Android package names" on the Plaid dashboard's API page, otherwise `/link/token/create` returns `INVALID_FIELD`.

## The Android app

### Sign in

The app opens on a sign-in screen. It's a demo lock, not real authentication: fingerprint (or face) is offered straight away, PIN `1234` unlocks as soon as the fourth digit is typed, and the sandbox login `user_good` / `pass_good` also works. Nothing is stored. It asks again if the app has been in the background for over a minute (Plaid Link, the bank and the share sheet don't count).

<img src="screenshots/app-01-sign-in-pin.png" width="230"> <img src="screenshots/app-01b-sign-in-password.png" width="230">

### Home

Total cash across every linked bank, the default account's sort code and account number (tap for full details), and four actions. A card underneath says which banks are linked, or turns red when one needs its login repaired. The latest transactions sit below that.

The background is a dot field on a slowly rolling surface. It moves under your finger and turns pink when a bank login has expired.

<img src="screenshots/app-02-home.png" width="230"> <img src="screenshots/app-18-home-login-required.png" width="230">

### Navigation

A floating bar at the bottom: Home, Accounts, Activity, Insights, Advanced. Four tabs fit at a time; drag it sideways for the rest. The top bar has the profile avatar, a search box that filters transactions, refresh, and + to link another bank.

<img src="screenshots/app-08a-nav-scrolled.png" width="230">

### Accounts

Accounts grouped by bank, current and savings under "Funding methods", cards, loans and investments in their own card. Each bank has a ⋯ menu: Refresh, Reconnect, Expire login (sandbox) and Remove. Tapping an account opens its details.

<img src="screenshots/app-03-accounts.png" width="230"> <img src="screenshots/app-16-bank-menu.png" width="230"> <img src="screenshots/app-17-accounts-login-required.png" width="230">

### Account details and Deposit

Everything from `/auth/get` for that account, each value copyable: sort code, account number, IBAN, BIC, plus the holder's name from `/identity/get`. "Share account details" sends them as a message. The Deposit button opens the same sheet for the default account, titled "Deposit funds".

<img src="screenshots/app-04-account-details.png" width="230">

### Withdraw and Transfer

Enter an amount, pick From and To (Transfer works across banks), then Review. The review says plainly that this is the sandbox and no money moves, and that in production it would be a UK payment through Plaid Payment Initiation, approved in the user's bank app.

<img src="screenshots/app-13-transfer.png" width="230"> <img src="screenshots/app-14-transfer-review.png" width="230">

### Activity and search

Every transaction from every bank, newest first, tagged with its bank, date and category. Money in is green. Search matches merchant, category or bank name.

<img src="screenshots/app-05-activity.png" width="230"> <img src="screenshots/app-06-search.png" width="230">

### Insights

Built from the synced transactions: money in and money out for the period, spending by category, and top merchants with how many payments each.

<img src="screenshots/app-07-insights.png" width="230">

### Profile and Personal info

Tap the avatar. The name comes from `/identity/get`, with chips for the linked banks and their status. Personal info shows the names, emails, phone numbers and addresses the bank returned, all copyable. Lock app goes back to the sign-in screen.

<img src="screenshots/app-10-profile.png" width="230"> <img src="screenshots/app-10b-profile-menu.png" width="230"> <img src="screenshots/app-11-personal-info.png" width="230">

### More

Account details, Refresh all banks, Link another bank, Insights and Advanced.

<img src="screenshots/app-15-more.png" width="230">

### Broken login and update mode

"Expire login (sandbox)" calls `/sandbox/item/reset_login` on one bank, then reads its balance so the real `ITEM_LOGIN_REQUIRED` comes back from Plaid. Only that bank turns red; the others keep working. Reconnect opens Plaid Link in update mode for that Item. Once the user signs in again, the same Item works again and nothing needs exchanging.

<img src="screenshots/app-17-accounts-login-required.png" width="230"> <img src="screenshots/app-19-link-update-mode.png" width="230">

### Advanced: the technical side

Connection details (status, banks, every `item_id`, account count, last sync, environment, Link SDK version, API call count), the sandbox tools, and a timeline of every Link event and API call with its `request_id`. A failing step shows in red, so a bank redirect that never comes back shows as `OPEN_OAUTH` with nothing after it.

**Export logs (.zip)** puts the Link events and every API call (request body, full response, status, timing, `request_id`) into a zip with a README, then opens the share sheet to save or send it. The secret and `access_token`s never reach the phone, so they can't be in it.

<img src="screenshots/app-08-advanced.png" width="230"> <img src="screenshots/app-09-advanced-logs.png" width="230">

## The web app

The web app (`gui.html`, served by `gui.py` at http://127.0.0.1:8765) is the same product as the phone app. At desktop width it has a sidebar and wide tables; under 900px it switches to the phone layout with the floating bottom bar. Sign in with PIN `1234` or `user_good` / `pass_good`. Banks linked from the phone show up on the page within a few seconds. `?shot=<pane>[&sheet=…][&profile=1]` skips the PIN and opens a view, which is how these screenshots were taken.

<img src="screenshots/web-01-sign-in.png" width="460"> <img src="screenshots/web-02-home.png" width="460">
<img src="screenshots/web-03-accounts.png" width="460"> <img src="screenshots/web-16-bank-menu.png" width="460">
<img src="screenshots/web-04-account-details.png" width="460"> <img src="screenshots/web-05-activity.png" width="460">
<img src="screenshots/web-06-search.png" width="460"> <img src="screenshots/web-07-insights.png" width="460">
<img src="screenshots/web-10-profile.png" width="460"> <img src="screenshots/web-11-personal-info.png" width="460">
<img src="screenshots/web-13-transfer.png" width="460"> <img src="screenshots/web-14-transfer-review.png" width="460">
<img src="screenshots/web-08-advanced.png" width="460">

Phone width:

<img src="screenshots/web-20-mobile-home.png" width="230"> <img src="screenshots/web-21-mobile-accounts.png" width="230">

The server also has its own export: http://127.0.0.1:8765/export.zip holds every call it made, from both the web and the phone, each tagged with which client made it.

## Limits

- Sandbox only. Every sandbox bank returns the same test accounts, which is why Monzo and Lloyds show identical balances.
- Linked banks live in the server's memory, so restarting `gui.py` starts with none.
- The sign-in is a demo lock with fixed test credentials, not real authentication.
- Withdraw and Transfer are drafts; nothing is sent.
- The app uses Plaid Link Android SDK 5.5.6, as SDK 6.x needs a newer Android build toolchain than this machine had.
