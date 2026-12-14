package com.fallahibagaskara.museswitcher

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContentValues
import android.app.ActivityManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single-activity app: dashboard, account WebViews, account management,
 * cookie tutorial, group chats. Screens are built programmatically (Ui.kt)
 * and swapped into one container; group-chat WebViews live in a layer
 * behind the UI while a round runs, attached at real size so Chromium
 * does not throttle them.
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var ui: Ui
    private lateinit var store: AppStore
    private lateinit var webViews: WebViewManager
    private lateinit var engine: GroupEngine
    private lateinit var proxyManager: ProxyManager
    private var proxyTestResult: String? = null

    private lateinit var webLayer: FrameLayout
    private lateinit var uiLayer: FrameLayout

    private sealed class Screen {
        object Dashboard : Screen()
        object AddAccount : Screen()
        object Manage : Screen()
        object Proxy : Screen()
        object Tutorial : Screen()
        object Groups : Screen()
        object Pantau : Screen()
        object Sesi : Screen()
        object Lainnya : Screen()
        data class Account(val id: String) : Screen()
        data class Thread(val groupId: String) : Screen()
        data class GroupSettings(val groupId: String?) : Screen() // null = new
    }

    private var screen: Screen = Screen.Dashboard
    private var manageSelected = mutableSetOf<String>()
    // Thread screen pieces kept across streaming updates, so the composer
    // draft and scroll position are never rebuilt under the user.
    private var threadMessages: LinearLayout? = null
    private var threadScroll: ScrollView? = null
    private var threadComposer: EditText? = null
    private var threadChips: LinearLayout? = null
    private var threadActions: LinearLayout? = null
    private var threadAttachRow: LinearLayout? = null
    /** File picked for the next group message (bytes in memory only). */
    private var pendingAttachment: GroupAttachment? = null
    private val chipTargets = mutableSetOf<String>()
    private var chipAuto = false
    private var chipGroupId: String? = null

    private var pendingExport: String? = null
    private var webFileCallback: ValueCallback<Array<Uri>>? = null
    // Login popup overlay (window.open / target=_blank, BUG 2): the layer and
    // the one popup currently shown in it, if any.
    private var popupLayer: FrameLayout? = null
    private var activePopupAccountId: String? = null
    private var activePopupView: WebView? = null
    // Anti-phishing host labels (auth-flow containment keeps unknown IdP
    // hosts in-app, so the current host is always on screen): one in the
    // popup bar, one under the account bar. Host only, never a full URL.
    private var popupHostLabel: TextView? = null
    private var accountHostLabel: TextView? = null
    private var accountHostAccountId: String? = null

    companion object {
        private const val REQ_IMPORT_FILE = 41
        private const val REQ_EXPORT_FILE = 42
        private const val REQ_WEB_FILE = 43
        private const val REQ_ATTACH_FILE = 44
        private const val REQ_AVATAR_FILE = 45
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        store = AppStore(this)
        // Apply the built-in proxy before any account page can load. If it
        // is switched on but cannot be applied, account pages stay blocked
        // (fail-closed) instead of leaking the real IP.
        proxyManager = ProxyManager(this)
        proxyManager.apply { ok, message ->
            if (!ok) alert("Proxy belum aktif", message)
        }

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            setContentView(blockingScreen())
            return
        }
        // Finish last process's account deletions BEFORE touching any
        // profile: deleteProfile is only clean for untouched profiles.
        val pending = store.pendingProfileDeletions()
        if (pending.isNotEmpty()) {
            val remaining = mutableListOf<String>()
            for (id in pending) {
                try {
                    ProfileStore.getInstance().deleteProfile(id)
                } catch (e: IllegalStateException) {
                    remaining.add(id) // try again next startup
                } catch (e: Exception) { /* gone or unknown: drop it */ }
            }
            store.setPendingProfileDeletions(remaining)
        }

        webViews = WebViewManager(this, store, Scripts(this), scope)
        webViews.quota = QuotaService(store, scope) { refreshSoft() }
        engine = GroupEngine(store, webViews, scope) { refreshSoft() }
        engine.onMountChanged = { syncWebLayer() }
        webViews.protectedIds = {
            val ids = mutableSetOf<String>()
            (screen as? Screen.Account)?.let { ids.add(it.id) }
            store.accounts.forEach { acc ->
                val v = webViews.existing(acc.id)
                if (v != null && engine.mountedWebViews.any { it === v }) ids.add(acc.id)
            }
            ids
        }
        webViews.onRendererGone = { id ->
            if ((screen as? Screen.Account)?.id == id) {
                toast("That account's page was reclaimed by Android. Reopening it…")
                show(Screen.Account(id))
            }
        }
        webViews.onIncomingMessage = { id ->
            runOnUiThread {
                val foreground = (screen as? Screen.Account)?.id == id
                if (!foreground && !engine.isRunning) {
                    store.account(id)?.let {
                        it.unreadCount += 1
                        store.saveAccounts()
                        if (screen == Screen.Dashboard) show(Screen.Dashboard)
                    }
                }
            }
        }
        webViews.fileChooserHandler = { callback, params -> openWebFileChooser(callback, params) }
        webViews.downloadHandler = { view, url, _, disposition, mime, length ->
            handleDownload(view, url, disposition, mime, length)
        }
        webViews.onPopupOpened = { accountId, popup -> showPopup(accountId, popup) }
        webViews.onPopupClosed = { accountId, popup -> hidePopup(accountId, popup) }
        webViews.onHostChanged = { accountId, view, host ->
            if (view === activePopupView) {
                popupHostLabel?.text = host?.let { "Sign in \u00b7 $it" } ?: "Sign in"
            } else if (accountId == accountHostAccountId) {
                accountHostLabel?.text = host ?: ""
            }
        }

        webLayer = FrameLayout(this)
        uiLayer = FrameLayout(this)
        popupLayer = FrameLayout(this).apply { visibility = View.GONE }
        val root = FrameLayout(this)
        root.setBackgroundColor(ui.bg)
        root.addView(webLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        root.addView(uiLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        root.addView(popupLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        setContentView(root)
        show(Screen.Dashboard)
    }

    override fun onDestroy() {
        if (::proxyManager.isInitialized) proxyManager.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // A login popup closes first; only then does Back mean "leave the page".
        val popupId = activePopupAccountId
        if (popupId != null) { webViews.closePopup(popupId); return }
        when (val s = screen) {
            Screen.Dashboard -> super.onBackPressed()
            is Screen.Account -> {
                val view = webViews.existing(s.id)
                if (view != null && view.canGoBack()) view.goBack() else show(Screen.Dashboard)
            }
            is Screen.Thread -> show(Screen.Groups)
            is Screen.GroupSettings ->
                if (s.groupId != null) show(Screen.Thread(s.groupId)) else show(Screen.Groups)
            Screen.Tutorial -> show(Screen.AddAccount)
            Screen.Proxy -> show(Screen.Dashboard)
            Screen.Pantau, Screen.Sesi -> show(Screen.Lainnya)
            Screen.Lainnya -> show(Screen.Dashboard)
            else -> show(Screen.Dashboard)
        }
    }

    // ---- Blocking screen: no multi-profile, no app (never cookie-swap) ----

    private fun blockingScreen(): View {
        val pkg = WebViewCompat.getCurrentWebViewPackage(this)
        val version = pkg?.versionName ?: "unknown"
        val name = pkg?.packageName ?: "unknown"
        return ui.page(
            ui.spacer(48),
            ui.title("WebView update needed"),
            ui.spacer(14),
            ui.label(
                "Muse Switcher keeps every account in its own isolated browser " +
                    "profile, which needs the Multi-Profile API in a current " +
                    "Android System WebView. This device's WebView does not " +
                    "support it, and the app will not fall back to swapping " +
                    "cookies — that is exactly how logins get mixed up."
            ),
            ui.spacer(14),
            ui.cardView(ui.column(
                ui.mutedLabel("Current WebView package"),
                ui.label(name, 15f, ui.text, true),
                ui.spacer(6),
                ui.mutedLabel("Version"),
                ui.label(version, 15f, ui.text, true)
            )),
            ui.spacer(18),
            ui.button("Update Android System WebView", primary = true) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW,
                        Uri.parse("market://details?id=com.google.android.webview")))
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.webview")))
                    } catch (e2: Exception) { toast("No store or browser found on this device.") }
                }
            },
            ui.spacer(12),
            ui.mutedLabel(
                "On some phones WebView comes from Chrome instead — update Chrome " +
                    "if the store says WebView is already current. Emulators need a " +
                    "recent Google APIs / Play system image; old images ship an old " +
                    "WebView. Then reopen Muse Switcher."
            )
        )
    }

    // ---- Screen plumbing ----

    private fun show(s: Screen) {
        screen = s
        threadMessages = null; threadScroll = null; threadComposer = null
        threadChips = null; threadActions = null; threadAttachRow = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        uiLayer.removeAllViews()
        val view = when (s) {
            Screen.Dashboard -> dashboardScreen()
            Screen.AddAccount -> addAccountScreen()
            Screen.Manage -> manageScreen()
            Screen.Proxy -> proxyScreen()
            Screen.Tutorial -> tutorialScreen()
            Screen.Groups -> groupsScreen()
            Screen.Pantau -> pantauScreen()
            Screen.Sesi -> sesiScreen()
            Screen.Lainnya -> lainnyaScreen()
            is Screen.Account -> accountScreen(s.id)
            is Screen.Thread -> threadScreen(s.groupId)
            is Screen.GroupSettings -> groupSettingsScreen(s.groupId)
        }
        uiLayer.addView(view, FrameLayout.LayoutParams(ui.match, ui.match))
        syncWebLayer()
    }

    /** Streaming/quota updates: patch the thread in place, redraw simple screens. */
    private fun refreshSoft() {
        when (val s = screen) {
            is Screen.Thread -> updateThread(s.groupId)
            Screen.Dashboard -> if (!engine.isRunning) show(Screen.Dashboard)
            Screen.Pantau -> show(Screen.Pantau)
            else -> { }
        }
        if (engine.isRunning) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun syncWebLayer() {
        // Group waves stay attached behind the UI; the account on screen
        // owns its WebView in the UI layer instead.
        val onScreen = (screen as? Screen.Account)?.let { webViews.existing(it.id) }
        val wanted = engine.mountedWebViews.filter { it !== onScreen }
        val current = (0 until webLayer.childCount).map { webLayer.getChildAt(it) }
        for (child in current) if (wanted.none { it === child }) webLayer.removeView(child)
        for (view in wanted) {
            if (view.parent !== webLayer) {
                (view.parent as? ViewGroup)?.removeView(view)
                webLayer.addView(view, FrameLayout.LayoutParams(ui.match, ui.match))
            }
            view.visibility = View.VISIBLE
        }
    }

    // ---- Login popup (window.open / target=_blank), same-profile ----

    private fun showPopup(accountId: String, popup: WebView) {
        val layer = popupLayer ?: return
        // One popup visible at a time; a replaced popup is destroyed by the
        // manager, which calls hidePopup first, so detach anything stale.
        layer.removeAllViews()
        activePopupAccountId = accountId
        activePopupView = popup
        (popup.parent as? ViewGroup)?.removeView(popup)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card)
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        val hostLabel = ui.label("Sign in", 16f, ui.text, true)
        popupHostLabel = hostLabel
        bar.addView(hostLabel, ui.lp(0, weight = 1f))
        bar.addView(ui.button("Close") { webViews.closePopup(accountId) }, ui.lp(ui.wrap))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
        }
        col.addView(bar, LinearLayout.LayoutParams(ui.match, ui.wrap))
        col.addView(popup, LinearLayout.LayoutParams(ui.match, 0, 1f))
        layer.addView(col, FrameLayout.LayoutParams(ui.match, ui.match))
        layer.visibility = View.VISIBLE
    }

    private fun hidePopup(accountId: String, popup: WebView) {
        if (activePopupView !== popup) return
        activePopupAccountId = null
        activePopupView = null
        popupHostLabel = null
        popupLayer?.removeAllViews()
        popupLayer?.visibility = View.GONE
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun alert(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton("OK", null).show()
    }

    private fun confirm(title: String, message: String, action: String, onYes: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(action) { _, _ -> onYes() }
            .show()
    }

    private fun header(title: String, back: (() -> Unit)? = null): View {
        val row = ui.row()
        if (back != null) {
            row.addView(ui.button("‹ Back") { back() }, ui.lp(ui.wrap, end = 10))
        }
        row.addView(ui.title(title, 21f), ui.lp(0, weight = 1f))
        return row
    }

    /**
     * Theme H magenta header band: title, subtitle, a translucent
     * status pill and a white "+" circle, like the reference app.
     */
    private fun magentaHeader(
        title: String, subtitle: String, pill: String, onPlus: (() -> Unit)?
    ): View {
        val band = ui.column()
        band.background = ui.magentaBand()
        band.setPadding(ui.dp(20), ui.dp(22), ui.dp(20), ui.dp(24))
        band.addView(ui.whiteLabel(title, 26f, bold = true))
        band.addView(ui.spacer(2))
        band.addView(ui.whiteLabel(subtitle, 15f, alpha = 230))
        band.addView(ui.spacer(16))
        val row = ui.row()
        row.addView(ui.bandPill(pill), ui.lp(0, weight = 1f, end = 12))
        if (onPlus != null) row.addView(ui.whiteCircleButton("+", 48, onPlus))
        band.addView(row)
        return band
    }

    /** Bottom navigation: Akun · Muse Talk · + · Proxy · Lainnya. */
    private fun bottomNav(active: String): View {
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(10))
            elevation = ui.dp(6).toFloat()
        }
        fun item(glyph: String, label: String, onClick: () -> Unit) {
            val col = ui.column()
            col.gravity = Gravity.CENTER_HORIZONTAL
            val color = if (label == active) ui.accent else Color.parseColor("#9696A0")
            val g = ui.label(glyph, 20f, color, true); g.gravity = Gravity.CENTER
            val l = ui.label(label, 11f, color, label == active); l.gravity = Gravity.CENTER
            col.addView(g); col.addView(l)
            col.isClickable = true; col.setOnClickListener { onClick() }
            nav.addView(col, ui.lp(0, weight = 1f))
        }
        item("⌂", "Akun") { show(Screen.Dashboard) }
        item("💬", "Muse Talk") { show(Screen.Groups) }
        val plusWrap = ui.column()
        plusWrap.gravity = Gravity.CENTER_HORIZONTAL
        val plus = ui.label("+", 26f, Color.WHITE, true)
        plus.gravity = Gravity.CENTER
        plus.background = ui.gradientRounded(28)
        plus.layoutParams = LinearLayout.LayoutParams(ui.dp(64), ui.dp(48))
        plus.isClickable = true
        plus.setOnClickListener { show(Screen.AddAccount) }
        plusWrap.addView(plus)
        nav.addView(plusWrap, ui.lp(0, weight = 1f))
        item("◎", "Proxy") { show(Screen.Proxy) }
        item("☰", "Lainnya") { show(Screen.Lainnya) }
        return nav
    }

    /** Wrap a scrolling page with the bottom navigation pinned under it. */
    private fun withBottomNav(page: View, active: String): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(ui.bg)
        }
        col.addView(page, LinearLayout.LayoutParams(ui.match, 0, 1f))
        col.addView(bottomNav(active), LinearLayout.LayoutParams(ui.match, ui.wrap))
        return col
    }

    // ---- Dashboard ----

    private fun quotaRows(acc: MuseAccount): View {
        val snap = store.quota[acc.id]
        val col = ui.column()
        if (snap == null) {
            // iOS quotaSection, unchecked: tinted box, "Open to check quota · last opened …".
            val box = ui.row()
            box.background = ui.rounded(ui.line, 12)
            box.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
            box.addView(ui.mutedLabel("◉", 15f))
            val text = if (webViews.quota.isRefreshing(acc.id)) "Checking quota…"
            else "Open to check quota" + (acc.lastOpenedAt?.let { " · last opened " + ui.relativeTime(it) } ?: "")
            box.addView(ui.mutedLabel(text, 15f), ui.lp(0, weight = 1f, start = 8))
            col.addView(box)
            return col
        }
        // One QuotaMeter per row, like iOS Theme.QuotaMeter: label + "% left"
        // on top, the bar under it, then value + subtext as a caption.
        fun addRow(label: String?, value: String?, sub: String?, remaining: Int?) {
            if (label == null && value == null) return
            val r = ui.row()
            r.addView(ui.label(label ?: "Quota", 15f, ui.text, true), ui.lp(0, weight = 1f))
            if (remaining != null) {
                r.addView(ui.label("$remaining% left", 15f, ui.quotaColor(remaining), true))
            } else if (!value.isNullOrEmpty()) {
                r.addView(ui.label(value, 15f, ui.text, true))
            }
            col.addView(r)
            if (remaining != null) {
                col.addView(ui.spacer(6)); col.addView(ui.quotaBar(remaining))
            }
            val detail = listOfNotNull(
                if (remaining != null) value?.takeIf { it.isNotBlank() } else null,
                sub?.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            if (detail.isNotEmpty()) {
                col.addView(ui.spacer(6)); col.addView(ui.mutedLabel(detail, 12f))
            }
            col.addView(ui.spacer(12))
        }
        addRow(snap.planLabel, snap.planValue, snap.planSubtext, snap.planRemainingPercent)
        addRow(snap.extraLabel, snap.extraValue, snap.extraSubtext, snap.extraRemainingPercent)
        col.addView(ui.mutedLabel(
            "◷ " + (if (webViews.quota.isRefreshing(acc.id)) "Refreshing… · " else "") +
                "Checked " + ui.relativeTime(snap.checkedAt), 12f
        ))
        return col
    }

    private fun dashboardScreen(): View {
        // Theme H: magenta header band, white body, bottom navigation.
        val root = ui.column()
        root.addView(magentaHeader(
            "Multix", "Semua akun Muse bro, satu tempat",
            if (proxyManager.settings.enabled) "◎  Proxy aktif" else "◎  Proxy mati"
        ) { show(Screen.AddAccount) })
        val col = ui.column()
        col.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(24))
        root.addView(col)

        if (store.accounts.isEmpty()) {
            // iOS emptyState.
            val empty = ui.column()
            empty.gravity = Gravity.CENTER_HORIZONTAL
            empty.addView(ui.gradientTile("👥", 84, 34f, 42))
            empty.addView(ui.spacer(16))
            empty.addView(ui.label("No accounts yet", 20f, ui.text, true))
            empty.addView(ui.spacer(6))
            val desc = ui.mutedLabel(
                "Add your first Muse account and switch between accounts without logging in again. " +
                    "Each one keeps its own isolated session, with the real desktop muse.ai.", 15f)
            desc.gravity = Gravity.CENTER
            empty.addView(desc)
            empty.addView(ui.spacer(16))
            empty.addView(ui.button("+ Add account", primary = true) { show(Screen.AddAccount) }, ui.lp(ui.match))
            empty.addView(ui.spacer(8))
            empty.addView(ui.textButton("Import a backup instead") { pickImportFile() })
            col.addView(ui.cardView(empty))
            col.addView(ui.spacer(24))
        } else {
            // ---- Summary card (iOS DashboardView.summaryCard) ----
            val n = store.accounts.size
            val heroInner = ui.column()
            val headRow = ui.row()
            val headCol = ui.column()
            headCol.addView(ui.whiteLabel("Status akun", 13f, alpha = 230, bold = true))
            headCol.addView(ui.spacer(4))
            headCol.addView(ui.whiteLabel(if (n == 1) "1 account" else "$n accounts", 24f, bold = true))
            headCol.addView(ui.spacer(2))
            val loggedIn = store.accounts.count { it.cookies.isNotEmpty() }
            val checked = store.accounts.count { store.quota[it.id] != null }
            headCol.addView(ui.whiteLabel("$loggedIn logged in · $checked quota checked", 15f, alpha = 217))
            headRow.addView(headCol, ui.lp(0, weight = 1f))
            if (webViews.liveIds().isNotEmpty()) {
                val refreshing = store.accounts.any { webViews.quota.isRefreshing(it.id) }
                val pill = ui.ghostPillButton(if (refreshing) "↻ Refreshing…" else "↻ Quota") { refreshLiveQuota() }
                if (refreshing) { pill.isEnabled = false; pill.alpha = 0.6f }
                headRow.addView(pill)
            }
            heroInner.addView(headRow)
            heroInner.addView(ui.spacer(14))
            heroInner.addView(ui.dividerWhite())
            heroInner.addView(ui.spacer(14))
            val best = store.accounts.mapNotNull { acc ->
                store.quota[acc.id]?.planRemainingPercent?.let { acc to it }
            }.maxByOrNull { it.second }
            if (best != null) {
                val r = ui.row()
                r.addView(ui.ghostCircle("⚡", 36, 16f))
                val bestCol = ui.column()
                bestCol.addView(ui.whiteLabel("Most quota left", 12f, alpha = 217, bold = true))
                bestCol.addView(ui.spacer(1))
                bestCol.addView(ui.whiteLabel("${best.first.name} — ${best.second}% left", 17f, bold = true))
                r.addView(bestCol, ui.lp(0, weight = 1f, start = 12))
                r.addView(ui.whitePillButton("Open") { show(Screen.Account(best.first.id)) })
                heroInner.addView(r)
            } else {
                val r = ui.row()
                r.addView(ui.whiteLabel("◉", 15f, alpha = 230))
                r.addView(ui.whiteLabel(
                    "Open an account and its quota will show up here.", 15f, alpha = 230),
                    ui.lp(0, weight = 1f, start = 8))
                heroInner.addView(r)
            }
            col.addView(ui.heroCard(heroInner))
            col.addView(ui.spacer(24))

            // ---- Group Chats card (iOS DashboardView.groupChatsCard) ----
            val gcInner = ui.row()
            gcInner.addView(ui.gradientTile("👥", 52, 22f))
            val gcCol = ui.column()
            gcCol.addView(ui.label("Muse Talk", 17f, ui.text, true))
            gcCol.addView(ui.spacer(2))
            gcCol.addView(ui.mutedLabel("Chat bareng tim AI kamu, pakai @mention, peran, review, dan relay. Isi grup bebas, tidak dibatasi.", 15f))
            gcInner.addView(gcCol, ui.lp(0, weight = 1f, start = 14))
            gcInner.addView(ui.label("›", 22f, ui.accent))
            col.addView(ui.cardView(gcInner) { show(Screen.Groups) })
            col.addView(ui.spacer(24))

            // ---- Accounts header (iOS DashboardView.accountsSection) ----
            val accHead = ui.row()
            accHead.addView(ui.monoLabel("// ACCOUNTS", 14f))
            accHead.addView(ui.countPill("$n"), ui.lp(ui.wrap, start = 8))
            // Height must be an explicit 0, never WRAP_CONTENT: spacer() is a
            // plain View, and a plain View measured AT_MOST takes the whole
            // spec size (View.getDefaultSize), so lp(0, weight = 1f) — whose
            // height defaults to WRAP_CONTENT — inflated this row to all the
            // height left in the viewport whenever the dashboard content was
            // shorter than the screen (fillViewport remeasure), pushing the
            // account cards below the fold with no scroll range. With two
            // accounts the content exceeded the viewport, no remeasure
            // happened, and the cards appeared — the reported bug.
            accHead.addView(ui.spacer(0), ui.lp(0, 0, weight = 1f))
            accHead.addView(ui.textButton(if (deckMode()) "Grid" else "Kartu") {
                setDeckMode(!deckMode()); show(Screen.Dashboard)
            })
            accHead.addView(ui.textButton("Manage") { manageSelected.clear(); show(Screen.Manage) })
            col.addView(accHead)
            col.addView(ui.spacer(12))

            if (deckMode() && store.accounts.isNotEmpty()) {
                col.addView(deckView())
                col.addView(ui.spacer(10))
            } else {
            // Slot grid (Multix): tap a slot for its detail panel.
            val slots = store.accounts + listOf<MuseAccount?>(null)
            var i = 0
            while (i < slots.size) {
                val gridRow = ui.row()
                for (j in 0 until 3) {
                    val acc = slots.getOrNull(i + j)
                    if (i + j >= slots.size) {
                        gridRow.addView(ui.spacer(0), ui.lp(0, weight = 1f, end = if (j < 2) 10 else 0))
                        continue
                    }
                    val slot = ui.column()
                    slot.gravity = Gravity.CENTER_HORIZONTAL
                    slot.setPadding(ui.dp(8), ui.dp(16), ui.dp(8), ui.dp(14))
                    if (acc == null) {
                        slot.background = ui.rounded(Color.parseColor("#FFF0F7"), 24, ui.accent)
                        val plus = ui.label("+", 34f, ui.accent, true); plus.gravity = Gravity.CENTER
                        slot.addView(plus)
                        val t = ui.label("Tambah", 15f, ui.text, true); t.gravity = Gravity.CENTER
                        slot.addView(t)
                        val sub = ui.mutedLabel("Ketuk untuk tambah", 11f); sub.gravity = Gravity.CENTER
                        slot.addView(sub)
                        slot.isClickable = true
                        slot.setOnClickListener { show(Screen.AddAccount) }
                    } else {
                        val active = webViews.liveIds().contains(acc.id)
                        slot.background = ui.rounded(Color.WHITE, 24,
                            if (active) ui.accent else ui.line)
                        if (active) {
                            val badge = ui.label("DIPANTAU", 10f, Color.WHITE, true)
                            badge.gravity = Gravity.CENTER
                            badge.background = ui.rounded(ui.accent, 12)
                            badge.setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2))
                            slot.addView(badge, ui.lp(ui.wrap))
                            slot.addView(ui.spacer(6))
                        }
                        val themeStrip = ui.spacer(0)
                        themeStrip.background = ui.cardThemeDrawable(acc.cardTheme, 4)
                        slot.addView(themeStrip, LinearLayout.LayoutParams(ui.match, ui.dp(8)))
                        slot.addView(ui.spacer(10))
                        slot.addView(ui.avatarView(acc.name, acc.colorHex, acc.avatarFile, 56))
                        if (acc.unreadCount > 0) {
                            slot.addView(ui.spacer(6))
                            val badge = ui.label("● ${acc.unreadCount} pesan baru", 11f, Color.WHITE, true)
                            badge.gravity = Gravity.CENTER
                            badge.background = ui.rounded(Color.parseColor("#DC2626"), 12)
                            badge.setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2))
                            slot.addView(badge, ui.lp(ui.wrap))
                        }
                        slot.addView(ui.spacer(8))
                        val nm = ui.label(acc.name, 15f, ui.text, true); nm.gravity = Gravity.CENTER
                        slot.addView(nm)
                        val st = ui.mutedLabel(
                            when {
                                active -> "Aktif sekarang"
                                acc.cookies.isNotEmpty() -> "Terlogin"
                                else -> "Belum login"
                            }, 12f)
                        st.gravity = Gravity.CENTER
                        slot.addView(st)
                        val snap = store.quota[acc.id]
                        if (snap?.planUsedPercent != null) {
                            slot.addView(ui.spacer(6))
                            val q = ui.mutedLabel("Gratis terpakai ${snap.planUsedPercent}%", 11f)
                            q.gravity = Gravity.CENTER
                            slot.addView(q)
                        }
                        slot.isClickable = true
                        slot.setOnClickListener { accountDetail(acc) }
                    }
                    gridRow.addView(slot, ui.lp(0, weight = 1f, end = if (j < 2) 10 else 0))
                }
                col.addView(gridRow)
                col.addView(ui.spacer(10))
                i += 3
            }
            }
            col.addView(ui.spacer(18))
            // Menu circles, theme H reference style.
            val menuRow = ui.row()
            fun menuItem(glyph: String, label: String, onClick: () -> Unit) {
                val item = ui.column()
                item.gravity = Gravity.CENTER_HORIZONTAL
                item.addView(ui.gradientTile(glyph, 56, 24f))
                item.addView(ui.spacer(6))
                val l = ui.label(label, 13f, ui.text, true); l.gravity = Gravity.CENTER
                item.addView(l)
                item.isClickable = true; item.setOnClickListener { onClick() }
                menuRow.addView(item, ui.lp(0, weight = 1f))
            }
            menuItem("∿", "Pantau") { show(Screen.Pantau) }
            menuItem("▦", "Sesi") { show(Screen.Sesi) }
            menuItem("💬", "Muse Talk") { show(Screen.Groups) }
            menuItem("⇪", "Backup") { backupMenu() }
            col.addView(menuRow)
        }

        // ---- Built-in proxy ----
        col.addView(ui.spacer(12))
        col.addView(ui.monoLabel("// PROXY WILAYAH", 14f))
        col.addView(ui.spacer(12))
        val pxInner = ui.row()
        pxInner.addView(ui.colorTile("◎", "#ED005A", 44, 20f, 9))
        val pxCol = ui.column()
        pxCol.addView(ui.label(
            if (proxyManager.settings.enabled) "Proxy aktif" else "Proxy mati", 15f, ui.text, true))
        pxCol.addView(ui.mutedLabel(proxyManager.statusText, 12f))
        pxInner.addView(pxCol, ui.lp(0, weight = 1f, start = 12))
        pxInner.addView(ui.label("›", 22f, ui.accent))
        col.addView(ui.cardView(pxInner) { show(Screen.Proxy) })
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel(
            "Login Muse lewat IP negara lain (mis. Singapore/Jepang) pakai proxy milikmu sendiri, " +
                "tanpa aplikasi VPN terpisah. Ketuk untuk mengatur dan tes IP.", 12f))

        // ---- Backup (iOS DashboardView.backupSection; Android's dialog covers export + import) ----
        col.addView(ui.spacer(12))
        col.addView(ui.monoLabel("// BACKUP", 14f))
        col.addView(ui.spacer(12))
        val bkInner = ui.row()
        bkInner.addView(ui.colorTile("⇪", "#FF2E88", 44, 20f, 9))
        val bkCol = ui.column()
        bkCol.addView(ui.label("Export / Import backup", 15f, ui.text, true))
        bkCol.addView(ui.mutedLabel("Plain cookies backup (JSON)", 12f))
        bkInner.addView(bkCol, ui.lp(0, weight = 1f, start = 12))
        bkInner.addView(ui.label("›", 22f, ui.accent))
        col.addView(ui.cardView(bkInner) { backupMenu() })
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel(
            "The backup file is unprotected — treat it like a password. It uses the same format as the Mac app, " +
                "so you can move accounts between devices.", 12f))

        col.addView(ui.spacer(12))
        col.addView(ui.mutedLabel("Multix 2.0.0", 11f))
        return withBottomNav(ui.scroll(root), "Akun")
    }

    private fun refreshLiveQuota() {
        // Only live WebViews, like iOS: the dashboard never opens pages itself.
        val live = webViews.liveIds()
        if (live.isEmpty()) {
            toast("No account page is open yet. Open an account once and its quota fills in.")
            return
        }
        for (id in live) webViews.existing(id)?.let { webViews.quota.refresh(id, it, force = true) }
        show(Screen.Dashboard)
    }

    // ---- Account WebView + quick switch ----

    private fun accountScreen(id: String): View {
        val acc = store.account(id) ?: return dashboardScreen()
        proxyManager.gateError()?.let { return proxyBlockedScreen(it) }
        acc.lastOpenedAt = System.currentTimeMillis()
        acc.unreadCount = 0
        store.saveAccounts()
        val view = webViews.webView(acc)
        (view.parent as? ViewGroup)?.removeView(view)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card)
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        bar.addView(ui.button("‹") { show(Screen.Dashboard) }, ui.lp(ui.wrap, end = 8))
        val snap = store.quota[acc.id]
        val pillText = acc.name + (snap?.planRemainingPercent?.let { " · $it%" } ?: "") + "  ▾"
        bar.addView(ui.chip(pillText, true) { quickSwitch(acc.id) }, ui.lp(0, weight = 1f, end = 8))
        bar.addView(ui.button("↻") {
            webViews.quota.refresh(acc.id, view, force = true)
            toast("Checking quota…")
        }, ui.lp(ui.wrap, end = 8))
        bar.addView(ui.button("⌂") { view.loadUrl(WebViewManager.MUSE_URL) }, ui.lp(ui.wrap, end = 8))
        bar.addView(ui.button("⋮") {
            val options = arrayOf("Chats", "Search", "Settings", "Muat ulang halaman")
            val testIds = arrayOf("hatch-chat-switcher-trigger", "hatch-nav-search", "hatch-dock-more", "")
            AlertDialog.Builder(this).setTitle("Pintasan Muse")
                .setItems(options) { _, which ->
                    if (testIds[which].isEmpty()) view.reload()
                    else view.evaluateJavascript(Scripts(this).webShortcut(testIds[which])) { result ->
                        if (result == "\"missing\"") toast("Pintasan itu belum tampil di halaman ini.")
                    }
                }.setNegativeButton("Batal", null).show()
        }, ui.lp(ui.wrap))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
        }
        col.addView(bar, LinearLayout.LayoutParams(ui.match, ui.wrap))
        // Current host, always visible: a contained sign-in may be on an
        // IdP host inside this view, and the user must see which one.
        val hostLabel = ui.mutedLabel(
            view.url?.let { Uri.parse(it).host } ?: "muse.ai", 11f)
        hostLabel.setPadding(ui.dp(12), ui.dp(2), ui.dp(12), ui.dp(4))
        hostLabel.setBackgroundColor(ui.card)
        accountHostLabel = hostLabel
        accountHostAccountId = acc.id
        col.addView(hostLabel, LinearLayout.LayoutParams(ui.match, ui.wrap))
        col.addView(view, LinearLayout.LayoutParams(ui.match, 0, 1f))
        return col
    }

    private fun quickSwitch(currentId: String) {
        val names = store.accounts.map { acc ->
            val q = store.quota[acc.id]?.planRemainingPercent?.let { " · $it% left" } ?: ""
            (if (acc.id == currentId) "● " else "") + acc.name + q
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Switch account")
            .setItems(names) { _, which -> show(Screen.Account(store.accounts[which].id)) }
            .setNegativeButton("Cancel", null).show()
    }

    // ---- Add account ----

    private fun addAccountScreen(): View {
        val nameInput = ui.input("Account name (e.g. Main, Work 2)")
        val emailInput = ui.input("Email (optional, only a label)")
        val cookieInput = ui.input("Paste cookies…", multiline = true, minLines = 5)

        fun named(): String? {
            val n = nameInput.text.toString().trim()
            if (n.isEmpty()) { toast("Give the account a name first."); return null }
            if (store.accounts.any { it.name.equals(n, true) }) {
                toast("An account with that name already exists."); return null
            }
            return n
        }

        val col = ui.column()
        col.addView(header("Add account") { show(Screen.Dashboard) })
        col.addView(ui.spacer(16))
        col.addView(nameInput); col.addView(ui.spacer(10)); col.addView(emailInput)
        col.addView(ui.spacer(20))
        col.addView(ui.label("Sign in here", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("After creating the account, muse.ai opens in its own isolated view. Sign in once — your session is saved automatically."))
        col.addView(ui.spacer(10))
        col.addView(ui.button("Create and sign in", primary = true) {
            proxyManager.gateError()?.let {
                alert("Proxy belum aktif", it); show(Screen.Proxy); return@button
            }
            val n = named() ?: return@button
            val acc = MuseAccount(
                name = n, email = emailInput.text.toString().trim().ifEmpty { null },
                colorHex = accountPalette[store.accounts.size % accountPalette.size]
            )
            store.accounts.add(acc); store.saveAccounts()
            // The user explicitly asked to sign in: arm auth-flow
            // containment so the login's first hop stays in-app whatever
            // IdP host muse.ai sends it to.
            webViews.armAuthFlow(acc.id)
            show(Screen.Account(acc.id))
        })
        col.addView(ui.spacer(24))
        col.addView(ui.label("Or import cookies", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("JSON array, Netscape cookies.txt, or a raw name=value; header. Cookies are your login — never send them to anyone."))
        col.addView(ui.spacer(10))
        col.addView(cookieInput)
        col.addView(ui.spacer(10))
        col.addView(ui.button("Import cookies", primary = true) {
            val n = named() ?: return@button
            val cookies = CookieLogic.parseCookieInput(cookieInput.text.toString())
            if (cookies.isEmpty()) {
                alert("No cookies found",
                    "That text did not contain cookies in JSON, Netscape, or raw header form. The tutorial shows exactly what to copy.")
                return@button
            }
            createImportedAccount(n, emailInput.text.toString().trim().ifEmpty { null }, cookies)
        })
        col.addView(ui.spacer(10))
        val r = ui.row()
        r.addView(ui.button("Choose a file…") { pickImportFile() }, ui.lp(0, weight = 1f, end = 8))
        r.addView(ui.button("How do I get cookies?") { show(Screen.Tutorial) }, ui.lp(0, weight = 1f))
        col.addView(r)
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel("A file can be a Muse Switcher plain backup (all accounts, duplicates skipped) or one account's cookies."))
        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    private fun createImportedAccount(name: String, email: String?, cookies: List<StoredCookie>) {
        val acc = MuseAccount(
            name = name, email = email,
            colorHex = accountPalette[store.accounts.size % accountPalette.size],
            cookies = cookies.toMutableList()
        )
        store.accounts.add(acc); store.saveAccounts()
        scope.launch {
            val report = webViews.importCookies(acc.id, cookies)
            alert("Account added", report.summary() +
                if (report.accepted == 0) "\n\nNothing usable was imported — the cookies may be expired. Copy fresh ones or sign in here once."
                else "\n\nOpening the account now.")
            if (report.accepted > 0) show(Screen.Account(acc.id)) else show(Screen.Dashboard)
        }
    }


    // ---- Built-in proxy ----

    private fun proxyBlockedScreen(message: String): View {
        val col = ui.column()
        col.addView(header("Proxy belum aktif") { show(Screen.Dashboard) })
        col.addView(ui.spacer(16))
        col.addView(ui.label(
            "Halaman akun sengaja tidak dibuka supaya IP asli tidak bocor dan akun tidak kena batas wilayah.", 15f))
        col.addView(ui.spacer(10))
        col.addView(ui.cardView(ui.mutedLabel(message, 14f)))
        col.addView(ui.spacer(16))
        col.addView(ui.button("Atur proxy", primary = true) { show(Screen.Proxy) })
        col.addView(ui.spacer(10))
        col.addView(ui.button("Kembali ke dashboard") { show(Screen.Dashboard) })
        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    private fun proxyScreen(): View {
        val saved = proxyManager.settings
        var selectedType = saved.type

        val pasteInput = ui.input("Tempel endpoint: host:port:username:password")
        pasteInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        val hostInput = ui.input("Host, mis. gate.ghostproxies.net", saved.host)
        hostInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        val portInput = ui.input("Port, mis. 8080", saved.port.toString())
        portInput.inputType = InputType.TYPE_CLASS_NUMBER
        val userInput = ui.input("Username proxy", saved.username)
        userInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        val passInput = ui.input("Password proxy", saved.password)
        passInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val enabledCheck = ui.check("Nyalakan proxy untuk semua akun", saved.enabled)
        val resultLabel = ui.mutedLabel(proxyTestResult ?: "Belum dites. Tes IP dulu sebelum login.", 14f)

        val httpChip = ui.chip("HTTP", selectedType == ProxyType.HTTP) { }
        val socksChip = ui.chip("SOCKS5", selectedType == ProxyType.SOCKS5) { }
        fun styleChips() {
            httpChip.background = if (selectedType == ProxyType.HTTP) ui.rounded(ui.accent, 20) else ui.rounded(ui.card, 20, ui.line)
            httpChip.setTextColor(if (selectedType == ProxyType.HTTP) Color.WHITE else ui.text)
            socksChip.background = if (selectedType == ProxyType.SOCKS5) ui.rounded(ui.accent, 20) else ui.rounded(ui.card, 20, ui.line)
            socksChip.setTextColor(if (selectedType == ProxyType.SOCKS5) Color.WHITE else ui.text)
        }
        httpChip.setOnClickListener { selectedType = ProxyType.HTTP; styleChips() }
        socksChip.setOnClickListener { selectedType = ProxyType.SOCKS5; styleChips() }

        fun readSettings(enabled: Boolean): ProxySettings? {
            val port = portInput.text.toString().trim().toIntOrNull()
            if (port == null) { toast("Port harus angka, mis. 8080."); return null }
            return ProxySettings(
                enabled = enabled, type = selectedType,
                host = hostInput.text.toString().trim(), port = port,
                username = userInput.text.toString().trim(),
                password = passInput.text.toString()
            )
        }

        fun applySettings(newSettings: ProxySettings) {
            if (engine.isRunning) {
                alert("Group chat sedang jalan",
                    "Tunggu ronde group chat selesai atau batalkan dulu, baru ubah proxy. Mengganti jalur koneksi di tengah ronde bisa memutus jawaban yang sedang berjalan.")
                return
            }
            // Kill pooled connections from the old route before switching.
            webViews.destroyAll()
            proxyManager.save(newSettings)
            proxyManager.apply { ok, message ->
                if (ok) toast(message) else alert("Proxy belum aktif", message)
                show(Screen.Proxy)
            }
        }

        val root = ui.column()
        root.addView(magentaHeader(
            "Proxy wilayah", "Login terlihat dari negara lain",
            if (saved.enabled) "◎  Proxy aktif · ${saved.host}" else "◎  Proxy mati"
        ) { show(Screen.Dashboard) })
        val col = ui.column()
        col.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(24))
        root.addView(col)
        col.addView(ui.mutedLabel(
            "Pakai proxy milikmu sendiri (mis. Ghost Proxies) supaya login Muse terlihat dari negara lain — " +
                "pilih server Singapore, Jepang, atau Amerika. Tidak perlu aplikasi VPN terpisah. " +
                "Proxy berlaku untuk semua akun di app ini."))
        col.addView(ui.spacer(14))
        col.addView(ui.cardView(ui.column(
            ui.label("Status", 15f, ui.text, true),
            ui.spacer(4),
            ui.mutedLabel(proxyManager.statusText, 14f)
        )))
        col.addView(ui.spacer(18))

        col.addView(ui.label("Tempel endpoint (paling gampang)", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "Format yang diterima: host:port:username:password, username:password@host:port, " +
                "atau socks5://username:password@host:port."))
        col.addView(ui.spacer(10))
        col.addView(pasteInput)
        col.addView(ui.spacer(10))
        col.addView(ui.button("Isi kolom dari tempelan") {
            val parsed = ProxySettings.parseEndpoint(pasteInput.text.toString(), selectedType)
            if (parsed == null) {
                alert("Endpoint tidak terbaca",
                    "Tempelannya belum sesuai format. Contoh: gate.ghostproxies.net:8080:usernameku:passwordku")
                return@button
            }
            selectedType = parsed.type; styleChips()
            hostInput.setText(parsed.host)
            portInput.setText(parsed.port.toString())
            userInput.setText(parsed.username)
            passInput.setText(parsed.password)
            enabledCheck.isChecked = true
            toast("Kolom terisi. Tes IP dulu, lalu Simpan & nyalakan.")
        })
        col.addView(ui.spacer(20))

        col.addView(ui.label("Atau isi manual", 16f, ui.text, true))
        col.addView(ui.spacer(10))
        val typeRow = ui.row()
        typeRow.addView(httpChip, ui.lp(ui.wrap, end = 8))
        typeRow.addView(socksChip, ui.lp(ui.wrap))
        col.addView(typeRow)
        col.addView(ui.spacer(10))
        col.addView(hostInput); col.addView(ui.spacer(10))
        col.addView(portInput); col.addView(ui.spacer(10))
        col.addView(userInput); col.addView(ui.spacer(10))
        col.addView(passInput); col.addView(ui.spacer(10))
        col.addView(enabledCheck)
        col.addView(ui.spacer(16))

        col.addView(ui.button("Tes IP keluar") {
            val candidate = readSettings(enabled = true) ?: return@button
            candidate.validationError()?.let { alert("Pengaturan belum lengkap", it); return@button }
            resultLabel.text = "Mengetes lewat proxy…"
            scope.launch {
                val result = withContext(Dispatchers.IO) { proxyManager.testIpBlocking(candidate) }
                proxyTestResult = result.describe()
                resultLabel.text = proxyTestResult
            }
        })
        col.addView(ui.spacer(8))
        col.addView(resultLabel)
        col.addView(ui.spacer(16))

        col.addView(ui.button("Simpan & terapkan", primary = true) {
            val candidate = readSettings(enabledCheck.isChecked) ?: return@button
            if (candidate.enabled) {
                candidate.validationError()?.let { alert("Pengaturan belum lengkap", it); return@button }
            }
            applySettings(candidate)
        })
        col.addView(ui.spacer(10))
        val offRow = ui.row()
        offRow.addView(ui.button("Matikan proxy") {
            val candidate = readSettings(enabled = false) ?: return@button
            applySettings(candidate)
        }, ui.lp(0, weight = 1f, end = 8))
        offRow.addView(ui.button("Hapus pengaturan", dangerBtn = true) {
            confirm("Hapus pengaturan proxy?",
                "Host, username, dan password proxy dihapus dari HP ini dan proxy dimatikan. Akun Muse tidak terpengaruh.",
                "Hapus") { applySettings(ProxySettings()) }
        }, ui.lp(0, weight = 1f))
        col.addView(offRow)
        col.addView(ui.spacer(18))
        col.addView(ui.mutedLabel(
            "Catatan: kalau proxy menyala tapi gagal, halaman akun tidak dibuka lewat IP asli (fail-closed). " +
                "Password proxy tersimpan di penyimpanan privat app ini. IP negara lain membantu login, tapi akun yang " +
                "sudah terlanjur kena daftar tunggu/flag atau proxy yang terdeteksi VPN tetap bisa ditolak Muse — " +
                "tes pakai akun cadangan dulu.", 12f))

        return withBottomNav(ui.scroll(root), "Proxy")
    }

    // ---- Manage: rename, reorder, multi-select delete ----

    private fun manageScreen(): View {
        val col = ui.column()
        col.addView(header("Manage accounts") { show(Screen.Dashboard) })
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel("Rename, move accounts up or down, or tick several and delete them together. Deleting wipes that account's isolated profile on this phone; the Muse account itself is untouched."))
        col.addView(ui.spacer(14))
        val top = ui.row()
        top.addView(ui.button(if (manageSelected.size == store.accounts.size && store.accounts.isNotEmpty()) "Select none" else "Select all") {
            manageSelected = if (manageSelected.size == store.accounts.size) mutableSetOf()
            else store.accounts.map { it.id }.toMutableSet()
            show(Screen.Manage)
        }, ui.lp(0, weight = 1f, end = 8))
        top.addView(ui.button("Delete selected (${manageSelected.size})", dangerBtn = true) {
            if (manageSelected.isEmpty()) { toast("Tick at least one account first."); return@button }
            val names = store.accounts.filter { it.id in manageSelected }.joinToString(", ") { it.name }
            confirm("Delete ${manageSelected.size} account(s)?",
                "$names\n\nTheir saved sessions on this phone are wiped. The Muse accounts and chats themselves stay. This cannot be undone.",
                "Delete") { deleteAccounts(manageSelected.toSet()) }
        }, ui.lp(0, weight = 1f))
        col.addView(top)
        col.addView(ui.spacer(14))

        store.accounts.forEachIndexed { index, acc ->
            val inner = ui.column()
            val r = ui.row()
            val box = ui.check("", acc.id in manageSelected)
            box.setOnCheckedChangeListener { _, checked ->
                if (checked) manageSelected.add(acc.id) else manageSelected.remove(acc.id)
            }
            r.addView(box)
            r.addView(ui.avatar(acc.name, acc.colorHex, 38))
            r.addView(ui.label("  ${acc.name}", 16f, ui.text, true), ui.lp(0, weight = 1f))
            r.addView(ui.button("↑") { moveAccount(index, -1) }, ui.lp(ui.wrap, end = 6))
            r.addView(ui.button("↓") { moveAccount(index, 1) }, ui.lp(ui.wrap))
            inner.addView(r)
            inner.addView(ui.spacer(8))
            val r2 = ui.row()
            r2.addView(ui.button("Rename") { renameAccount(acc) }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Delete", dangerBtn = true) {
                confirm("Delete ${acc.name}?",
                    "Its saved session on this phone is wiped. The Muse account itself stays.",
                    "Delete") { deleteAccounts(setOf(acc.id)) }
            }, ui.lp(0, weight = 1f))
            inner.addView(r2)
            col.addView(ui.cardView(inner))
            col.addView(ui.spacer(10))
        }
        if (store.accounts.isEmpty()) col.addView(ui.mutedLabel("No accounts yet."))
        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    private fun moveAccount(index: Int, delta: Int) {
        val target = index + delta
        if (target !in store.accounts.indices) return
        val acc = store.accounts.removeAt(index)
        store.accounts.add(target, acc)
        store.saveAccounts()
        show(Screen.Manage)
    }

    private fun renameAccount(acc: MuseAccount) {
        val input = ui.input("Name", acc.name)
        val email = ui.input("Email (optional)", acc.email ?: "")
        val box = ui.column(input, ui.spacer(10), email)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        AlertDialog.Builder(this).setTitle("Rename account").setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) {
                    acc.name = n
                    acc.email = email.text.toString().trim().ifEmpty { null }
                    store.saveAccounts()
                }
                show(screen)
            }.show()
    }

    private fun deleteAccounts(ids: Set<String>) {
        for (id in ids) webViews.purgeAccount(id)
        webViews.quota.forget(ids)
        store.accounts.removeAll { it.id in ids }
        // Group members are left in place on purpose, like iOS: the engine
        // skips accounts that no longer exist and transcripts keep names.
        manageSelected.removeAll(ids)
        store.saveAccounts()
        toast("Deleted. Profile data finishes clearing at next app start.")
        show(Screen.Manage)
    }

    // ---- Backup / files ----

    private fun backupMenu() {
        AlertDialog.Builder(this).setTitle("Plain cookies backup (JSON)")
            .setMessage("The same format as the Mac and iOS apps. Treat the file like a password: whoever holds it is logged in.")
            .setPositiveButton("Export all") { _, _ -> exportBackup() }
            .setNeutralButton("Import file…") { _, _ -> pickImportFile() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun exportBackup() {
        if (store.accounts.isEmpty()) { toast("No accounts to export yet."); return }
        var live = 0
        for (acc in store.accounts) if (webViews.syncMirror(acc.id)) live++
        pendingExport = CookieLogic.exportBackup(store.accounts)
        val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "muse-switcher-cookies-$stamp.json")
        }
        toast(if (live > 0) "Read live cookies for $live account(s)."
              else "WebView gave no live cookies; exporting the saved mirror.")
        try { startActivityForResult(intent, REQ_EXPORT_FILE) }
        catch (e: Exception) { toast("No file picker on this device.") }
    }

    private fun pickImportFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try { startActivityForResult(intent, REQ_IMPORT_FILE) }
        catch (e: Exception) { toast("No file picker on this device.") }
    }

    private fun handleImportedText(text: String) {
        val trimmed = text.trim()
        if (trimmed.startsWith("{")) {
            val result = CookieLogic.importBackup(trimmed, store.accounts)
            if (!result.valid) {
                alert("Not a backup file",
                    "That JSON has no accounts list. A Muse Switcher plain backup, or one account's cookies, works here. The encrypted .musebackup file does not.")
                return
            }
            store.accounts.addAll(result.added); store.saveAccounts()
            scope.launch {
                var accepted = 0; var expired = 0; var rejected = 0
                for (acc in result.added) {
                    val r = webViews.importCookies(acc.id, acc.cookies)
                    accepted += r.accepted; expired += r.expired.size; rejected += r.rejected.size
                }
                alert("Backup imported",
                    "${result.added.size} account(s) added, ${result.skipped} duplicate(s) skipped. " +
                        "$accepted cookies accepted, $expired already expired, $rejected rejected by WebView.")
                show(Screen.Dashboard)
            }
            return
        }
        val cookies = CookieLogic.parseCookieInput(trimmed)
        if (cookies.isEmpty()) {
            alert("No cookies found", "That file did not contain cookies in JSON, Netscape, or raw header form.")
            return
        }
        val input = ui.input("Account name")
        val box = ui.column(input)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        AlertDialog.Builder(this).setTitle("Name this account")
            .setMessage("${cookies.size} cookies found in the file.")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Import") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isEmpty() || store.accounts.any { it.name.equals(n, true) }) {
                    toast("That name is empty or already used.")
                } else createImportedAccount(n, null, cookies)
            }.show()
    }

    private fun openWebFileChooser(
        callback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams
    ): Boolean {
        webFileCallback?.onReceiveValue(null)
        webFileCallback = callback
        return try {
            startActivityForResult(params.createIntent(), REQ_WEB_FILE); true
        } catch (e: Exception) {
            webFileCallback = null; false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_IMPORT_FILE -> {
                val uri = data?.data ?: return
                if (resultCode != RESULT_OK) return
                val text = try {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                } catch (e: Exception) { null }
                if (text.isNullOrEmpty()) toast("That file could not be read.") else handleImportedText(text)
            }
            REQ_EXPORT_FILE -> {
                val uri = data?.data; val text = pendingExport
                pendingExport = null
                if (resultCode != RESULT_OK || uri == null || text == null) return
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    toast("Backup saved. Keep it like a password, delete copies you do not need.")
                } catch (e: Exception) { toast("The backup could not be written.") }
            }
            REQ_ATTACH_FILE -> {
                if (resultCode != RESULT_OK) return
                val uri = data?.data ?: return
                readAttachment(uri)
            }
            REQ_AVATAR_FILE -> {
                if (resultCode != RESULT_OK) return
                val uri = data?.data ?: return
                saveAvatar(uri)
            }
            REQ_WEB_FILE -> {
                val callback = webFileCallback; webFileCallback = null
                val uris = when {
                    resultCode != RESULT_OK -> null
                    data?.clipData != null -> Array(data.clipData!!.itemCount) { data.clipData!!.getItemAt(it).uri }
                    data?.data != null -> arrayOf(data.data!!)
                    else -> null
                }
                callback?.onReceiveValue(uris)
            }
        }
    }

    // ---- Group-chat attachment picker ----

    private fun pickAttachment() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, REQ_ATTACH_FILE)
        } catch (e: Exception) { toast("No file picker on this device.") }
    }

    private fun readAttachment(uri: Uri) {
        scope.launch {
            val attachment = withContext(Dispatchers.IO) {
                try {
                    var name = "lampiran"
                    var size = -1L
                    contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (nameIdx >= 0) cursor.getString(nameIdx)?.let { name = it }
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                        }
                    }
                    if (size > FileLogic.MAX_ATTACHMENT_BYTES) return@withContext null
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: return@withContext null
                    if (bytes.size > FileLogic.MAX_ATTACHMENT_BYTES) return@withContext null
                    GroupAttachment(
                        name = FileLogic.safeFileName(name),
                        mimeType = contentResolver.getType(uri) ?: "application/octet-stream",
                        base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                        sizeBytes = bytes.size.toLong()
                    )
                } catch (e: Exception) { null }
            }
            if (attachment == null) {
                alert("Lampiran gagal",
                    "File tidak bisa dibaca, atau ukurannya lebih dari " +
                        "${FileLogic.formatSize(FileLogic.MAX_ATTACHMENT_BYTES)}. " +
                        "Untuk file besar, lampirkan lewat halaman akunnya langsung.")
            } else {
                pendingAttachment = attachment
                (screen as? Screen.Thread)?.let { updateThread(it.groupId) }
                toast("Lampiran siap: ${attachment.name}")
            }
        }
    }

    // ---- WebView downloads ----
    //
    // A download tap in any account page lands here. The file is
    // fetched INSIDE that account's page (fetch with credentials), so
    // the account's own login cookies apply — DownloadManager would
    // not have them, profiles are isolated per account. Bytes come
    // back in base64 chunks and are saved to the Downloads folder.

    private fun handleDownload(
        view: WebView, url: String, disposition: String?, mime: String?, length: Long
    ) {
        val fileName = FileLogic.safeFileName(
            URLUtil.guessFileName(url, disposition, mime))
        if (length > FileLogic.MAX_DOWNLOAD_BYTES) {
            alert("Download terlalu besar",
                "$fileName ukurannya ${FileLogic.formatSize(length)}, batas app ini " +
                    "${FileLogic.formatSize(FileLogic.MAX_DOWNLOAD_BYTES)}.")
            return
        }
        toast("Mengunduh $fileName…")
        scope.launch {
            val saved = downloadInPage(view, url, fileName, mime)
            if (saved != null) toast("Tersimpan di Downloads: $saved")
            else alert("Download gagal",
                "$fileName tidak bisa diunduh dari halaman ini. " +
                    "Coba lagi, atau buka link-nya di halaman akun tersebut.")
        }
    }

    private suspend fun downloadInPage(
        view: WebView, url: String, fileName: String, mime: String?
    ): String? {
        val startJs = """
            (() => { try {
              window.__museDl = { state: 'loading', size: 0, type: '', error: '' };
              fetch(${org.json.JSONObject.quote(url)}, { credentials: 'include' })
                .then(r => { if (!r.ok) throw new Error('HTTP ' + r.status); return r.blob(); })
                .then(b => b.arrayBuffer().then(buf => {
                  window.__museDl.data = new Uint8Array(buf);
                  window.__museDl.size = buf.byteLength;
                  window.__museDl.type = b.type || '';
                  window.__museDl.state = 'ready';
                }))
                .catch(e => {
                  window.__museDl.state = 'error';
                  window.__museDl.error = String(e && e.message || e);
                });
              return JSON.stringify({ ok: true });
            } catch (e) { return JSON.stringify({ ok: false }); } })();
        """.trimIndent()
        if (view.evalJson(startJs)?.optBoolean("ok") != true) return null
        var size = -1L
        var type = mime ?: "application/octet-stream"
        for (i in 0 until 240) { // up to ~2 minutes
            delay(500)
            val state = view.evalJson(
                "(() => { const d = window.__museDl || {}; " +
                    "return JSON.stringify({ state: d.state || 'gone', size: d.size || 0, type: d.type || '' }); })();"
            ) ?: continue
            when (state.optString("state")) {
                "ready" -> {
                    size = state.optLong("size")
                    state.optString("type").takeIf { it.isNotBlank() }?.let { type = it }
                    break
                }
                "error", "gone" -> return null
            }
        }
        if (size < 0 || size > FileLogic.MAX_DOWNLOAD_BYTES) return null
        val chunkSize = 256 * 1024
        val out = java.io.ByteArrayOutputStream()
        var offset = 0L
        while (offset < size) {
            val chunkJs = """
                (() => { try {
                  const d = window.__museDl;
                  if (!d || !d.data) return JSON.stringify({ ok: false });
                  const part = d.data.subarray($offset, ${offset + chunkSize});
                  let bin = '';
                  const step = 8192;
                  for (let i = 0; i < part.length; i += step) {
                    bin += String.fromCharCode.apply(null, part.subarray(i, i + step));
                  }
                  return JSON.stringify({ ok: true, b64: btoa(bin), len: part.length });
                } catch (e) { return JSON.stringify({ ok: false }); } })();
            """.trimIndent()
            val chunk = view.evalJson(chunkJs) ?: return null
            if (!chunk.optBoolean("ok")) return null
            val bytes = try {
                Base64.decode(chunk.optString("b64"), Base64.DEFAULT)
            } catch (e: Exception) { return null }
            if (bytes.isEmpty()) return null
            out.write(bytes)
            offset += bytes.size
        }
        view.evalJs("(() => { try { delete window.__museDl; } catch (_) {} })();")
        return saveToDownloads(fileName, type, out.toByteArray())
    }

    private suspend fun saveToDownloads(fileName: String, mime: String, bytes: ByteArray): String? =
        withContext(Dispatchers.IO) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, mime)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: return@withContext null
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                    fileName
                } else {
                    @Suppress("DEPRECATION")
                    val dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS)
                    dir.mkdirs()
                    var target = java.io.File(dir, fileName)
                    var n = 1
                    while (target.exists()) {
                        val dot = fileName.lastIndexOf('.')
                        val renamed = if (dot > 0)
                            fileName.substring(0, dot) + " ($n)" + fileName.substring(dot)
                        else "$fileName ($n)"
                        target = java.io.File(dir, renamed); n++
                    }
                    target.writeBytes(bytes)
                    target.name
                }
            } catch (e: Exception) { null }
        }

    // ---- Cookie tutorial (iOS text, phone wording adapted to Android) ----

    private fun tutorialScreen(): View {
        val col = ui.column()
        fun section(title: String) {
            col.addView(ui.spacer(20)); col.addView(ui.label(title, 17f, ui.text, true)); col.addView(ui.spacer(8))
        }
        fun step(n: Int, s: String) { col.addView(ui.label("$n.  $s", 14f)); col.addView(ui.spacer(8)) }
        fun bullet(s: String) { col.addView(ui.label("•  $s", 14f)); col.addView(ui.spacer(6)) }
        fun note(s: String) {
            col.addView(ui.cardView(ui.label(s, 13f, ui.muted))); col.addView(ui.spacer(8))
        }
        col.addView(header("How to get cookies") { show(Screen.AddAccount) })
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel("Cookies are what keep you logged in. Copy them from a place where the account already works, paste them here once, and this phone is logged in too. Signing in directly in the app also works and needs none of this."))

        section("Easiest: from Muse Switcher on your Mac")
        step(1, "Open Muse Switcher on your Mac. Click the account you want, so it opens and its card expands. Check that it is logged in — you can see its chats.")
        step(2, "On that account's card, click the small cookie icon in the bottom row. When you hover over it, it says “Copy Cookie (Netscape)”. The cookies are now copied — you will not see them yet.")
        step(3, "Get the copy to your phone in a way only you control: paste it into a text file and move that file to your own phone (USB, or your own private storage), then open it and copy everything. Do not send cookies through chats or websites.")
        step(4, "Back here: type a name for the account, tap the “Paste cookies” box, and paste. Long lines of gibberish are normal. Do not edit or shorten them.")
        step(5, "Tap “Import cookies”. The account is added and opened.")
        note("The cookie icon only shows on the account that is currently open, so always click the right account first.")

        section("All accounts at once: the backup file")
        step(1, "In Muse Switcher on your Mac, click the cloud icon at the top (“Encrypted backup & WebDAV sync”).")
        step(2, "Find “Plain cookies backup (JSON)” and click “Export all cookies”. Save the file.")
        step(3, "Move that file to your own phone.")
        step(4, "Back here, tap “Choose a file…” and pick it. Every account in the file is added, and accounts you already have are skipped.")
        note("Do not paste a backup file into the text box — always use “Choose a file…”. The encrypted .musebackup file does not work in this app; you need the plain JSON one, so treat the file like a password and delete it when you are done.")

        section("From a desktop browser")
        step(1, "On your computer, open muse.ai in your browser and log in. Check that your chats load. Make sure it is the account you want.")
        step(2, "Install a cookie exporter extension, for example Cookie Editor. Only get it from your browser's official extension store.")
        step(3, "Keep the muse.ai tab open and in front, then open the extension. Export or copy ALL cookies for this site, as JSON.")
        step(4, "Move the text or file to your own phone, then paste it into the “Paste cookies” box here — or, if it is a .json file, use “Choose a file…”.")
        step(5, "Type a name and tap “Import cookies”.")
        note("Export while you are on muse.ai, not on another site. One browser profile holds one Muse account, so repeat this per account.")

        section("What the paste box accepts")
        bullet("A JSON array — text that starts with [ — like a browser extension export.")
        bullet("Netscape cookies.txt — lines separated by tabs. This is what the Mac app's cookie icon copies.")
        bullet("A raw cookie header, like name=value; name2=value2. This works, but it leaves out details, so JSON or Netscape is better.")

        section("If it still asks you to log in")
        bullet("The cookies were expired or cut off in the middle — copy fresh ones, or just sign in once in this app.")
        bullet("The cookies came from a different account or browser profile. On the Mac, click the right account before the cookie icon.")
        bullet("The import report tells you how many cookies were accepted, expired, or rejected — if the login cookie expired, fresh cookies are the only fix.")
        note("Important: cookies are your login. Anyone who has them can enter your account without a password, so never send them to anyone and never paste them into a website or chat.")

        section("Ringkasan (Bahasa Indonesia)")
        step(1, "Paling gampang dari Muse Switcher di Mac: klik akun yang mau dipindah sampai kartunya terbuka dan pastikan sudah login, lalu klik ikon cookie kecil di kartu itu (“Copy Cookie (Netscape)”). Cookies langsung ter-copy.")
        step(2, "Pindahkan ke HP sendiri lewat cara yang cuma kamu yang pegang — file teks via USB atau penyimpanan pribadi sendiri. Jangan lewat chat atau website.")
        step(3, "Di app ini: isi nama, paste ke kotak “Paste cookies” tanpa diedit, lalu tap “Import cookies”. Teks panjang kayak acak-acakan itu normal.")
        bullet("Semua akun sekaligus: di Mac klik ikon awan di atas, cari “Plain cookies backup (JSON)”, klik “Export all cookies”, pindahkan file .json-nya ke HP, lalu di sini pakai “Choose a file…” — jangan di-paste ke kotak teks.")
        bullet("Dari browser: login dulu di muse.ai, lalu pakai ekstensi cookie exporter (misalnya Cookie Editor) untuk ekspor SEMUA cookie situs itu sebagai JSON, baru paste di sini.")
        bullet("Kalau tetap diminta login, cookies-nya sudah kedaluwarsa atau kepotong — login sekali di app ini, atau copy ulang yang masih segar.")
        note("Penting: cookies itu sama dengan login kamu. Siapa pun yang punya bisa masuk akunmu tanpa password, jadi jangan kirim ke siapa pun dan jangan paste ke website atau chat.")

        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Group chats ----

    // ---- Pantau Kuota ----

    private fun pantauScreen(): View {
        val root = ui.column()
        val snaps = store.accounts.mapNotNull { acc -> store.quota[acc.id]?.let { acc to it } }
        val avgUsed = snaps.mapNotNull { it.second.planUsedPercent }
            .takeIf { it.isNotEmpty() }?.average()?.toInt()
        root.addView(magentaHeader(
            "Pantau Kuota", "Semua akun dalam satu layar",
            "${store.accounts.size} akun" + (avgUsed?.let { " · rata-rata terpakai $it%" } ?: "")
        ) { show(Screen.AddAccount) })
        val col = ui.column()
        col.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(24))
        root.addView(col)

        val best = snaps.filter { it.second.planUsedPercent != null }
            .minByOrNull { it.second.planUsedPercent!! }
        val hero = ui.column()
        hero.addView(ui.whiteLabel("Kuota paling sehat", 18f, bold = true))
        hero.addView(ui.spacer(2))
        hero.addView(ui.whiteLabel(
            best?.let { "${it.first.name} — gratis baru terpakai ${it.second.planUsedPercent}%" }
                ?: "Belum ada data kuota. Cek semua akun dulu ya.",
            15f, alpha = 230))
        hero.addView(ui.spacer(12))
        hero.addView(ui.whitePillButton("Cek semua akun") { checkAllQuota() }, ui.lp(ui.wrap))
        col.addView(ui.heroCard(hero))
        col.addView(ui.spacer(16))

        if (store.accounts.isEmpty()) col.addView(ui.mutedLabel("Belum ada akun."))
        for (acc in store.accounts) {
            val snap = store.quota[acc.id]
            val inner = ui.column()
            val r = ui.row()
            r.addView(ui.avatarView(acc.name, acc.colorHex, acc.avatarFile, 48))
            val names = ui.column()
            names.addView(ui.label(acc.name, 17f, ui.text, true))
            names.addView(ui.mutedLabel(
                snap?.let {
                    listOfNotNull(it.planValue.takeIf { v -> v.isNotBlank() },
                        it.planSubtext?.takeIf { v -> v.isNotBlank() },
                        "dicek " + ui.relativeTime(it.checkedAt)).joinToString(" · ")
                } ?: "Kuota belum dicek",
                13f))
            r.addView(names, ui.lp(0, weight = 1f, start = 12))
            r.addView(ui.chip(if (webViews.quota.isRefreshing(acc.id)) "…" else "Cek", false) {
                val view = webViews.webView(acc)
                webViews.quota.refresh(acc.id, view, force = true)
                toast("Mengecek kuota ${acc.name}…")
            }, ui.lp(ui.wrap))
            inner.addView(r)
            if (snap?.planUsedPercent != null) {
                inner.addView(ui.spacer(12))
                val br = ui.row()
                br.addView(ui.mutedLabel("Gratis", 13f), ui.lp(ui.dp(76)))
                br.addView(ui.usedBar(snap.planUsedPercent!!), ui.lp(0, weight = 1f, end = 10))
                br.addView(ui.label("${snap.planUsedPercent}%", 14f, ui.text, true))
                inner.addView(br)
            }
            if (snap?.extraUsedPercent != null) {
                inner.addView(ui.spacer(8))
                val br = ui.row()
                br.addView(ui.mutedLabel("Tambahan", 13f), ui.lp(ui.dp(76)))
                br.addView(ui.usedBar(snap.extraUsedPercent!!), ui.lp(0, weight = 1f, end = 10))
                br.addView(ui.label("${snap.extraUsedPercent}%", 14f, ui.text, true))
                inner.addView(br)
            }
            col.addView(ui.cardView(inner) { show(Screen.Account(acc.id)) })
            col.addView(ui.spacer(12))
        }
        // Monitor RAM + aktivitas 7 hari + bebaskan RAM.
        val monInner = ui.column()
        monInner.addView(ui.label("Monitor perangkat", 17f, ui.text, true))
        monInner.addView(ui.spacer(8))
        val am = getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalGb = memInfo.totalMem / 1_073_741_824.0
        val availGb = memInfo.availMem / 1_073_741_824.0
        val usedPct = if (memInfo.totalMem > 0)
            ((memInfo.totalMem - memInfo.availMem) * 100 / memInfo.totalMem).toInt() else 0
        monInner.addView(ui.mutedLabel(
            "RAM HP terpakai $usedPct% · bebas ${"%.1f".format(availGb)} dari ${"%.1f".format(totalGb)} GB · " +
                "${webViews.liveIds().size} halaman akun hidup", 14f))
        monInner.addView(ui.spacer(8))
        monInner.addView(ui.usedBar(usedPct))
        monInner.addView(ui.spacer(14))
        monInner.addView(ui.label("Aktivitas Muse Talk 7 hari", 15f, ui.text, true))
        val dayMs = 86_400_000L
        val todayStart = System.currentTimeMillis() / dayMs * dayMs
        val values = (6 downTo 0).map { back ->
            val start = todayStart - back * dayMs
            store.groups.sumOf { g -> g.messages.count { it.date in start until start + dayMs } }
        }
        val fmt = SimpleDateFormat("EEE", Locale("id", "ID"))
        val labels = (6 downTo 0).map { back -> fmt.format(Date(todayStart - back * dayMs)) }
        monInner.addView(ui.barChart(values, labels))
        monInner.addView(ui.spacer(10))
        monInner.addView(ui.button("Bebaskan RAM (tanpa logout)") {
            webViews.destroyAll()
            toast("Halaman akun ditutup, login tetap tersimpan.")
            show(Screen.Pantau)
        })
        col.addView(ui.cardView(monInner))
        col.addView(ui.spacer(12))
        col.addView(ui.mutedLabel(
            "Persen adalah kuota yang sudah terpakai. Cek semua akun membuka halaman " +
                "tiap akun bergantian, jadi butuh waktu dan RAM.", 12f))
        return withBottomNav(ui.scroll(root), "Lainnya")
    }

    private fun checkAllQuota() {
        if (store.accounts.isEmpty()) { toast("Belum ada akun."); return }
        toast("Mengecek kuota ${store.accounts.size} akun bergantian…")
        scope.launch {
            for (acc in store.accounts) {
                val view = webViews.webView(acc)
                // Give a cold page time to load before reading quota.
                var waited = 0
                while (view.url == null && waited < 20) { delay(500); waited++ }
                webViews.quota.refresh(acc.id, view, force = true)
                delay(3500)
            }
            toast("Cek kuota selesai.")
            if (screen == Screen.Pantau) show(Screen.Pantau)
        }
    }

    // ---- Sesi Akun ----

    private fun sesiScreen(): View {
        val root = ui.column()
        val live = webViews.liveIds().size
        root.addView(magentaHeader(
            "Sesi Akun", "Login tiap akun terpisah",
            "$live sesi aktif di HP ini"
        ) { show(Screen.AddAccount) })
        val col = ui.column()
        col.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(24))
        root.addView(col)
        col.addView(ui.mutedLabel(
            "Profil WebView terpisah per akun — cookie dan penyimpanan tiap akun " +
                "benar-benar terpisah. Setuju Otomatis membuat app mengklik sendiri " +
                "tombol setuju di chat akun itu; nyalakan hanya kalau bro yakin."))
        col.addView(ui.spacer(16))
        col.addView(ui.button("Bebaskan RAM (tanpa logout)") {
            webViews.destroyAll()
            toast("Halaman akun ditutup, login tetap tersimpan.")
            show(Screen.Sesi)
        })
        col.addView(ui.spacer(16))
        if (store.accounts.isEmpty()) col.addView(ui.mutedLabel("Belum ada akun."))
        for (acc in store.accounts) {
            val card = ui.column()
            card.background = ui.rounded(Color.WHITE, 20, ui.line)
            card.elevation = ui.dp(2).toFloat()
            val strip = ui.row()
            strip.background = ui.rounded(Color.parseColor("#120A16"), 20)
            strip.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10))
            strip.addView(ui.whiteLabel(acc.name, 16f, bold = true), ui.lp(0, weight = 1f))
            strip.addView(ui.whiteLabel(
                acc.lastOpenedAt?.let { "Aktif " + ui.relativeTime(it) } ?: "Belum dibuka",
                13f, alpha = 220))
            card.addView(strip)
            val inner = ui.column()
            inner.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(16))
            val r = ui.row()
            r.addView(ui.avatarView(acc.name, acc.colorHex, acc.avatarFile, 48))
            val names = ui.column()
            names.addView(ui.label(
                if (acc.cookies.isNotEmpty()) "Terlogin" else "Belum terbaca",
                16f, ui.text, true))
            names.addView(ui.mutedLabel("Cookie tersimpan di profil sendiri", 13f))
            r.addView(names, ui.lp(0, weight = 1f, start = 12))
            inner.addView(r)
            inner.addView(ui.spacer(14))
            val toggleRow = ui.row()
            val toggleCol = ui.column()
            toggleCol.addView(ui.label("Setuju Otomatis", 16f, ui.text, true))
            toggleCol.addView(ui.mutedLabel("Klik sendiri tombol setuju di chat", 13f))
            toggleRow.addView(toggleCol, ui.lp(0, weight = 1f, end = 12))
            toggleRow.addView(ui.toggle(acc.autoApprove) {
                acc.autoApprove = !acc.autoApprove
                store.saveAccounts()
                webViews.applyAutoApprove(acc.id)
                toast(if (acc.autoApprove)
                    "Setuju Otomatis menyala untuk ${acc.name}."
                else "Setuju Otomatis mati untuk ${acc.name}.")
                show(Screen.Sesi)
            })
            inner.addView(toggleRow)
            inner.addView(ui.spacer(14))
            val btnRow = ui.row()
            btnRow.addView(ui.button("Buka", primary = true) { show(Screen.Account(acc.id)) },
                ui.lp(0, weight = 1f, end = 8))
            btnRow.addView(ui.button("Kuota") { show(Screen.Pantau) },
                ui.lp(0, weight = 1f, end = 8))
            btnRow.addView(ui.button("Putuskan", dangerBtn = true) {
                confirm("Putuskan sesi ${acc.name}?",
                    "Cookie login akun ini dihapus dari HP. Akunnya tetap ada, " +
                        "tapi nanti harus login ulang.",
                    "Putuskan") {
                    webViews.disconnectSession(acc.id)
                    toast("Sesi ${acc.name} diputuskan.")
                    show(Screen.Sesi)
                }
            }, ui.lp(0, weight = 1f))
            inner.addView(btnRow)
            card.addView(inner)
            col.addView(card)
            col.addView(ui.spacer(14))
        }
        return withBottomNav(ui.scroll(root), "Lainnya")
    }

    // ---- Lainnya ----

    private fun lainnyaScreen(): View {
        val root = ui.column()
        root.addView(magentaHeader(
            "Lainnya", "Menu tambahan",
            "◎  " + if (proxyManager.settings.enabled) "Proxy aktif" else "Proxy mati"
        ) { show(Screen.AddAccount) })
        val col = ui.column()
        col.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(24))
        root.addView(col)
        fun menuRow(glyph: String, title: String, sub: String, onClick: () -> Unit) {
            val inner = ui.row()
            inner.addView(ui.gradientTile(glyph, 52, 22f))
            val texts = ui.column()
            texts.addView(ui.label(title, 17f, ui.text, true))
            texts.addView(ui.mutedLabel(sub, 14f))
            inner.addView(texts, ui.lp(0, weight = 1f, start = 14))
            inner.addView(ui.label("›", 22f, ui.accent))
            col.addView(ui.cardView(inner, onClick))
            col.addView(ui.spacer(12))
        }
        menuRow("∿", "Pantau Kuota", "Kuota gratis dan tambahan semua akun") { show(Screen.Pantau) }
        menuRow("▦", "Sesi Akun", "Status login dan Setuju Otomatis per akun") { show(Screen.Sesi) }
        menuRow("◎", "Proxy wilayah", proxyManager.statusText) { show(Screen.Proxy) }
        menuRow("⇪", "Backup", "Export / Import backup akun") { backupMenu() }
        menuRow("⚙", "Atur akun", "Ganti nama, urutan, hapus akun") {
            manageSelected.clear(); show(Screen.Manage)
        }
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel("Multix 2.0.0", 11f))
        return withBottomNav(ui.scroll(root), "Lainnya")
    }

    // ---- Slot detail panel ----

    private var deckIndex = 0

    private fun deckMode(): Boolean =
        getSharedPreferences("multix", MODE_PRIVATE).getBoolean("deckMode", false)

    private fun setDeckMode(on: Boolean) =
        getSharedPreferences("multix", MODE_PRIVATE).edit().putBoolean("deckMode", on).apply()

    /** Swipe-up card deck: one big account card, swipe or tap arrows. */
    private fun deckView(): View {
        val accounts = store.accounts
        deckIndex = ((deckIndex % accounts.size) + accounts.size) % accounts.size
        val acc = accounts[deckIndex]
        val card = ui.column()
        card.gravity = Gravity.CENTER_HORIZONTAL
        card.background = ui.cardThemeDrawable(acc.cardTheme, 28)
        card.setPadding(ui.dp(24), ui.dp(28), ui.dp(24), ui.dp(24))
        card.elevation = ui.dp(6).toFloat()
        card.addView(ui.avatarView(acc.name, acc.colorHex, acc.avatarFile, 84))
        card.addView(ui.spacer(14))
        val nm = ui.whiteLabel(acc.name, 26f, bold = true); nm.gravity = Gravity.CENTER
        card.addView(nm)
        val st = ui.whiteLabel(
            when {
                acc.unreadCount > 0 -> "● ${acc.unreadCount} pesan baru"
                webViews.liveIds().contains(acc.id) -> "Aktif sekarang"
                acc.cookies.isNotEmpty() -> "Terlogin"
                else -> "Belum login"
            }, 15f, alpha = 235)
        st.gravity = Gravity.CENTER
        card.addView(st)
        store.quota[acc.id]?.planUsedPercent?.let {
            val q = ui.whiteLabel("Kuota gratis terpakai $it%", 14f, alpha = 220)
            q.gravity = Gravity.CENTER
            card.addView(ui.spacer(4)); card.addView(q)
        }
        card.addView(ui.spacer(18))
        val btnRow = ui.row()
        btnRow.addView(ui.whitePillButton("▲") { deckStep(-1) }, ui.lp(ui.wrap, end = 10))
        btnRow.addView(ui.whitePillButton("Buka akun ↗") { show(Screen.Account(acc.id)) },
            ui.lp(ui.wrap, end = 10))
        btnRow.addView(ui.whitePillButton("▼") { deckStep(1) }, ui.lp(ui.wrap))
        card.addView(btnRow)
        card.addView(ui.spacer(10))
        val hint = ui.whiteLabel(
            "Geser atas/bawah ganti akun · ketuk kartu untuk detail · ${deckIndex + 1}/${accounts.size}",
            12f, alpha = 210)
        hint.gravity = Gravity.CENTER
        card.addView(hint)
        var downY = 0f
        card.setOnTouchListener { _, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> { downY = event.y; true }
                android.view.MotionEvent.ACTION_UP -> {
                    val dy = event.y - downY
                    when {
                        dy < -60 -> deckStep(1)
                        dy > 60 -> deckStep(-1)
                        else -> accountDetail(acc)
                    }
                    true
                }
                else -> true
            }
        }
        return card
    }

    private fun deckStep(delta: Int) {
        deckIndex += delta
        try {
            val vibrator = getSystemService(android.os.Vibrator::class.java)
            vibrator?.vibrate(android.os.VibrationEffect.createOneShot(
                18, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) { }
        show(Screen.Dashboard)
    }

    private var pendingAvatarAccount: String? = null

    private fun accountDetail(acc: MuseAccount) {
        val inner = ui.column()
        inner.setPadding(ui.dp(20), ui.dp(18), ui.dp(20), ui.dp(8))
        val r = ui.row()
        r.addView(ui.avatarView(acc.name, acc.colorHex, acc.avatarFile, 56))
        val names = ui.column()
        names.addView(ui.label(acc.name, 19f, ui.text, true))
        names.addView(ui.mutedLabel(
            if (webViews.liveIds().contains(acc.id)) "Aktif sekarang" else "Navigasi utama", 14f))
        r.addView(names, ui.lp(0, weight = 1f, start = 12))
        r.addView(ui.chip(if (acc.cookies.isNotEmpty()) "● Login" else "○ Belum", false) { })
        inner.addView(r)
        inner.addView(ui.spacer(14))
        fun infoRow(label: String, value: String) {
            val row = ui.row()
            row.addView(ui.mutedLabel(label, 14f), ui.lp(0, weight = 1f))
            row.addView(ui.label(value, 14f, ui.text, true))
            inner.addView(row)
            inner.addView(ui.spacer(8))
        }
        infoRow("Status sesi",
            if (acc.cookies.isNotEmpty()) "Login terdeteksi" else "Belum terbaca")
        infoRow("Terakhir dibuka",
            acc.lastOpenedAt?.let { ui.relativeTime(it) } ?: "Belum dibuka")
        infoRow("Proxy wilayah",
            if (proxyManager.settings.enabled) "Aktif" else "Mati")
        val snap = store.quota[acc.id]
        if (snap?.planUsedPercent != null)
            infoRow("Kuota gratis", "terpakai ${snap.planUsedPercent}%")
        val dialog = AlertDialog.Builder(this).setView(inner).create()
        inner.addView(ui.spacer(6))
        val btnRow = ui.row()
        btnRow.addView(ui.button("Buka akun", primary = true) {
            dialog.dismiss(); show(Screen.Account(acc.id))
        }, ui.lp(0, weight = 1f, end = 8))
        btnRow.addView(ui.button("Ganti nama") {
            dialog.dismiss(); renameAccount(acc)
        }, ui.lp(0, weight = 1f, end = 8))
        btnRow.addView(ui.button("Hapus", dangerBtn = true) {
            dialog.dismiss()
            confirm("Hapus akun ${acc.name}?",
                "Akun dan sesi loginnya dihapus dari Multix. Akun Muse-nya sendiri tidak terhapus.",
                "Hapus") {
                deleteAccounts(setOf(acc.id))
                show(Screen.Dashboard)
            }
        }, ui.lp(0, weight = 1f))
        inner.addView(btnRow)
        inner.addView(ui.spacer(8))
        inner.addView(ui.button("Atur avatar") {
            dialog.dismiss(); pickAvatar(acc)
        })
        inner.addView(ui.spacer(8))
        inner.addView(ui.button("Tema kartu: ganti warna") {
            acc.cardTheme = (acc.cardTheme + 1) % 6
            store.saveAccounts()
            dialog.dismiss()
            toast("Tema kartu ${acc.name} diganti.")
            show(Screen.Dashboard)
        })
        dialog.show()
    }

    private fun pickAvatar(acc: MuseAccount) {
        pendingAvatarAccount = acc.id
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        try { startActivityForResult(intent, REQ_AVATAR_FILE) }
        catch (e: Exception) { toast("Tidak ada pemilih gambar di HP ini.") }
    }

    private fun saveAvatar(uri: Uri) {
        val id = pendingAvatarAccount ?: return
        pendingAvatarAccount = null
        val acc = store.account(id) ?: return
        try {
            val raw = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                ?: throw Exception("unreadable")
            val side = minOf(raw.width, raw.height)
            val square = Bitmap.createBitmap(raw, (raw.width - side) / 2, (raw.height - side) / 2, side, side)
            val scaled = Bitmap.createScaledBitmap(square, 256, 256, true)
            val dir = java.io.File(filesDir, "avatars").apply { mkdirs() }
            val fileName = "$id.jpg"
            java.io.File(dir, fileName).outputStream().use {
                scaled.compress(Bitmap.CompressFormat.JPEG, 88, it)
            }
            acc.avatarFile = fileName
            store.saveAccounts()
            toast("Avatar ${acc.name} diganti.")
            show(Screen.Dashboard)
        } catch (e: Exception) {
            toast("Gambar itu tidak bisa dibaca.")
        }
    }

    private fun groupsScreen(): View {
        val col = ui.column()
        col.addView(header("Muse Talk") { show(Screen.Dashboard) })
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel("One prompt to several accounts, answers side by side. Prompts go into each account's chat that is already open, like the Mac app — a group does not start new muse.ai chats. At most ${GroupEngine.MAX_CONCURRENT} accounts run at once; the rest queue."))
        col.addView(ui.spacer(14))
        col.addView(ui.button("+ Grup baru", primary = true) {
            if (store.accounts.isEmpty()) toast("Add at least one account first.")
            else show(Screen.GroupSettings(null))
        })
        col.addView(ui.spacer(16))
        if (store.groups.isEmpty()) col.addView(ui.mutedLabel("Belum ada grup. Buat grup pertama, isi anggotanya bebas."))
        for (group in store.groups) {
            val inner = ui.column()
            val r = ui.row()
            r.addView(ui.label(group.name.ifEmpty { "Group" }, 17f, ui.text, true), ui.lp(0, weight = 1f))
            r.addView(ui.chip(group.workflowMode.label, false) { show(Screen.Thread(group.id)) })
            inner.addView(r)
            inner.addView(ui.spacer(6))
            val names = group.members.mapNotNull { store.account(it.accountId)?.name }
            inner.addView(ui.mutedLabel(
                "${names.size} member(s)" + if (names.isNotEmpty()) ": " + names.joinToString(", ") else ""))
            inner.addView(ui.mutedLabel("${group.messages.size} message(s)" +
                if (engine.runningGroupId == group.id) " · round running…" else "", 12f))
            col.addView(ui.cardView(inner) { show(Screen.Thread(group.id)) })
            col.addView(ui.spacer(12))
        }
        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(24))
        return withBottomNav(ui.scroll(page), "Muse Talk")
    }

    private fun threadScreen(groupId: String): View {
        val group = store.group(groupId) ?: return groupsScreen()
        if (chipGroupId != groupId) {
            chipGroupId = groupId; chipTargets.clear(); chipAuto = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(ui.bg)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = ui.magentaBand(); setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(14))
        }
        bar.addView(ui.button("‹") { show(Screen.Groups) }, ui.lp(ui.wrap, end = 8))
        val titles = ui.column()
        titles.addView(ui.whiteLabel(group.name.ifEmpty { "Group" }, 17f, bold = true))
        titles.addView(ui.whiteLabel(
            "${group.workflowMode.label} · ${group.members.count { store.account(it.accountId) != null }} members · max ${GroupEngine.MAX_CONCURRENT} at once", 11f, alpha = 220))
        bar.addView(titles, ui.lp(0, weight = 1f))
        bar.addView(ui.button("Settings") { show(Screen.GroupSettings(groupId)) }, ui.lp(ui.wrap))
        col.addView(bar)

        val messages = ui.column()
        messages.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
        threadMessages = messages
        val scroll = ScrollView(this).apply { addView(messages); isFillViewport = true }
        threadScroll = scroll
        col.addView(scroll, LinearLayout.LayoutParams(ui.match, 0, 1f))

        val chips = ui.row()
        threadChips = chips
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(2))
            addView(chips)
        }
        col.addView(chipScroll)

        val attachRow = ui.row()
        attachRow.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), 0)
        threadAttachRow = attachRow
        col.addView(attachRow)

        val composer = ui.input("Message…  @all, @name, or @Muse", multiline = true, minLines = 2)
        threadComposer = composer
        val inputRow = ui.row()
        inputRow.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(4))
        inputRow.addView(ui.button("@") { mentionPicker(groupId) }, ui.lp(ui.wrap, end = 8))
        inputRow.addView(ui.button("📎") { pickAttachment() }, ui.lp(ui.wrap, end = 8))
        inputRow.addView(composer, ui.lp(0, weight = 1f))
        col.addView(inputRow)

        val actions = ui.row()
        actions.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(14))
        threadActions = actions
        col.addView(actions)

        updateThread(groupId, scrollToBottom = true)
        return col
    }

    private fun updateThread(groupId: String, scrollToBottom: Boolean = false) {
        val group = store.group(groupId) ?: return
        val messages = threadMessages ?: return
        messages.removeAllViews()
        if (group.messages.isEmpty()) {
            messages.addView(ui.mutedLabel(
                "No rounds yet. Write a prompt below. No mention sends to everyone; @name picks members, @Muse picks the account with the healthiest quota."))
        }
        for (m in group.messages) {
            messages.addView(messageView(groupId, m))
            messages.addView(ui.spacer(10))
        }
        // Chips: targets used only when the text names nobody (iOS rule).
        threadChips?.let { chips ->
            chips.removeAllViews()
            chips.addView(ui.chip("@Muse auto", chipAuto) {
                chipAuto = !chipAuto; if (chipAuto) chipTargets.clear(); updateThread(groupId)
            }, ui.lp(ui.wrap, end = 6))
            for (member in group.members) {
                val acc = store.account(member.accountId) ?: continue
                chips.addView(ui.chip(acc.name, acc.id in chipTargets) {
                    if (acc.id in chipTargets) chipTargets.remove(acc.id) else chipTargets.add(acc.id)
                    chipAuto = false; updateThread(groupId)
                }, ui.lp(ui.wrap, end = 6))
            }
        }
        threadAttachRow?.let { row ->
            row.removeAllViews()
            pendingAttachment?.let { att ->
                row.addView(ui.chip("📎 ${att.name} · ${FileLogic.formatSize(att.sizeBytes)}  ✕", true) {
                    pendingAttachment = null; updateThread(groupId)
                }, ui.lp(ui.wrap))
            }
        }
        threadActions?.let { actions ->
            actions.removeAllViews()
            if (engine.isRunning) {
                actions.addView(ui.button("Cancel round", dangerBtn = true) { engine.cancel() },
                    ui.lp(0, weight = 1f))
            } else {
                actions.addView(ui.button("Send", primary = true) {
                    val text = threadComposer?.text?.toString() ?: ""
                    val refusal = engine.send(
                        groupId, text, chipTargets.toList(), chipAuto, pendingAttachment)
                    if (refusal != null) alert("Not sent", refusal)
                    else {
                        threadComposer?.setText("")
                        pendingAttachment = null
                        updateThread(groupId, scrollToBottom = true)
                    }
                }, ui.lp(0, weight = 1f))
            }
        }
        if (scrollToBottom || engine.isRunning) {
            threadScroll?.post { threadScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun messageView(groupId: String, m: GroupChatMessage): View {
        val inner = ui.column()
        val r = ui.row()
        if (m.isUser) {
            r.addView(ui.label("Me", 14f, ui.accent, true), ui.lp(0, weight = 1f))
        } else {
            r.addView(ui.avatar(m.senderName, m.colorHex ?: "#ED005A", 30))
            var head = "  " + m.senderName
            m.stageLabel?.let { head += " · $it" }
            if (m.autoRouted) head += " · @Muse"
            r.addView(ui.label(head, 14f, ui.text, true), ui.lp(0, weight = 1f))
            val statusColor = when (m.status) {
                GroupChatStatus.DONE -> ui.muted
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN,
                GroupChatStatus.TIMED_OUT -> ui.danger
                else -> ui.accent
            }
            r.addView(ui.label(m.status.label, 12f, statusColor, true))
        }
        inner.addView(r)
        val progress = engine.progressByMessage[m.id]
        for (attName in m.attachments) {
            inner.addView(ui.spacer(6))
            inner.addView(ui.label("📎 $attName", 14f, ui.accent, true))
        }
        if (m.content.isNotEmpty()) {
            inner.addView(ui.spacer(6))
            inner.addView(ui.label(m.content, 14f).apply { setTextIsSelectable(true) })
        } else if (!m.isUser && !m.status.isTerminal) {
            inner.addView(ui.spacer(6))
            inner.addView(ui.mutedLabel(progress ?: when (m.status) {
                GroupChatStatus.QUEUED -> "Queued — starts when a slot frees up."
                else -> "Working…"
            }, 13f))
        }
        m.error?.let {
            inner.addView(ui.spacer(6))
            inner.addView(ui.label(it, 13f, ui.danger))
        }
        // Links in a reply: open them inside that account's own page,
        // so login cookies apply and downloads are caught by the app.
        if (!m.isUser && m.accountId != null && store.account(m.accountId) != null) {
            for (url in FileLogic.extractUrls(m.content)) {
                inner.addView(ui.spacer(8))
                inner.addView(ui.button("⬇ Buka / download link") {
                    val acc = store.account(m.accountId) ?: return@button
                    webViews.webView(acc).loadUrl(url)
                    show(Screen.Account(acc.id))
                })
            }
        }
        val card = ui.cardView(inner)
        card.setOnLongClickListener { messageMenu(groupId, m); true }
        if (!m.isUser && m.status in listOf(
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN, GroupChatStatus.TIMED_OUT)
        ) {
            val wrapCol = ui.column()
            wrapCol.addView(card)
            wrapCol.addView(ui.spacer(6))
            val r2 = ui.row()
            r2.addView(ui.button("Retry") {
                engine.retry(groupId, m.id)?.let { alert("Not retried", it) }
            }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Open account") {
                m.accountId?.let { if (store.account(it) != null) show(Screen.Account(it)) }
            }, ui.lp(0, weight = 1f))
            wrapCol.addView(r2)
            return wrapCol
        }
        return card
    }

    private fun messageMenu(groupId: String, m: GroupChatMessage) {
        val options = mutableListOf("Balas kutipan", "Copy text")
        if (!m.isUser && store.account(m.accountId) != null) options.add("Continue in account")
        if (!m.isUser && m.status in listOf(
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN, GroupChatStatus.TIMED_OUT)
        ) options.add("Retry")
        AlertDialog.Builder(this).setTitle(m.senderName.ifEmpty { "Message" })
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Balas kutipan" -> {
                        val composer = threadComposer ?: return@setItems
                        val quote = m.content.lineSequence().firstOrNull()?.take(120) ?: ""
                        val mention = if (m.isUser) "" else "@" + m.senderName + " "
                        composer.setText("> $quote\n$mention")
                        composer.setSelection(composer.text.length)
                        composer.requestFocus()
                    }
                    "Copy text" -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Muse Switcher", m.content))
                        toast("Copied.")
                    }
                    "Continue in account" -> m.accountId?.let { show(Screen.Account(it)) }
                    "Retry" -> engine.retry(groupId, m.id)?.let { alert("Not retried", it) }
                }
            }.show()
    }

    private fun mentionPicker(groupId: String) {
        val group = store.group(groupId) ?: return
        val options = mutableListOf("@all — everyone", "@Muse — healthiest quota")
        val tokens = mutableListOf("@all ", "@Muse ")
        for (member in group.members) {
            val acc = store.account(member.accountId) ?: continue
            options.add("@" + acc.name); tokens.add("@" + acc.name + " ")
        }
        AlertDialog.Builder(this).setTitle("Mention")
            .setItems(options.toTypedArray()) { _, which ->
                val composer = threadComposer ?: return@setItems
                val at = composer.selectionStart.coerceAtLeast(0)
                composer.text.insert(at, tokens[which])
                composer.requestFocus()
            }.show()
    }

    // ---- Group settings: members, roles, context, skills, mode ----

    private fun groupSettingsScreen(groupId: String?): View {
        val existing = groupId?.let { store.group(it) }
        val group = existing ?: GroupChatGroup()
        val col = ui.column()
        col.addView(header(if (existing == null) "New group" else "Group settings") {
            if (existing != null) show(Screen.Thread(group.id)) else show(Screen.Groups)
        })
        col.addView(ui.spacer(14))
        val nameInput = ui.input("Group name", group.name)
        col.addView(nameInput)
        col.addView(ui.spacer(18))
        col.addView(ui.label("Workflow", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("Parallel: everyone answers the same prompt. Review: draft, cross-review, final synthesis. A2A relay: members can hand off to each other by @mention."))
        col.addView(ui.spacer(8))
        var mode = group.workflowMode
        val modeRow = ui.row()
        fun drawModes() {
            modeRow.removeAllViews()
            for (m in GroupWorkflowMode.values()) {
                modeRow.addView(ui.chip(m.label, mode == m) { mode = m; drawModes() },
                    ui.lp(ui.wrap, end = 6))
            }
        }
        drawModes()
        col.addView(modeRow)
        col.addView(ui.spacer(10))
        var hops = group.maxRelayHops
        val hopRow = ui.row()
        fun drawHops() {
            hopRow.removeAllViews()
            hopRow.addView(ui.mutedLabel("A2A hops:  "), ui.lp(ui.wrap))
            for (h in 1..3) {
                hopRow.addView(ui.chip(h.toString(), hops == h) { hops = h; drawHops() },
                    ui.lp(ui.wrap, end = 6))
            }
        }
        drawHops()
        col.addView(hopRow)

        col.addView(ui.spacer(18))
        col.addView(ui.label("Members", 16f, ui.text, true))
        col.addView(ui.mutedLabel("No upper limit — but every member is a full desktop muse.ai, run in waves of ${GroupEngine.MAX_CONCURRENT}, and every account spends its own quota. Two to five is the sweet spot on a phone.", 12f))
        col.addView(ui.spacer(8))
        val memberBoxes = mutableListOf<Triple<MuseAccount, android.widget.CheckBox, EditText>>()
        for (acc in store.accounts) {
            val member = group.members.firstOrNull { it.accountId == acc.id }
            val box = ui.check(acc.name, member != null)
            val role = ui.input("Role (optional, e.g. skeptical reviewer)", member?.role ?: "")
            col.addView(box)
            col.addView(role)
            col.addView(ui.spacer(8))
            memberBoxes.add(Triple(acc, box, role))
        }

        col.addView(ui.spacer(10))
        col.addView(ui.label("Shared context", 16f, ui.text, true))
        col.addView(ui.mutedLabel("Sent with a member's first turn (and again when it changes). Up to 8000 characters.", 12f))
        col.addView(ui.spacer(8))
        val contextInput = ui.input("What this group should know…", group.sharedContext,
            multiline = true, minLines = 4)
        col.addView(contextInput)

        col.addView(ui.spacer(18))
        col.addView(ui.label("Skills (this group)", 16f, ui.text, true))
        col.addView(ui.mutedLabel("Manual snippets shared with the group, like iOS — there is no skill library on the phone yet.", 12f))
        col.addView(ui.spacer(8))
        val skillsCol = ui.column()
        col.addView(skillsCol)
        fun drawSkills() {
            skillsCol.removeAllViews()
            for (skill in group.skills) {
                val r = ui.row()
                val box = ui.check(skill.name.ifEmpty { "Skill" }, skill.enabled)
                box.setOnCheckedChangeListener { _, checked -> skill.enabled = checked }
                r.addView(box, ui.lp(0, weight = 1f))
                r.addView(ui.button("Edit") { editSkill(skill) { drawSkills() } }, ui.lp(ui.wrap, end = 6))
                r.addView(ui.button("✕", dangerBtn = true) {
                    group.skills.remove(skill); drawSkills()
                }, ui.lp(ui.wrap))
                skillsCol.addView(r)
                skillsCol.addView(ui.spacer(6))
            }
            if (group.skills.isEmpty()) skillsCol.addView(ui.mutedLabel("No skills yet."))
        }
        drawSkills()
        col.addView(ui.spacer(6))
        col.addView(ui.button("+ Add skill") {
            val skill = GroupSharedSkill()
            editSkill(skill) {
                if (skill.name.isNotEmpty() || skill.content.isNotEmpty()) group.skills.add(skill)
                drawSkills()
            }
        })

        col.addView(ui.spacer(22))
        col.addView(ui.button(if (existing == null) "Create group" else "Save", primary = true) {
            val members = memberBoxes.filter { it.second.isChecked }.map {
                GroupChatMember(it.first.id, it.third.text.toString().trim().ifEmpty { null })
            }
            if (members.isEmpty()) { toast("Pick at least one member."); return@button }
            group.name = nameInput.text.toString().trim().ifEmpty { "Group" }
            group.workflowMode = mode
            group.maxRelayHops = hops.coerceIn(1, 3)
            group.members = members.toMutableList()
            group.sharedContext = contextInput.text.toString().take(8000)
            if (existing == null) store.groups.add(group)
            store.saveGroups()
            engine.invalidateKnowledge(group.id)
            show(Screen.Thread(group.id))
        })

        if (existing != null) {
            col.addView(ui.spacer(22))
            col.addView(ui.button("Add last round summary to shared context") {
                val summary = GroupLogic.summarizeLatestRound(group.messages)
                if (summary == null) toast("No finished round to summarize yet.")
                else {
                    group.sharedContext =
                        (group.sharedContext.trim() + "\n\n" + summary).trim().take(8000)
                    store.saveGroups(); engine.invalidateKnowledge(group.id)
                    toast("Summary added. Members get it on the next round.")
                    show(Screen.GroupSettings(group.id))
                }
            })
            col.addView(ui.spacer(10))
            col.addView(ui.button("New topic (clear messages)") {
                confirm("Clear this group's messages?",
                    "“${group.name}” starts over: its messages here are cleared and every member is re-briefed on the next send. Members, roles and skills stay. Nothing is deleted inside the accounts' own muse.ai chats.",
                    "Clear") {
                    group.messages.clear(); store.saveGroups()
                    engine.invalidateKnowledge(group.id)
                    show(Screen.Thread(group.id))
                }
            })
            col.addView(ui.spacer(10))
            col.addView(ui.button("Delete group", dangerBtn = true) {
                confirm("Delete “${group.name}”?",
                    "The group and its whole message history (${group.messages.size} message(s)), shared context and skills are removed from this phone. The accounts themselves, and the chats inside muse.ai, are untouched. This cannot be undone.",
                    "Delete") {
                    store.groups.remove(group); store.saveGroups()
                    show(Screen.Groups)
                }
            })
        }
        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    private fun editSkill(skill: GroupSharedSkill, done: () -> Unit) {
        val name = ui.input("Skill name", skill.name)
        val desc = ui.input("Description (optional)", skill.description)
        val content = ui.input("Skill content…", skill.content, multiline = true, minLines = 5)
        val box = ui.column(name, ui.spacer(10), desc, ui.spacer(10), content)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        val scroll = ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this).setTitle("Skill").setView(scroll)
            .setNegativeButton("Cancel") { _, _ -> done() }
            .setPositiveButton("Save") { _, _ ->
                skill.name = name.text.toString().trim()
                skill.description = desc.text.toString().trim()
                skill.content = content.text.toString()
                done()
            }.show()
    }
}
