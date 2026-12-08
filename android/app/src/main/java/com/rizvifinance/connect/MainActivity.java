package com.rizvifinance.connect;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.CycleInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.appcompat.app.AppCompatActivity;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.plaid.link.OpenPlaidLink;
import com.plaid.link.Plaid;
import com.plaid.link.configuration.LinkTokenConfiguration;
import com.plaid.link.event.LinkEventMetadata;
import com.plaid.link.result.LinkError;
import com.plaid.link.result.LinkExit;
import com.plaid.link.result.LinkInstitution;
import com.plaid.link.result.LinkResult;
import com.plaid.link.result.LinkSuccess;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Currency;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import kotlin.Unit;

/**
 * Banking app on top of Plaid Link. Full-screen dot field, a fixed top bar, five panes switched
 * from a floating bottom bar, a profile page off the avatar, and a sign-in screen (PIN, fingerprint or password).
 * Any number of banks can be linked; each one is a Plaid Item with its own accounts, sync cursor and login state.
 * The Plaid keys and access_tokens never reach the phone: every API call goes to gui.py on the PC, which
 * "adb reverse tcp:8765 tcp:8765" makes reachable as the phone's own 127.0.0.1:8765.
 * Network work runs on one background thread; the UI only reads the thread-safe fields and the txView copy.
 */
public class MainActivity extends AppCompatActivity {
    private static final String TAG = "RizviFinance";
    private static final String BASE = "http://127.0.0.1:8765/api/";
    private static final Locale UK = Locale.UK;
    private static final int HOME = 0, ACCOUNTS = 1, ACTIVITY = 2, INSIGHTS = 3, ADVANCED = 4;
    private static final int RECENT = 4, TX_MAX = 80, EVENTS_SHOWN = 40;
    private static final long RELOCK_AFTER_MS = 60_000;

    /** One linked bank (a Plaid Item). The access_token stays on the server; the app only knows the item_id. */
    private static final class Bank {
        final String itemId, name, institutionId;
        volatile JSONArray accounts = new JSONArray();
        String cursor = "";                       // how far /transactions/sync has got for this bank
        volatile boolean broken;                  // ITEM_LOGIN_REQUIRED until repaired in update mode

        Bank(String itemId, String name, String institutionId) {
            this.itemId = itemId;
            this.name = name;
            this.institutionId = institutionId;
        }
    }

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", UK);
    private final List<String[]> eventLog = new ArrayList<>();      // time, name, detail
    private final JSONArray apiLog = new JSONArray();                // every call, for the export

    private final List<Bank> banks = new CopyOnWriteArrayList<>();
    private final Map<String, Bank> bankOf = new ConcurrentHashMap<>();            // account_id -> its bank
    private final Map<String, JSONObject> bacs = new ConcurrentHashMap<>(), intl = new ConcurrentHashMap<>();
    private final Map<String, String> owners = new ConcurrentHashMap<>();
    private volatile JSONObject ownerInfo;                           // names, emails, phones, addresses from /identity/get
    private final List<JSONObject> txs = new ArrayList<>();          // background thread only
    private volatile List<JSONObject> txView = new ArrayList<>();    // the copy the UI reads
    private volatile Bank repairing;                                 // bank going through Link update mode
    private volatile String holder = "", lastSync = "";
    private String query = "";
    private boolean noticeDismissed, locked = true, awayOnPurpose;
    private long backgroundedAt;
    private double shownTotal;
    private int busy;

    private NetView net;
    private TextView status, homeLabel, balance, accountLine, connect, accountsBtn, accSub, txCount, filterNote, eventCount;
    private TextView noticeTitle, noticeText, noticeLeft, noticeRight, avatar, moneyIn, moneyOut, insightSub;
    private LinearLayout actions, notice, recent, funding, others, othersCard, txList, spend, merchants, events, info, nav;
    private ImageView noticeIcon, refreshBtn;
    private HorizontalScrollView navScroll;
    private View profile, lock, topBar;
    private EditText search, email, password;
    private ObjectAnimator spin;
    private View[] panes;
    private final List<LinearLayout> navItems = new ArrayList<>();
    private final Map<String, TextView> infoRows = new LinkedHashMap<>();
    private int current = HOME;

    // Registered at construction so the result still arrives if Android recreated this
    // activity while the user was away in the bank's app or browser.
    private final ActivityResultLauncher<LinkTokenConfiguration> link =
            registerForActivityResult(new OpenPlaidLink(), this::onLinkResult);

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.activity_main);
        net = findViewById(R.id.net);
        status = findViewById(R.id.status);
        homeLabel = findViewById(R.id.homeLabel);
        balance = findViewById(R.id.balance);
        accountLine = findViewById(R.id.accountLine);
        connect = findViewById(R.id.connect);
        accountsBtn = findViewById(R.id.accountsBtn);
        actions = findViewById(R.id.actions);
        notice = findViewById(R.id.notice);
        noticeIcon = findViewById(R.id.noticeIcon);
        noticeTitle = findViewById(R.id.noticeTitle);
        noticeText = findViewById(R.id.noticeText);
        noticeLeft = findViewById(R.id.noticeLeft);
        noticeRight = findViewById(R.id.noticeRight);
        recent = findViewById(R.id.recent);
        funding = findViewById(R.id.funding);
        others = findViewById(R.id.others);
        othersCard = findViewById(R.id.othersCard);
        accSub = findViewById(R.id.accSub);
        txList = findViewById(R.id.txList);
        txCount = findViewById(R.id.txCount);
        filterNote = findViewById(R.id.filterNote);
        spend = findViewById(R.id.spend);
        merchants = findViewById(R.id.merchants);
        moneyIn = findViewById(R.id.moneyIn);
        moneyOut = findViewById(R.id.moneyOut);
        insightSub = findViewById(R.id.insightSub);
        events = findViewById(R.id.events);
        eventCount = findViewById(R.id.eventCount);
        info = findViewById(R.id.info);
        nav = findViewById(R.id.nav);
        navScroll = findViewById(R.id.navScroll);
        avatar = findViewById(R.id.avatar);
        refreshBtn = findViewById(R.id.refreshBtn);
        search = findViewById(R.id.search);
        profile = findViewById(R.id.profile);
        lock = findViewById(R.id.lock);
        email = findViewById(R.id.email);
        password = findViewById(R.id.password);
        topBar = (View) avatar.getParent();
        panes = new View[]{findViewById(R.id.paneHome), findViewById(R.id.paneAccounts), findViewById(R.id.paneActivity),
                findViewById(R.id.paneInsights), findViewById(R.id.paneAdvanced)};

        // bottom bar: drag sideways for the ones that don't fit
        nav.addView(navItem(R.drawable.ic_nav_home, "Home", HOME));
        nav.addView(navItem(R.drawable.ic_bank, "Accounts", ACCOUNTS));
        nav.addView(navItem(R.drawable.ic_nav_list, "Activity", ACTIVITY));
        nav.addView(navItem(R.drawable.ic_insights, "Insights", INSIGHTS));
        nav.addView(navItem(R.drawable.ic_nav_tune, "Advanced", ADVANCED));
        navScroll.setFocusable(false);
        nav.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);     // typing never scrolls the bar
        navScroll.setOnTouchListener((v, e) -> {                               // let go of a drag: settle on whole tabs
            if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) v.postDelayed(this::snapNav, 220);
            return false;
        });
        navScroll.post(this::sizeNav);
        select(HOME, false);

        // top bar
        avatar.setOnClickListener(v -> openProfile());
        refreshBtn.setOnClickListener(v -> { if (connected()) io.execute(this::reloadAll); else toast("Connect a bank first"); });
        findViewById(R.id.addTop).setOnClickListener(v -> startLink(null));
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                query = s.toString().trim();
                if (!query.isEmpty() && current != ACTIVITY) select(ACTIVITY, true);
                renderTx();
            }
        });

        // home
        actions.addView(roundAction(R.drawable.ic_deposit, "Deposit", v -> showDetails(defaultAccount(), "Deposit funds")));
        actions.addView(roundAction(R.drawable.ic_withdraw, "Withdraw", v -> showMove("Withdraw")));
        actions.addView(roundAction(R.drawable.ic_transfer, "Transfer", v -> showMove("Transfer")));
        actions.addView(roundAction(R.drawable.ic_more, "More", v -> showMore()));
        connect.setOnClickListener(v -> startLink(null));
        accountsBtn.setOnClickListener(v -> select(ACCOUNTS, true));
        accountLine.setOnClickListener(v -> { if (connected()) showDetails(defaultAccount(), "Account details"); });
        findViewById(R.id.seeAll).setOnClickListener(v -> select(ACTIVITY, true));
        noticeLeft.setOnClickListener(v -> { noticeDismissed = true; notice.setVisibility(View.GONE); });

        // accounts
        findViewById(R.id.addBank).setOnClickListener(v -> startLink(null));

        // advanced
        for (String key : new String[]{"Status", "Banks", "Item IDs", "Accounts", "Last synced",
                "Environment", "Link SDK", "API calls", "Link events"}) {
            infoRows.put(key, infoRow(key));
        }
        findViewById(R.id.exportLogs).setOnClickListener(v -> exportLogs());
        findViewById(R.id.expire).setOnClickListener(v -> pickBank(v, "Expire which login?", b -> io.execute(() -> expireLogin(b))));
        findViewById(R.id.reconnectAdv).setOnClickListener(v -> pickBank(v, "Reconnect which bank?", this::reconnect));
        renderAdvanced();

        // profile
        findViewById(R.id.profileClose).setOnClickListener(v -> closeProfile());
        findViewById(R.id.profileExport).setOnClickListener(v -> exportLogs());
        findViewById(R.id.profileBankCard).setOnClickListener(v -> { closeProfile(); select(ACCOUNTS, true); });
        buildProfileMenu();

        // sign in
        findViewById(R.id.signIn).setOnClickListener(v -> signIn());
        findViewById(R.id.useFingerprint).setOnClickListener(v -> fingerprint());
        password.setOnEditorActionListener((v, id, e) -> { signIn(); return true; });
        findViewById(R.id.usePin).setOnClickListener(v -> setPinMode(!pinMode));
        password.addTextChangedListener(new TextWatcher() {          // a full PIN unlocks without pressing anything
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) { if (pinMode && locked && s.length() == 4) signIn(); }
        });
        showLock();

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (profile.getVisibility() == View.VISIBLE) closeProfile();
                else if (!query.isEmpty()) search.setText("");
                else if (current != HOME && !locked) select(HOME, true);
                else { setEnabled(false); getOnBackPressedDispatcher().onBackPressed(); }
            }
        });

        // Every step Link reports. A bank redirect that never comes back shows up here as
        // OPEN_OAUTH with nothing after it.
        Plaid.setLinkEventListener(e -> {
            String name = e.getEventName().getJson();
            String detail = describe(e.getMetadata());
            runOnUiThread(() -> event(name, detail));
            return Unit.INSTANCE;
        });

        io.execute(this::resumeFromServer);
    }

    /** The dot field sits behind everything, so every touch also nudges it. */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (net != null) net.track(ev);
        return super.dispatchTouchEvent(ev);
    }

    // ---------- sign in ----------

    // Demo sign-in, same test login as Plaid's sandbox bank. No accounts, no email, nothing stored.
    private static final String DEMO_USER = "user_good", DEMO_PASS = "pass_good", DEMO_PIN = "1234";
    private boolean pinMode = true;

    private void showLock() {
        locked = true;
        setPinMode(true);
        email.setText("");
        password.setText("");
        findViewById(R.id.lockError).setVisibility(View.GONE);
        findViewById(R.id.useFingerprint).setVisibility(canFingerprint() ? View.VISIBLE : View.GONE);
        for (View v : panes) v.setVisibility(View.INVISIBLE);
        topBar.setVisibility(View.INVISIBLE);
        navScroll.setVisibility(View.INVISIBLE);
        lock.setAlpha(1);
        lock.setVisibility(View.VISIBLE);
        if (canFingerprint()) lock.post(this::fingerprint);                // offer it straight away
    }

    private void unlock(String how) {
        locked = false;
        hideKeyboard();
        lock.animate().alpha(0).setDuration(250).withEndAction(() -> lock.setVisibility(View.GONE)).start();
        topBar.setVisibility(View.VISIBLE);
        navScroll.setVisibility(View.VISIBLE);
        select(current, true);
        event("Signed in", how);
    }

    /** PIN (default) or username + password. */
    private void setPinMode(boolean on) {
        pinMode = on;
        email.setVisibility(on ? View.GONE : View.VISIBLE);
        password.setText("");
        password.setHint(on ? "PIN" : "Password");
        password.setInputType(on ? InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setFilters(on ? new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(4)} : new android.text.InputFilter[0]);
        password.setGravity(on ? Gravity.CENTER : Gravity.CENTER_VERTICAL | Gravity.START);
        password.setLetterSpacing(on ? 0.6f : 0f);
        ((TextView) findViewById(R.id.usePin)).setText(on ? "Use username and password" : "Use PIN");
        ((TextView) findViewById(R.id.signIn)).setText(on ? "Unlock" : "Sign in");
        findViewById(R.id.lockError).setVisibility(View.GONE);
    }

    private void signIn() {
        if (pinMode) {
            if (DEMO_PIN.equals(password.getText().toString())) unlock("PIN");
            else { password.setText(""); lockError("Wrong PIN. The sandbox PIN is 1234"); }
            return;
        }
        if (DEMO_USER.equals(email.getText().toString().trim()) && DEMO_PASS.equals(password.getText().toString())) unlock("password");
        else lockError("Use the sandbox login: user_good / pass_good");
    }

    private boolean canFingerprint() {
        return BiometricManager.from(this).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                == BiometricManager.BIOMETRIC_SUCCESS;
    }

    private void fingerprint() {
        if (!locked) return;
        if (!canFingerprint()) { lockError("No fingerprint is set up on this phone"); return; }
        BiometricPrompt prompt = new BiometricPrompt(this, ContextCompat.getMainExecutor(this), new BiometricPrompt.AuthenticationCallback() {
            @Override
            public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                unlock("fingerprint");
            }

            @Override
            public void onAuthenticationError(int code, CharSequence msg) {
                if (code != BiometricPrompt.ERROR_NEGATIVE_BUTTON && code != BiometricPrompt.ERROR_USER_CANCELED
                        && code != BiometricPrompt.ERROR_CANCELED) lockError(msg.toString());
            }
        });
        prompt.authenticate(new BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock Rizvi Finance")
                .setSubtitle("Sandbox demo")
                .setNegativeButtonText("Use PIN")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                .build());
    }

    private void lockError(String msg) {
        TextView t = findViewById(R.id.lockError);
        t.setText(msg);
        t.setVisibility(View.VISIBLE);
        t.setTranslationX(0);
        t.animate().translationX(dp(8)).setDuration(380).setInterpolator(new CycleInterpolator(2)).start();
    }

    @Override
    protected void onStop() {
        super.onStop();
        backgroundedAt = SystemClock.elapsedRealtime();
    }

    @Override
    protected void onStart() {
        super.onStart();
        // Back after a while on its own (not from Link or the share sheet): ask to sign in again.
        if (!locked && !awayOnPurpose && backgroundedAt > 0 && SystemClock.elapsedRealtime() - backgroundedAt > RELOCK_AFTER_MS) {
            showLock();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        awayOnPurpose = false;
    }

    // ---------- navigation ----------

    private View navItem(int iconRes, String label, int pane) {
        LinearLayout item = vbox();
        item.setGravity(Gravity.CENTER);
        item.setPadding(dp(4), dp(6), dp(4), dp(6));
        item.setClickable(true);
        item.setFocusable(true);
        item.setContentDescription(label);
        item.setOnClickListener(v -> select(pane, true));

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        item.addView(icon, new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView t = text(label, 12, R.color.fg, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(0, dp(3), 0, 0);
        t.setGravity(Gravity.CENTER);                  // centre the label under its icon
        t.setSingleLine(true);
        item.addView(t, matchWrap());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(86), dp(62));
        lp.setMargins(dp(2), 0, dp(2), 0);
        item.setLayoutParams(lp);
        navItems.add(item);
        return item;
    }

    /** Exactly four whole tabs across the bar, so none is ever cut in half. */
    private void sizeNav() {
        int w = (navScroll.getWidth() - nav.getPaddingLeft() - nav.getPaddingRight()) / 4;
        for (LinearLayout item : navItems) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) item.getLayoutParams();
            lp.width = w;
            lp.setMargins(0, 0, 0, 0);
            item.setLayoutParams(lp);
        }
        nav.post(() -> reveal(navItems.get(current)));
    }

    private void snapNav() {
        if (navItems.isEmpty()) return;
        int w = navItems.get(0).getWidth();
        if (w > 0) navScroll.smoothScrollTo(Math.round((float) navScroll.getScrollX() / w) * w, 0);
    }

    /** Scroll the bar just enough to show the whole tab. */
    private void reveal(View item) {
        int x = navScroll.getScrollX(), pad = nav.getPaddingLeft();
        if (item.getLeft() - pad < x) x = item.getLeft() - pad;
        else if (item.getRight() + pad > x + navScroll.getWidth()) x = item.getRight() + pad - navScroll.getWidth();
        navScroll.smoothScrollTo(x, 0);
    }

    private void select(int pane, boolean animate) {
        int prev = current;
        current = pane;
        for (int i = 0; i < navItems.size(); i++) {
            LinearLayout item = navItems.get(i);
            boolean on = i == pane;
            item.setBackgroundResource(on ? R.drawable.nav_on : 0);
            ((ImageView) item.getChildAt(0)).setColorFilter(on ? Color.WHITE : 0xB3FFFFFF);
            ((TextView) item.getChildAt(1)).setTextColor(on ? Color.WHITE : 0xB3FFFFFF);
            item.setSelected(on);
            if (on) navScroll.post(() -> reveal(item));
        }
        if (locked) return;
        for (int i = 0; i < panes.length; i++) {
            View p = panes[i];
            if (i == pane) {
                p.setVisibility(View.VISIBLE);
                if (animate && prev != pane) {
                    p.setAlpha(0);
                    p.setTranslationY(dp(18));
                    p.animate().alpha(1).translationY(0).setDuration(260).setInterpolator(new DecelerateInterpolator()).start();
                }
            } else {
                p.setVisibility(View.GONE);
            }
        }
        if (pane != ACTIVITY && !query.isEmpty()) search.setText("");
    }

    private void openProfile() {
        renderProfile();
        profile.setVisibility(View.VISIBLE);
        profile.setAlpha(0);
        profile.setTranslationY(dp(40));
        profile.animate().alpha(1).translationY(0).setDuration(300).setInterpolator(new DecelerateInterpolator()).start();
    }

    private void closeProfile() {
        profile.animate().alpha(0).translationY(dp(40)).setDuration(220)
                .withEndAction(() -> profile.setVisibility(View.GONE)).start();
    }

    // ---------- banks ----------

    private boolean connected() { return !banks.isEmpty(); }

    private Bank firstBroken() {
        for (Bank b : banks) if (b.broken) return b;
        return null;
    }

    /** Every account from every linked bank, in link order. */
    private List<JSONObject> allAccounts() {
        List<JSONObject> out = new ArrayList<>();
        for (Bank b : banks) for (int i = 0; i < b.accounts.length(); i++) out.add(b.accounts.optJSONObject(i));
        return out;
    }

    private String bankNames() {
        List<String> names = new ArrayList<>();
        for (Bank b : banks) names.add(b.name);
        return names.isEmpty() ? "—" : TextUtils.join(", ", names);
    }

    private interface BankAction { void run(Bank b); }

    /** One bank: act straight away. Several: ask which. */
    private void pickBank(View anchor, String title, BankAction action) {
        if (!connected()) { toast("Connect a bank first"); return; }
        if (banks.size() == 1) { action.run(banks.get(0)); return; }
        PopupMenu m = new PopupMenu(this, anchor);
        m.getMenu().add(0, 0, 0, title).setEnabled(false);
        for (int i = 0; i < banks.size(); i++) m.getMenu().add(0, i + 1, i + 1, banks.get(i).name + (banks.get(i).broken ? "  ·  login required" : ""));
        m.setOnMenuItemClickListener(item -> { action.run(banks.get(item.getItemId() - 1)); return true; });
        m.show();
    }

    // ---------- Link ----------

    /** Banks may already be linked on the server (from the web page or an earlier run). */
    private void resumeFromServer() {
        try {
            JSONArray items = post("status", new JSONObject()).getJSONObject("response").optJSONArray("items");
            for (int i = 0; items != null && i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                JSONObject inst = it.optJSONObject("institution");
                Bank b = new Bank(it.optString("item_id"), inst == null ? "Bank" : inst.optString("name", "Bank"),
                        inst == null ? "" : inst.optString("institution_id"));
                banks.add(b);
                ui(() -> event("Bank already linked on the server", b.name));
            }
            reloadAll();
        } catch (IOException e) {
            fail("Can't reach the server on the PC. Is gui.py running and adb reverse set up?");
        } catch (Exception e) {
            fail(e.getMessage());
        }
    }

    private void reconnect(Bank b) {
        repairing = b;
        startLink(b);
    }

    /** repair = a linked bank whose login needs fixing (Link update mode); null = link another bank. */
    private void startLink(Bank repair) {
        connect.setEnabled(false);
        io.execute(() -> {
            JSONObject body = obj("android", true);
            if (repair != null) put(body, "item_id", repair.itemId);
            JSONObject r = call("link_token", body, null);
            if (r == null) { repairing = null; ui(() -> connect.setEnabled(true)); return; }
            String token = r.optString("link_token");
            ui(() -> {
                awayOnPurpose = true;                      // Link and the bank aren't "leaving the app"
                link.launch(new LinkTokenConfiguration.Builder().token(token).build());
            });
        });
    }

    private void onLinkResult(LinkResult result) {
        connect.setEnabled(true);
        Bank repair = repairing;
        repairing = null;
        if (result instanceof LinkSuccess) {
            LinkSuccess ok = (LinkSuccess) result;
            if (repair != null) {                          // update mode: same Item, nothing to exchange
                event("Login repaired", repair.name);
                repair.broken = false;
                io.execute(() -> { loadBank(repair); afterLoad(); });
                return;
            }
            LinkInstitution inst = ok.getMetadata().getInstitution();
            String name = inst == null ? "Your bank" : inst.getName();
            String id = inst == null ? "" : inst.getId();
            event("public_token received", name);
            io.execute(() -> {
                JSONObject r = call("exchange", obj("public_token", ok.getPublicToken(),
                        "institution", obj("name", name, "institution_id", id)), null);
                if (r == null) return;
                Bank b = new Bank(r.optString("item_id"), name, id);
                banks.add(b);
                noticeDismissed = false;
                loadBank(b);
                afterLoad();
            });
        } else if (result instanceof LinkExit) {
            LinkError err = ((LinkExit) result).getError();
            event("Link closed", err == null ? "by the user" : err.getErrorCode().getJson() + "  " + err.getErrorMessage());
        }
    }

    // ---------- data (background thread) ----------

    private void reloadAll() {
        for (Bank b : banks) loadBank(b);
        afterLoad();
    }

    /** /auth/get, /identity/get and /accounts/balance/get for one bank, then its new transactions. */
    private void loadBank(Bank b) {
        setBusy(true);
        try {
            JSONObject auth = call("auth", null, b);
            if (auth == null) return;
            readNumbers(auth.optJSONObject("numbers"));
            b.accounts = auth.optJSONArray("accounts");
            JSONObject id = call("identity", null, b);
            if (id != null) readOwners(id.optJSONArray("accounts"));
            JSONObject bal = call("balance", null, b);    // live from the bank, not the cached copy in /auth/get
            if (bal != null) b.accounts = bal.optJSONArray("accounts");
            for (int i = 0; i < b.accounts.length(); i++) bankOf.put(b.accounts.optJSONObject(i).optString("account_id"), b);
            b.broken = false;
            syncTx(b);
        } finally {
            setBusy(false);
        }
    }

    private void afterLoad() {
        lastSync = new SimpleDateFormat("HH:mm:ss", UK).format(new Date());
        List<JSONObject> copy = new ArrayList<>(txs);
        copy.sort((a, c) -> c.optString("date").compareTo(a.optString("date")));
        txView = copy;
        ui(() -> { renderHealth(); renderAccounts(); renderTx(); renderInsights(); });
    }

    /** Sandbox only: forces ITEM_LOGIN_REQUIRED on one bank, then reads its balance so the real error comes back. */
    private void expireLogin(Bank b) {
        if (call("break", null, b) == null) return;
        call("balance", null, b);
    }

    /** Unlink a bank: the server calls /item/remove, then its accounts and transactions go from the app. */
    private void removeBank(Bank b) {
        if (call("remove", null, b) == null) return;
        banks.remove(b);
        Set<String> gone = new HashSet<>();
        for (int i = 0; i < b.accounts.length(); i++) gone.add(b.accounts.optJSONObject(i).optString("account_id"));
        txs.removeIf(t -> gone.contains(t.optString("account_id")));
        for (String id : gone) { bankOf.remove(id); bacs.remove(id); intl.remove(id); owners.remove(id); }
        ui(() -> event("Bank removed", b.name));
        afterLoad();
    }

    /** /transactions/sync is cursor based: keep asking while has_more, then keep next_cursor for next time. */
    private void syncTx(Bank b) {
        JSONObject r;
        do {
            r = call("transactions", b.cursor.isEmpty() ? null : obj("cursor", b.cursor), b);
            if (r == null) return;
            Set<String> stale = new HashSet<>();
            for (String key : new String[]{"removed", "modified"}) {
                JSONArray list = r.optJSONArray(key);
                for (int i = 0; list != null && i < list.length(); i++) stale.add(list.optJSONObject(i).optString("transaction_id"));
            }
            txs.removeIf(t -> stale.contains(t.optString("transaction_id")));
            for (String key : new String[]{"added", "modified"}) {
                JSONArray list = r.optJSONArray(key);
                for (int i = 0; list != null && i < list.length(); i++) txs.add(list.optJSONObject(i));
            }
            b.cursor = r.optString("next_cursor", b.cursor);
        } while (r.optBoolean("has_more"));
    }

    private void readNumbers(JSONObject numbers) {
        if (numbers == null) return;
        index(numbers.optJSONArray("bacs"), bacs);
        index(numbers.optJSONArray("international"), intl);
    }

    private static void index(JSONArray rows, Map<String, JSONObject> into) {
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject n = rows.optJSONObject(i);
            into.put(n.optString("account_id"), n);
        }
    }

    private void readOwners(JSONArray list) {
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject a = list.optJSONObject(i);
            List<String> names = new ArrayList<>();
            JSONArray os = a.optJSONArray("owners");
            for (int j = 0; os != null && j < os.length(); j++) {
                JSONObject o = os.optJSONObject(j);
                if (ownerInfo == null) ownerInfo = o;
                JSONArray ns = o.optJSONArray("names");
                for (int k = 0; ns != null && k < ns.length(); k++) names.add(ns.optString(k));
            }
            owners.put(a.optString("account_id"), TextUtils.join(", ", names));
            if (holder.isEmpty() && !names.isEmpty()) holder = names.get(0);
        }
    }

    // ---------- rendering (UI thread) ----------

    /** Accounts pane grouped by bank, plus the Home balance and account line. */
    private void renderAccounts() {
        funding.removeAllViews();
        others.removeAllViews();
        double total = 0;
        String code = "GBP";
        boolean defaultSet = false;
        int cash = 0, other = 0, n = 0;
        for (Bank bk : banks) {
            boolean headCash = false, headOther = false;
            for (int i = 0; i < bk.accounts.length(); i++) {
                JSONObject a = bk.accounts.optJSONObject(i);
                n++;
                if (isCash(a)) {
                    if (!headCash) { funding.addView(bankHeader(bk, cash > 0)); headCash = true; }
                    JSONObject b = a.optJSONObject("balances");
                    if (b != null && !b.isNull("current")) total += b.optDouble("current");
                    code = currency(a);
                    boolean isDefault = !defaultSet && "checking".equals(a.optString("subtype"));
                    defaultSet |= isDefault;
                    View row = accountRow(a, isDefault);
                    funding.addView(row);
                    animateIn(row, cash++);
                } else {
                    if (!headOther) { others.addView(bankHeader(bk, other > 0)); headOther = true; }
                    View row = accountRow(a, false);
                    others.addView(row);
                    animateIn(row, other++);
                }
            }
        }
        if (cash == 0) funding.addView(empty(connected() ? "No current or savings accounts linked." : "No bank linked yet."));
        othersCard.setVisibility(other > 0 ? View.VISIBLE : View.GONE);
        accSub.setText(!connected() ? "Link a bank to see its accounts."
                : banks.size() + (banks.size() == 1 ? " bank" : " banks") + "  ·  " + n + " accounts  ·  tap one for its details");

        homeLabel.setText(banks.size() > 1 ? "Total cash across " + banks.size() + " banks  ·  " + code : "Total cash  ·  " + code);
        countUp(total, code);
        JSONObject def = defaultAccount();
        JSONObject b = def == null ? null : bacs.get(def.optString("account_id"));
        accountLine.setText(!connected() ? "Link a bank to see live balances"
                : b == null ? bankNames() : sortCode(b.optString("sort_code")) + "  ·  " + b.optString("account"));
        accountLine.setCompoundDrawablesRelativeWithIntrinsicBounds(connected() ? tinted(R.drawable.ic_bank, 18) : null, null, null, null);
        if (!holder.isEmpty()) avatar.setText(initials(holder));
        connect.setVisibility(connected() ? View.GONE : View.VISIBLE);
        accountsBtn.setVisibility(connected() ? View.VISIBLE : View.GONE);
        if (firstBroken() == null && !noticeDismissed && connected()) showNotice(null);
        if (!connected()) notice.setVisibility(View.GONE);
        renderAdvanced();
    }

    /** Bank name above its accounts, with its own menu: refresh, reconnect, expire login, remove. */
    private View bankHeader(Bank bk, boolean gap) {
        LinearLayout row = hbox();
        row.setPadding(0, gap ? dp(14) : dp(2), 0, dp(2));
        TextView t = text(bk.name.toUpperCase(UK) + (bk.broken ? "  ·  LOGIN REQUIRED" : ""), 12,
                bk.broken ? R.color.bad_fg : R.color.fg_dim, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setLetterSpacing(0.08f);
        row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ImageView more = new ImageView(this);
        more.setImageResource(R.drawable.ic_more);
        more.setColorFilter(getColor(R.color.fg_dim));
        more.setPadding(dp(7), dp(7), dp(7), dp(7));
        more.setBackgroundResource(attr(android.R.attr.selectableItemBackgroundBorderless));
        more.setContentDescription("Options for " + bk.name);
        more.setOnClickListener(v -> bankMenu(v, bk));
        row.addView(more, new LinearLayout.LayoutParams(dp(34), dp(34)));
        return row;
    }

    private void bankMenu(View anchor, Bank bk) {
        PopupMenu m = new PopupMenu(this, anchor);
        m.getMenu().add(0, 1, 0, "Refresh");
        m.getMenu().add(0, 2, 1, bk.broken ? "Reconnect (login required)" : "Reconnect");
        m.getMenu().add(0, 3, 2, "Expire login (sandbox)");
        m.getMenu().add(0, 4, 3, "Remove " + bk.name);
        m.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1: io.execute(() -> { loadBank(bk); afterLoad(); }); break;
                case 2: reconnect(bk); break;
                case 3: io.execute(() -> expireLogin(bk)); break;
                case 4: confirmRemove(bk); break;
            }
            return true;
        });
        m.show();
    }

    private void confirmRemove(Bank bk) {
        Sheet s = sheet("Remove " + bk.name + "?");
        s.body.addView(note("Its accounts and transactions leave the app, and Plaid invalidates the connection. You can link it again any time."));
        s.body.addView(bigButton("Remove bank", true, v -> { s.dialog.dismiss(); io.execute(() -> removeBank(bk)); }));
        s.body.addView(bigButton("Keep it", false, v -> s.dialog.dismiss()));
        s.dialog.show();
    }

    /** bad == null: the "linked" card. Otherwise the red card for the bank that needs its login repaired. */
    private void showNotice(Bank bad) {
        notice.setVisibility(View.VISIBLE);
        notice.setBackgroundResource(bad != null ? R.drawable.glass_bad : R.drawable.glass);
        noticeIcon.setImageResource(bad != null ? R.drawable.ic_warning : R.drawable.ic_link);
        if (bad != null) {
            noticeTitle.setText(bad.name + " needs you to sign in again");
            noticeText.setText("The bank asked for the login to be confirmed. Its balances and activity pause until you reconnect.");
            noticeRight.setText("Reconnect");
            noticeRight.setOnClickListener(v -> reconnect(bad));
        } else {
            int n = allAccounts().size();
            noticeTitle.setText(banks.size() == 1 ? banks.get(0).name + " is linked" : banks.size() + " banks linked");
            noticeText.setText((banks.size() > 1 ? bankNames() + ". " : "") + n + " accounts shared through Plaid. Read-only, and you can remove a bank any time.");
            noticeRight.setText("View accounts");
            noticeRight.setOnClickListener(v -> select(ACCOUNTS, true));
        }
    }

    private View accountRow(JSONObject a, boolean isDefault) {
        LinearLayout row = hbox();
        row.setPadding(0, dp(11), 0, dp(11));
        row.setBackgroundResource(attr(android.R.attr.selectableItemBackground));
        row.setOnClickListener(v -> showDetails(a, "Account details"));

        row.addView(icon(iconFor(a)));

        LinearLayout mid = vbox();
        LinearLayout line = hbox();
        TextView name = text(a.optString("name"), 16, R.color.fg, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        line.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (isDefault) {
            TextView chip = text("Default", 11, R.color.good, Typeface.create("sans-serif-medium", Typeface.NORMAL));
            chip.setBackgroundResource(R.drawable.chip_good);
            chip.setPadding(dp(8), dp(2), dp(8), dp(2));
            LinearLayout.LayoutParams lp = wrap();
            lp.setMarginStart(dp(6));
            line.addView(chip, lp);
        }
        mid.addView(line, matchWrap());
        String mask = a.optString("mask");
        JSONObject b = a.optJSONObject("balances");
        String amount = b == null || b.isNull("current") ? "—" : money(b.optDouble("current"), currency(a));
        mid.addView(text((mask.isEmpty() || "null".equals(mask) ? "" : "•••• " + mask + "  ·  ") + amount, 13, R.color.fg_dim, Typeface.DEFAULT));
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        midLp.setMarginStart(dp(12));
        row.addView(mid, midLp);

        ImageView chev = new ImageView(this);
        chev.setImageResource(R.drawable.ic_chevron);
        chev.setColorFilter(getColor(R.color.fg_dim));
        row.addView(chev, new LinearLayout.LayoutParams(dp(20), dp(20)));
        return row;
    }

    private void renderTx() {
        txList.removeAllViews();
        recent.removeAllViews();
        List<JSONObject> all = txView, shown = new ArrayList<>();
        String q = query.toLowerCase(UK);
        for (JSONObject t : all) {
            if (q.isEmpty() || merchant(t).toLowerCase(UK).contains(q) || category(t).toLowerCase(UK).contains(q)
                    || bankName(t).toLowerCase(UK).contains(q)) shown.add(t);
        }
        txCount.setText(q.isEmpty() ? String.valueOf(all.size()) : shown.size() + " of " + all.size());
        filterNote.setText(q.isEmpty() ? (banks.size() > 1 ? "Newest first, all banks. Search from the top bar." : "Newest first. Search from the top bar.")
                : "Matching “" + query + "”  ·  back clears it");
        if (all.isEmpty()) {
            txList.addView(empty(connected() ? "Still syncing. Tap refresh in a few seconds." : "Transactions appear here after the first sync."));
            recent.addView(empty(connected() ? "Still syncing." : "Your latest transactions show here."));
            return;
        }
        if (shown.isEmpty()) txList.addView(empty("Nothing matches that search."));
        for (int i = 0; i < Math.min(shown.size(), TX_MAX); i++) {
            View row = txRow(shown.get(i));
            txList.addView(row);
            if (i < 12) animateIn(row, i);
        }
        for (int i = 0; i < Math.min(all.size(), RECENT); i++) {
            View row = txRow(all.get(i));
            recent.addView(row);
            animateIn(row, i);
        }
    }

    private String bankName(JSONObject t) {
        Bank b = bankOf.get(t.optString("account_id"));
        return b == null ? "" : b.name;
    }

    private View txRow(JSONObject t) {
        LinearLayout row = hbox();
        row.setPadding(0, dp(10), 0, dp(10));
        String merchant = merchant(t);

        TextView badge = text(merchant.isEmpty() ? "?" : merchant.substring(0, 1).toUpperCase(UK), 17, R.color.fg,
                Typeface.create("sans-serif-medium", Typeface.NORMAL));
        badge.setGravity(Gravity.CENTER);
        badge.setBackgroundResource(R.drawable.round_glass);
        row.addView(badge, new LinearLayout.LayoutParams(dp(46), dp(46)));

        LinearLayout mid = vbox();
        TextView name = text(merchant, 16, R.color.fg, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(name);
        String where = banks.size() > 1 ? bankName(t) + "  ·  " : "";          // which bank, once there's more than one
        TextView meta = text(where + shortDate(t.optString("date")) + "  ·  " + category(t), 13, R.color.fg_dim, Typeface.DEFAULT);
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(meta);
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        midLp.setMarginStart(dp(14));
        midLp.setMarginEnd(dp(8));
        row.addView(mid, midLp);

        // Plaid amounts are positive for money out of the account.
        double amt = t.optDouble("amount");
        row.addView(text((amt > 0 ? "−" : "+") + money(Math.abs(amt), txCurrency(t)), 16, amt > 0 ? R.color.fg : R.color.good,
                Typeface.create("sans-serif-medium", Typeface.NORMAL)));
        return row;
    }

    private void renderInsights() {
        double in = 0, out = 0;
        Map<String, Double> byCat = new LinkedHashMap<>(), byMerchant = new LinkedHashMap<>();
        Map<String, Integer> visits = new HashMap<>();
        String first = null, last = null;
        List<JSONObject> all = txView;
        for (JSONObject t : all) {
            double amt = t.optDouble("amount");
            String d = t.optString("date");
            if (first == null || d.compareTo(first) < 0) first = d;
            if (last == null || d.compareTo(last) > 0) last = d;
            if (amt < 0) { in += -amt; continue; }
            out += amt;
            byCat.merge(category(t), amt, Double::sum);
            byMerchant.merge(merchant(t), amt, Double::sum);
            visits.merge(merchant(t), 1, Integer::sum);
        }
        moneyIn.setText(all.isEmpty() ? "—" : "+" + money(in, "GBP"));
        moneyOut.setText(all.isEmpty() ? "—" : money(out, "GBP"));
        insightSub.setText(first == null ? "Built from your synced transactions."
                : shortDate(first) + " to " + shortDate(last) + "  ·  " + all.size() + " transactions" + (banks.size() > 1 ? "  ·  " + banks.size() + " banks" : ""));

        spend.removeAllViews();
        List<Map.Entry<String, Double>> cats = sorted(byCat);
        for (int i = 0; i < Math.min(6, cats.size()); i++) spend.addView(bar(cats.get(i).getKey(), cats.get(i).getValue(), cats.get(0).getValue(), i));
        if (cats.isEmpty()) spend.addView(empty("No spending yet."));

        merchants.removeAllViews();
        List<Map.Entry<String, Double>> top = sorted(byMerchant);
        for (int i = 0; i < Math.min(5, top.size()); i++) {
            Map.Entry<String, Double> e = top.get(i);
            LinearLayout row = hbox();
            row.setPadding(0, dp(9), 0, dp(9));
            TextView badge = text(e.getKey().isEmpty() ? "?" : e.getKey().substring(0, 1).toUpperCase(UK), 16, R.color.fg,
                    Typeface.create("sans-serif-medium", Typeface.NORMAL));
            badge.setGravity(Gravity.CENTER);
            badge.setBackgroundResource(R.drawable.round_glass);
            row.addView(badge, new LinearLayout.LayoutParams(dp(40), dp(40)));
            LinearLayout mid = vbox();
            TextView name = text(e.getKey(), 15, R.color.fg, Typeface.create("sans-serif-medium", Typeface.NORMAL));
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            mid.addView(name);
            int n = visits.getOrDefault(e.getKey(), 0);
            mid.addView(text(n + (n == 1 ? " payment" : " payments"), 13, R.color.fg_dim, Typeface.DEFAULT));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            lp.setMarginStart(dp(12));
            row.addView(mid, lp);
            row.addView(text(money(e.getValue(), "GBP"), 15, R.color.fg, Typeface.create("sans-serif-medium", Typeface.NORMAL)));
            merchants.addView(row);
            animateIn(row, i);
        }
    }

    private View bar(String label, double value, double max, int i) {
        LinearLayout block = vbox();
        block.setPadding(0, dp(7), 0, dp(7));
        LinearLayout head = hbox();
        head.addView(text(label, 14, R.color.fg, Typeface.DEFAULT), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        head.addView(text(money(value, "GBP"), 14, R.color.fg, Typeface.create("sans-serif-medium", Typeface.NORMAL)));
        block.addView(head);
        LinearLayout track = hbox();
        track.setBackgroundResource(R.drawable.bar_track_dark);
        View fill = new View(this);
        fill.setBackgroundResource(R.drawable.bar_fill);
        float share = (float) (value / max);
        track.addView(fill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, share));
        track.addView(new View(this), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1 - share + 0.0001f));
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(7));
        tl.topMargin = dp(6);
        block.addView(track, tl);
        fill.setPivotX(0);
        fill.setScaleX(0);
        fill.animate().scaleX(1).setStartDelay(i * 90L).setDuration(900).setInterpolator(new DecelerateInterpolator()).start();
        return block;
    }

    private static List<Map.Entry<String, Double>> sorted(Map<String, Double> m) {
        List<Map.Entry<String, Double>> l = new ArrayList<>(m.entrySet());
        l.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        return l;
    }

    private void renderProfile() {
        String name = holder.isEmpty() ? "Rizvi Finance" : holder;
        ((TextView) findViewById(R.id.profileName)).setText(name);
        ((TextView) findViewById(R.id.profileAvatar)).setText(holder.isEmpty() ? "RF" : initials(holder));
        ((TextView) findViewById(R.id.profileBank)).setText(!connected() ? "No bank linked"
                : banks.size() == 1 ? banks.get(0).name : banks.size() + " banks");
        TextView st = findViewById(R.id.profileStatus);
        Bank bad = firstBroken();
        st.setText(!connected() ? "Sandbox" : bad != null ? "Login required" : "Active");
        st.setTextColor(getColor(bad != null ? R.color.bad_fg : R.color.fg));
        ((TextView) findViewById(R.id.profileBankTitle)).setText(connected() ? bankNames() : "No bank linked");
        ((TextView) findViewById(R.id.profileBankSub)).setText(connected() ? allAccounts().size() + " accounts  ·  linked through Plaid" : "Link one from Home");
    }

    private void buildProfileMenu() {
        LinearLayout menu = findViewById(R.id.profileMenu);
        menu.addView(menuRow(R.drawable.ic_person, "Personal info", "What your bank has on file", v -> showPersonal()));
        menu.addView(menuRow(R.drawable.ic_bank, "Account details", "Sort code, account number, IBAN", v -> showDetails(defaultAccount(), "Account details")));
        menu.addView(menuRow(R.drawable.ic_link, "Linked banks", "Add, reconnect or remove a bank", v -> { closeProfile(); select(ACCOUNTS, true); }));
        menu.addView(menuRow(R.drawable.ic_insights, "Insights", "Money in, money out, top merchants", v -> { closeProfile(); select(INSIGHTS, true); }));
        menu.addView(menuRow(R.drawable.ic_nav_tune, "Advanced", "Connection, sandbox tools, logs", v -> { closeProfile(); select(ADVANCED, true); }));
        menu.addView(menuRow(R.drawable.ic_fingerprint, "Lock app", "Sign in again with PIN, fingerprint or password", v -> { closeProfile(); showLock(); }));
    }

    private View menuRow(int iconRes, String title, String subtitle, View.OnClickListener click) {
        LinearLayout row = hbox();
        row.setPadding(dp(4), dp(14), dp(4), dp(14));
        row.setBackgroundResource(attr(android.R.attr.selectableItemBackground));
        row.setOnClickListener(click);
        ImageView i = new ImageView(this);
        i.setImageResource(iconRes);
        i.setColorFilter(Color.WHITE);
        row.addView(i, new LinearLayout.LayoutParams(dp(26), dp(26)));
        LinearLayout mid = vbox();
        mid.addView(text(title, 17, R.color.fg, Typeface.create("sans-serif-medium", Typeface.NORMAL)));
        mid.addView(text(subtitle, 14, R.color.fg_dim, Typeface.DEFAULT));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        lp.setMarginStart(dp(18));
        row.addView(mid, lp);
        ImageView chev = new ImageView(this);
        chev.setImageResource(R.drawable.ic_chevron);
        chev.setColorFilter(getColor(R.color.fg_dim));
        row.addView(chev, new LinearLayout.LayoutParams(dp(22), dp(22)));
        return row;
    }

    private TextView infoRow(String key) {
        LinearLayout row = hbox();
        row.setPadding(0, dp(7), 0, dp(7));
        row.addView(text(key, 13, R.color.fg_dim, Typeface.DEFAULT), new LinearLayout.LayoutParams(dp(104), ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView value = text("—", 13, R.color.fg, Typeface.MONOSPACE);
        value.setGravity(Gravity.END);
        value.setTextIsSelectable(true);
        row.addView(value, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        info.addView(row, matchWrap());
        return value;
    }

    private void renderAdvanced() {
        int calls;
        synchronized (apiLog) { calls = apiLog.length(); }
        int evs;
        synchronized (eventLog) { evs = eventLog.size(); }
        Bank bad = firstBroken();
        List<String> items = new ArrayList<>();
        for (Bank b : banks) items.add(b.itemId);
        infoRows.get("Status").setText(!connected() ? "Not connected" : bad != null ? "ITEM_LOGIN_REQUIRED (" + bad.name + ")" : "Active");
        infoRows.get("Status").setTextColor(getColor(bad != null ? R.color.bad_fg : R.color.fg));
        infoRows.get("Banks").setText(bankNames());
        infoRows.get("Item IDs").setText(items.isEmpty() ? "—" : TextUtils.join("\n", items));
        infoRows.get("Accounts").setText(connected() ? String.valueOf(allAccounts().size()) : "—");
        infoRows.get("Last synced").setText(lastSync.isEmpty() ? "—" : lastSync);
        infoRows.get("Environment").setText("Sandbox · GB · via gui.py");
        infoRows.get("Link SDK").setText("Android " + Plaid.getVERSION_NAME());
        infoRows.get("API calls").setText(String.valueOf(calls));
        infoRows.get("Link events").setText(String.valueOf(evs));
        eventCount.setText(String.valueOf(evs));
    }

    /** Status pill, dot colour and the red notice follow whichever bank (if any) needs its login repaired. */
    private void renderHealth() {
        Bank bad = firstBroken();
        boolean on = connected();
        status.setText(!on ? "Not connected" : bad != null ? "Login required" : "Active");
        status.setBackgroundResource(!on ? R.drawable.pill_status : bad != null ? R.drawable.pill_bad : R.drawable.pill_ok);
        status.setTextColor(!on ? Color.WHITE : getColor(bad != null ? R.color.warn : R.color.navy));
        net.setBroken(bad != null);
        if (bad != null) showNotice(bad);
        else if (on && !noticeDismissed) showNotice(null);
        else notice.setVisibility(View.GONE);
    }

    private void markBroken(Bank b) {
        b.broken = true;
        renderHealth();
        renderAccounts();
        notice.setTranslationX(0);
        notice.animate().translationX(dp(10)).setDuration(400).setInterpolator(new CycleInterpolator(2)).start();
    }

    /** Spins the refresh icon while calls are running. */
    private void setBusy(boolean on) {
        ui(() -> {
            busy = Math.max(0, busy + (on ? 1 : -1));
            if (busy > 0 && spin == null) {
                spin = ObjectAnimator.ofFloat(refreshBtn, View.ROTATION, refreshBtn.getRotation(), refreshBtn.getRotation() + 360);
                spin.setDuration(900);
                spin.setRepeatCount(ValueAnimator.INFINITE);
                spin.setInterpolator(new LinearInterpolator());
                spin.start();
            } else if (busy == 0 && spin != null) {
                spin.cancel();
                spin = null;
                refreshBtn.animate().rotation(0).setDuration(200).start();
            }
        });
    }

    // ---------- bottom sheets ----------

    private void showMore() {
        Sheet s = sheet("More");
        s.body.addView(sheetRow(R.drawable.ic_bank, "Account details", v -> { s.dialog.dismiss(); showDetails(defaultAccount(), "Account details"); }));
        s.body.addView(sheetRow(R.drawable.ic_refresh, "Refresh all banks", v -> { s.dialog.dismiss(); io.execute(this::reloadAll); }));
        s.body.addView(sheetRow(R.drawable.ic_add, "Link another bank", v -> { s.dialog.dismiss(); startLink(null); }));
        s.body.addView(sheetRow(R.drawable.ic_insights, "Insights", v -> { s.dialog.dismiss(); select(INSIGHTS, true); }));
        s.body.addView(sheetRow(R.drawable.ic_nav_tune, "Advanced", v -> { s.dialog.dismiss(); select(ADVANCED, true); }));
        s.dialog.show();
    }

    private View sheetRow(int iconRes, String label, View.OnClickListener click) {
        LinearLayout row = hbox();
        row.setPadding(dp(4), dp(15), dp(4), dp(15));
        row.setBackgroundResource(attr(android.R.attr.selectableItemBackground));
        row.setOnClickListener(click);
        ImageView i = new ImageView(this);
        i.setImageResource(iconRes);
        i.setColorFilter(getColor(R.color.blue));
        row.addView(i, new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView t = text(label, 16, R.color.ink, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        lp.setMarginStart(dp(16));
        row.addView(t, lp);
        return row;
    }

    /** Copyable payment details for one account, straight from /auth/get. */
    private void showDetails(JSONObject a, String title) {
        if (a == null) { toast("Connect a bank first"); return; }
        Sheet s = sheet(title);
        String id = a.optString("account_id");
        Bank bk = bankOf.get(id);
        s.body.addView(note("Pay into " + a.optString("name") + (bk == null || banks.size() < 2 ? "" : " at " + bk.name)
                + " from any UK bank with these details."));
        JSONObject b = bacs.get(id), n = intl.get(id);
        if (b != null) {
            s.body.addView(field("Sort code", sortCode(b.optString("sort_code")), b.optString("sort_code")));
            s.body.addView(field("Account number", b.optString("account"), b.optString("account")));
        }
        if (n != null) {
            s.body.addView(field("IBAN", spaced(n.optString("iban")), n.optString("iban")));
            s.body.addView(field("BIC", n.optString("bic"), n.optString("bic")));
        }
        if (b == null && n == null) s.body.addView(note("Plaid returned no payment details for this type of account."));
        String owner = owners.get(id);
        if (owner != null && !owner.isEmpty()) s.body.addView(field("Account holder", owner, owner));

        if (b != null || n != null) {
            TextView or = text("or", 15, R.color.dim, Typeface.DEFAULT);
            or.setGravity(Gravity.CENTER);
            or.setPadding(0, dp(16), 0, dp(4));
            s.body.addView(or, matchWrap());
            TextView hint = note("Send the details to whoever is paying you.");
            hint.setGravity(Gravity.CENTER);
            s.body.addView(hint, matchWrap());
            StringBuilder msg = new StringBuilder(a.optString("name"));
            if (owner != null && !owner.isEmpty()) msg.append("\nName: ").append(owner);
            if (b != null) msg.append("\nSort code: ").append(sortCode(b.optString("sort_code"))).append("\nAccount number: ").append(b.optString("account"));
            if (n != null) msg.append("\nIBAN: ").append(n.optString("iban")).append("\nBIC: ").append(n.optString("bic"));
            s.body.addView(bigButton("Share account details", false, v -> share(new Intent(Intent.ACTION_SEND)
                    .setType("text/plain").putExtra(Intent.EXTRA_TEXT, msg.toString()), "Share account details")));
        }
        s.dialog.show();
    }

    /** Names, emails, phones and addresses the bank returned in /identity/get. */
    private void showPersonal() {
        JSONObject who = ownerInfo;
        if (who == null) { toast(connected() ? "No identity data from these banks" : "Connect a bank first"); return; }
        Sheet s = sheet("Personal info");
        s.body.addView(note("What your bank has on file, read through Plaid Identity."));
        addAll(s, "Name", who.optJSONArray("names"), null);
        addAll(s, "Email", who.optJSONArray("emails"), "data");
        addAll(s, "Phone", who.optJSONArray("phone_numbers"), "data");
        JSONArray addresses = who.optJSONArray("addresses");
        for (int i = 0; addresses != null && i < addresses.length(); i++) {
            JSONObject d = addresses.optJSONObject(i).optJSONObject("data");
            if (d == null) continue;
            List<String> parts = new ArrayList<>();
            for (String k : new String[]{"street", "city", "region", "postal_code", "country"}) {
                String v = d.optString(k);
                if (!v.isEmpty() && !"null".equals(v)) parts.add(v);
            }
            String line = TextUtils.join(", ", parts);
            s.body.addView(field(addresses.optJSONObject(i).optBoolean("primary") ? "Address (primary)" : "Address", line, line));
        }
        s.dialog.show();
    }

    private void addAll(Sheet s, String label, JSONArray items, String key) {
        for (int i = 0; items != null && i < items.length(); i++) {
            String v = key == null ? items.optString(i) : items.optJSONObject(i).optString(key);
            boolean primary = key != null && items.optJSONObject(i).optBoolean("primary");
            if (!v.isEmpty()) s.body.addView(field(primary ? label + " (primary)" : label, v, v));
        }
    }

    /** Withdraw or move money between accounts (across banks too). Sandbox: drafts it and explains what production would do. */
    private void showMove(String kind) {
        List<JSONObject> cash = new ArrayList<>();
        for (JSONObject a : allAccounts()) if (isCash(a)) cash.add(a);
        if (cash.isEmpty()) { toast("Connect a bank first"); return; }
        boolean transfer = "Transfer".equals(kind);
        Sheet s = sheet(kind);
        s.body.addView(note(transfer ? "Move money between your accounts, at the same bank or across banks." : "Send money out to another bank account."));

        LinearLayout amountRow = hbox();
        amountRow.setPadding(0, dp(14), 0, dp(6));
        amountRow.addView(text("£", 40, R.color.dim, Typeface.create("sans-serif-medium", Typeface.NORMAL)));
        EditText amount = new EditText(this);
        amount.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        amount.setHint("0.00");
        amount.setHintTextColor(0x66111112);
        amount.setTextColor(getColor(R.color.ink));
        amount.setTextSize(40);
        amount.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        amount.setBackground(null);
        amountRow.addView(amount, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        s.body.addView(amountRow);

        List<String> names = new ArrayList<>();
        for (JSONObject a : cash) {
            String where = banks.size() > 1 ? bankName(a) + " · " : "";
            names.add(where + a.optString("name") + "  ·  " + money(a.optJSONObject("balances").optDouble("current"), currency(a)));
        }
        s.body.addView(label("From"));
        Spinner from = spinner(names);
        s.body.addView(from);
        s.body.addView(label("To"));
        List<String> targets = new ArrayList<>(transfer ? names : Collections.singletonList("External account  ·  added as a payee"));
        Spinner to = spinner(targets);
        if (transfer && targets.size() > 1) to.setSelection(1);
        s.body.addView(to);

        s.body.addView(bigButton("Review", true, v -> {
            double value;
            try { value = Double.parseDouble(amount.getText().toString()); } catch (NumberFormatException e) { value = 0; }
            if (value <= 0) { amount.setError("Enter an amount"); return; }
            if (transfer && from.getSelectedItemPosition() == to.getSelectedItemPosition()) { toast("Pick two different accounts"); return; }
            String fromName = cash.get(from.getSelectedItemPosition()).optString("name");
            String toName = transfer ? cash.get(to.getSelectedItemPosition()).optString("name") : "External account";
            String sum = money(value, "GBP");
            s.body.removeAllViews();
            TextView big = text(sum, 40, R.color.ink, Typeface.create("sans-serif-medium", Typeface.NORMAL));
            big.setPadding(0, dp(10), 0, 0);
            s.body.addView(big);
            s.body.addView(note(fromName + "  →  " + toName));
            TextView infoBox = text("Sandbox only, so no money moves. In production this would create a UK payment through Plaid "
                    + "Payment Initiation, and you'd approve it in your bank's app before it's sent.", 14, R.color.navy, Typeface.DEFAULT);
            infoBox.setBackgroundResource(R.drawable.notice);
            infoBox.setPadding(dp(16), dp(14), dp(16), dp(14));
            infoBox.setLineSpacing(0, 1.2f);
            LinearLayout.LayoutParams lp = matchWrap();
            lp.topMargin = dp(18);
            s.body.addView(infoBox, lp);
            s.body.addView(bigButton("Done", true, d -> s.dialog.dismiss()));
            event(kind + " drafted", sum + "  ·  " + fromName + " → " + toName + "  ·  not sent (sandbox)");
        }));
        s.dialog.show();
    }

    private static final class Sheet {
        BottomSheetDialog dialog;
        LinearLayout body;
    }

    private Sheet sheet(String title) {
        Sheet s = new Sheet();
        s.dialog = new BottomSheetDialog(this);
        LinearLayout root = vbox();
        root.setBackgroundResource(R.drawable.sheet);
        root.setPadding(dp(22), dp(10), dp(22), dp(28));

        View grab = new View(this);
        grab.setBackgroundResource(R.drawable.grabber);
        LinearLayout.LayoutParams gl = new LinearLayout.LayoutParams(dp(36), dp(4));
        gl.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(grab, gl);

        LinearLayout head = hbox();
        head.setPadding(0, dp(12), 0, dp(12));
        head.addView(new View(this), new LinearLayout.LayoutParams(dp(36), dp(36)));
        TextView t = text(title, 19, R.color.ink, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ImageView close = new ImageView(this);
        close.setImageResource(R.drawable.ic_close);
        close.setColorFilter(getColor(R.color.ink));
        close.setPadding(dp(6), dp(6), dp(6), dp(6));
        close.setBackgroundResource(attr(android.R.attr.selectableItemBackgroundBorderless));
        close.setContentDescription("Close");
        close.setOnClickListener(v -> s.dialog.dismiss());
        head.addView(close, new LinearLayout.LayoutParams(dp(36), dp(36)));
        root.addView(head, matchWrap());

        View line = new View(this);
        line.setBackgroundColor(getColor(R.color.line));
        root.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        s.body = vbox();
        s.body.setPadding(0, dp(14), 0, 0);
        root.addView(s.body, matchWrap());

        s.dialog.setContentView(root);
        s.dialog.setOnShowListener(d -> ((View) root.getParent()).setBackgroundColor(Color.TRANSPARENT));
        s.dialog.getBehavior().setState(BottomSheetBehavior.STATE_EXPANDED);
        s.dialog.getBehavior().setSkipCollapsed(true);
        return s;
    }

    /** A grey rounded row with the value large, its label underneath, and a copy icon. */
    private View field(String label, String shown, String copyValue) {
        LinearLayout row = hbox();
        row.setBackgroundResource(R.drawable.field);
        row.setPadding(dp(18), dp(14), dp(14), dp(14));
        LinearLayout col = vbox();
        col.addView(text(shown, 17, R.color.ink, Typeface.create("sans-serif-medium", Typeface.NORMAL)));
        col.addView(text(label, 13, R.color.dim, Typeface.DEFAULT));
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ImageView copy = new ImageView(this);
        copy.setImageResource(R.drawable.ic_copy);
        copy.setColorFilter(getColor(R.color.ink));
        copy.setContentDescription("Copy " + label);
        row.addView(copy, new LinearLayout.LayoutParams(dp(24), dp(24)));
        row.setOnClickListener(v -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(label, copyValue));
            if (Build.VERSION.SDK_INT < 33) toast(label + " copied");       // Android 13+ shows its own notice
        });
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(10);
        row.setLayoutParams(lp);
        return row;
    }

    private View bigButton(String label, boolean dark, View.OnClickListener click) {
        TextView b = text(label, 16, dark ? android.R.color.white : R.color.ink, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(dark ? R.drawable.btn_navy : R.drawable.chip_soft);
        b.setClickable(true);
        b.setFocusable(true);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54));
        lp.topMargin = dp(18);
        b.setLayoutParams(lp);
        return b;
    }

    private Spinner spinner(List<String> items) {
        Spinner sp = new Spinner(this);
        sp.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, items) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {      // chosen item: dark text on the light field
                TextView t = (TextView) super.getView(position, convertView, parent);
                t.setTextColor(getColor(R.color.ink));
                return t;
            }
        });
        sp.setBackgroundResource(R.drawable.field);
        sp.setPadding(dp(8), dp(6), dp(8), dp(6));
        sp.setLayoutParams(matchWrap());
        return sp;
    }

    private TextView label(String s) {
        TextView t = text(s, 13, R.color.dim, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(dp(4), dp(14), 0, dp(6));
        return t;
    }

    private TextView note(String s) {
        TextView t = text(s, 15, R.color.dim, Typeface.DEFAULT);
        t.setLineSpacing(0, 1.15f);
        t.setPadding(0, dp(2), 0, dp(4));
        return t;
    }

    // ---------- log export ----------

    /** Zips the Link events and every API call this phone made, then opens the share sheet. */
    private void exportLogs() {
        io.execute(() -> {
            try {
                File dir = new File(getCacheDir(), "logs");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
                File[] old = dir.listFiles();
                for (int i = 0; old != null && i < old.length; i++) old[i].delete();       // keep only the newest export
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", UK).format(new Date());
                File zip = new File(dir, "rizvi-finance-logs-" + stamp + ".zip");

                StringBuilder ev = new StringBuilder();
                int evs;
                synchronized (eventLog) {
                    evs = eventLog.size();
                    for (String[] e : eventLog) ev.append(e[0]).append("  ").append(e[1]).append("  ").append(e[2]).append('\n');
                }
                StringBuilder lines = new StringBuilder();
                String calls;
                int count;
                synchronized (apiLog) {
                    count = apiLog.length();
                    for (int i = 0; i < count; i++) {
                        JSONObject c = apiLog.getJSONObject(i);
                        lines.append(String.format(UK, "%s  %-34s %3d  %5d ms  request_id %s  %s%n", c.optString("time"), c.optString("call"),
                                c.optInt("status"), c.optLong("ms"), c.optString("request_id", "-"), c.optString("error_code")));
                    }
                    calls = apiLog.toString(1);
                }
                StringBuilder linked = new StringBuilder();
                for (Bank b : banks) linked.append("  ").append(b.name).append("  ").append(b.institutionId).append("  item_id ").append(b.itemId)
                        .append(b.broken ? "  ITEM_LOGIN_REQUIRED" : "").append('\n');
                String readme = "Rizvi Finance - Android log export\n"
                        + "Exported: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", UK).format(new Date()) + "\n"
                        + "App: com.rizvifinance.connect " + BuildConfig.VERSION_NAME + "\n"
                        + "Plaid Link Android SDK: " + Plaid.getVERSION_NAME() + "\n"
                        + "Device: " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + "\n"
                        + "Linked banks: " + banks.size() + "\n" + linked
                        + "Link events: " + evs + "   API calls: " + count + "\n\n"
                        + "link_events.txt  everything Plaid Link reported on this phone, oldest first\n"
                        + "api_calls.txt    one line per API call: time, endpoint, status, duration, request_id, error\n"
                        + "api_calls.json   the same calls with request bodies and full responses\n"
                        + "The Plaid secret and access_tokens never reach the phone, so they cannot be in here.\n";
                try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(zip))) {
                    put(z, "README.txt", readme);
                    put(z, "link_events.txt", ev.toString());
                    put(z, "api_calls.txt", lines.toString());
                    put(z, "api_calls.json", calls);
                }
                Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", zip);
                long kb = Math.max(1, zip.length() / 1024);
                ui(() -> {
                    event("Logs exported", zip.getName() + "  ·  " + kb + " KB");
                    Intent send = new Intent(Intent.ACTION_SEND)
                            .setType("application/zip")
                            .putExtra(Intent.EXTRA_STREAM, uri)
                            .putExtra(Intent.EXTRA_SUBJECT, "Rizvi Finance logs " + stamp)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    send.setClipData(ClipData.newRawUri(zip.getName(), uri));
                    share(send, "Export logs");
                });
            } catch (Exception e) {
                fail("Export failed: " + e.getMessage());
            }
        });
    }

    private void share(Intent send, String title) {
        awayOnPurpose = true;                              // the share sheet isn't "leaving the app"
        startActivity(Intent.createChooser(send, title));
    }

    private static void put(ZipOutputStream z, String name, String body) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(body.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }

    // ---------- events ----------

    /** Newest on top, with the time it happened. Also kept in full for the export. */
    private void event(String name, String detail) {
        String time = clock.format(new Date());
        Log.i(TAG, name + "  " + detail);
        synchronized (eventLog) { eventLog.add(new String[]{time, name, detail}); }
        if (events.getChildCount() > 0 && !(events.getChildAt(0) instanceof LinearLayout)) events.removeAllViews();
        LinearLayout row = hbox();
        row.setPadding(0, dp(8), 0, dp(8));
        boolean bad = name.contains("error") || detail.contains("ERROR") || detail.contains("_REQUIRED") || name.matches(".* [45]\\d\\d");
        View dot = new View(this);
        dot.setBackgroundResource(bad ? R.drawable.pill_bad : R.drawable.pill_ok);
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(dp(8), dp(8));
        dl.setMarginEnd(dp(12));
        row.addView(dot, dl);
        LinearLayout col = vbox();
        col.addView(text(name, 14, bad ? R.color.bad_fg : R.color.fg, Typeface.create("sans-serif-medium", Typeface.NORMAL)));
        col.addView(text(time + (detail.isEmpty() ? "" : "  " + detail), 12, R.color.fg_dim, Typeface.MONOSPACE));
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        events.addView(row, 0);
        if (current == ADVANCED) animateIn(row, 0);
        while (events.getChildCount() > EVENTS_SHOWN) events.removeViewAt(events.getChildCount() - 1);
        renderAdvanced();
    }

    private void fail(String message) {
        ui(() -> {
            connect.setEnabled(true);
            event("error", message == null ? "unknown" : message);
            if (!locked) toast(message == null ? "Something went wrong" : message);
        });
    }

    private static String describe(LinkEventMetadata m) {
        StringBuilder s = new StringBuilder();
        for (String part : new String[]{m.getInstitutionName(), m.getViewName() == null ? null : m.getViewName().getJsonValue(),
                m.getErrorCode(), m.getExitStatus()}) {
            if (part == null || part.isEmpty()) continue;
            if (s.length() > 0) s.append("  ");
            s.append(part);
        }
        return s.toString();
    }

    // ---------- server ----------

    /**
     * One call through gui.py, on the background thread, for one bank (or none, for link_token and exchange).
     * Returns Plaid's response on success. On failure it logs the error, marks that bank's login as needing repair
     * for ITEM_LOGIN_REQUIRED, and returns null.
     */
    private JSONObject call(String name, JSONObject body, Bank bank) {
        try {
            JSONObject b = body == null ? new JSONObject() : body;
            if (bank != null) put(b, "item_id", bank.itemId);
            JSONObject out = post(name, b);
            JSONObject r = out.getJSONObject("response");
            int st = out.getInt("status");
            String path = out.optString("call", name).replace("POST ", "");
            String rid = r.optString("request_id");
            String who = bank == null ? "" : bank.name + "  ·  ";
            if (st == 200) {
                ui(() -> event(path + "  " + st, who + (rid.isEmpty() ? "" : "request_id " + rid)));
                return r;
            }
            String code = r.optString("error_code");
            ui(() -> {
                event(path + "  " + st, who + code + (rid.isEmpty() ? "" : "  ·  request_id " + rid));
                if ("ITEM_LOGIN_REQUIRED".equals(code) && bank != null) markBroken(bank);
            });
        } catch (IOException e) {
            fail("Can't reach the server on the PC. Is gui.py running and adb reverse set up?");
        } catch (Exception e) {
            fail(e.getMessage());
        }
        return null;
    }

    /** POST to gui.py. It answers {call, sent, status, response, ms}, or {error} if no bank is linked yet. */
    private JSONObject post(String name, JSONObject body) throws Exception {
        long t0 = System.nanoTime();
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + name).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(60000);
        c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("X-Client", "android");
        c.setDoOutput(true);
        try (OutputStream o = c.getOutputStream()) {
            o.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        JSONObject out;
        try (InputStream in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            for (int n; (n = in.read(chunk)) > 0; ) buf.write(chunk, 0, n);
            out = new JSONObject(buf.toString("UTF-8"));
        } finally {
            c.disconnect();
        }
        if (out.has("error")) throw new IllegalStateException(out.getString("error"));
        if (!"status".equals(name)) record(out, (System.nanoTime() - t0) / 1_000_000);
        return out;
    }

    private void record(JSONObject out, long ms) {
        JSONObject r = out.optJSONObject("response");
        JSONObject entry = obj("time", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", UK).format(new Date()),
                "call", out.optString("call"), "status", out.optInt("status"), "ms", ms,
                "request_id", r == null ? "" : r.optString("request_id"),
                "error_code", r == null || r.isNull("error_code") ? "" : r.optString("error_code"),
                "sent", out.opt("sent"), "response", r);
        synchronized (apiLog) { apiLog.put(entry); }
    }

    // ---------- small helpers ----------

    /** Round glass button with its label underneath, like the four on Home. */
    private View roundAction(int iconRes, String label, View.OnClickListener click) {
        LinearLayout t = vbox();
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView i = new ImageView(this);
        i.setImageResource(iconRes);
        i.setColorFilter(Color.WHITE);
        i.setBackgroundResource(R.drawable.round_glass);
        i.setPadding(dp(18), dp(18), dp(18), dp(18));
        i.setContentDescription(label);
        i.setOnClickListener(v -> { if (connected() || "More".equals(label)) click.onClick(v); else toast("Connect a bank first"); });
        t.addView(i, new LinearLayout.LayoutParams(dp(64), dp(64)));
        TextView l = text(label, 15, R.color.fg, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        l.setGravity(Gravity.CENTER);
        l.setPadding(0, dp(9), 0, 0);
        t.addView(l);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return t;
    }

    private ImageView icon(int res) {
        ImageView i = new ImageView(this);
        i.setImageResource(res);
        i.setColorFilter(Color.WHITE);
        i.setBackgroundResource(R.drawable.round_glass);
        i.setPadding(dp(11), dp(11), dp(11), dp(11));
        i.setLayoutParams(new LinearLayout.LayoutParams(dp(46), dp(46)));
        return i;
    }

    private android.graphics.drawable.Drawable tinted(int res, int sizeDp) {
        android.graphics.drawable.Drawable d = ContextCompat.getDrawable(this, res).mutate();
        d.setTint(Color.WHITE);
        d.setBounds(0, 0, dp(sizeDp), dp(sizeDp));
        return d;
    }

    private static int iconFor(JSONObject a) {
        switch (a.optString("type")) {
            case "credit": return R.drawable.ic_card;
            case "loan": return R.drawable.ic_home;
            case "investment": return R.drawable.ic_trend;
            default: return R.drawable.ic_bank;
        }
    }

    /** First current account across the linked banks, else the first cash account. */
    private JSONObject defaultAccount() {
        JSONObject first = null;
        for (JSONObject a : allAccounts()) {
            if (!isCash(a)) continue;
            if ("checking".equals(a.optString("subtype"))) return a;
            if (first == null) first = a;
        }
        return first;
    }

    private void countUp(double to, String code) {
        ValueAnimator va = ValueAnimator.ofFloat((float) shownTotal, (float) to);
        va.setDuration(900);
        va.setInterpolator(new DecelerateInterpolator());
        va.addUpdateListener(an -> balance.setText(money((float) an.getAnimatedValue(), code)));
        va.start();
        shownTotal = to;
    }

    private void animateIn(View v, int i) {
        v.setAlpha(0);
        v.setTranslationY(dp(14));
        v.animate().alpha(1).translationY(0).setStartDelay(i * 45L).setDuration(380).setInterpolator(new DecelerateInterpolator()).start();
    }

    private void hideKeyboard() {
        View f = getCurrentFocus();
        if (f != null) ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(f.getWindowToken(), 0);
    }

    private static boolean isCash(JSONObject a) { return a != null && "depository".equals(a.optString("type")); }

    private static String merchant(JSONObject t) { return t.isNull("merchant_name") ? t.optString("name") : t.optString("merchant_name"); }

    private static String txCurrency(JSONObject t) { return t.isNull("iso_currency_code") ? "GBP" : t.optString("iso_currency_code"); }

    private static String currency(JSONObject a) {
        JSONObject b = a.optJSONObject("balances");
        return b == null || b.isNull("iso_currency_code") ? "GBP" : b.optString("iso_currency_code");
    }

    private static String money(double v, String code) {
        NumberFormat f = NumberFormat.getCurrencyInstance(UK);
        try { f.setCurrency(Currency.getInstance(code)); } catch (Exception ignored) { /* unknown code: keep £ */ }
        return f.format(v);
    }

    private static String category(JSONObject t) {
        JSONObject c = t.optJSONObject("personal_finance_category");
        return c == null ? "Other" : nice(c.optString("primary"));
    }

    private static String nice(String s) {
        if (s == null || s.isEmpty() || "null".equals(s)) return "";
        String low = s.toLowerCase(UK).replace('_', ' ');
        return Character.toUpperCase(low.charAt(0)) + low.substring(1);
    }

    private static String sortCode(String s) { return s.replaceAll("(\\d\\d)(?=\\d)", "$1-"); }

    private static String spaced(String iban) { return iban.replaceAll("(.{4})(?=.)", "$1 "); }

    private static String initials(String name) {
        String[] p = name.trim().split("\\s+");
        return (p[0].substring(0, 1) + (p.length > 1 ? p[p.length - 1].substring(0, 1) : "")).toUpperCase(UK);
    }

    private static String shortDate(String iso) {
        try {
            return new SimpleDateFormat("d MMM", UK).format(new SimpleDateFormat("yyyy-MM-dd", UK).parse(iso));
        } catch (Exception e) {
            return iso;
        }
    }

    /** JSONObject from key, value pairs; JSON's checked exception can't happen for these values. */
    private static JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        for (int i = 0; i < kv.length; i += 2) put(o, (String) kv[i], kv[i + 1]);
        return o;
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private TextView text(String value, int sp, int color, Typeface face) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(getColor(color));
        t.setTypeface(face);
        return t;
    }

    private TextView empty(String s) { return text(s, 14, R.color.fg_dim, Typeface.DEFAULT); }

    private LinearLayout hbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private LinearLayout vbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int attr(int id) {
        TypedValue v = new TypedValue();
        getTheme().resolveAttribute(id, v, true);
        return v.resourceId;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private void ui(Runnable r) { runOnUiThread(r); }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
