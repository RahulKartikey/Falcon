package dev.falcon.app

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.method.DigitsKeyListener
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

class MainActivity : Activity(), DownloadRepository.Listener, AppUpdater.Listener {

    private enum class RecentFilter(val label: String) {
        ALL("All"),
        VIDEO("Video"),
        AUDIO("Audio"),
        PHOTO("Photos")
    }

    private enum class BatchPreset(val label: String, val kind: MediaKind, val sortSpec: String, val audioFmt: String) {
        BEST("Best", MediaKind.VIDEO, "res,ext:mp4:m4a", ""),
        P1080("1080p", MediaKind.VIDEO, "res:1080,vcodec:h264,ext:mp4:m4a", ""),
        P720("720p", MediaKind.VIDEO, "res:720,vcodec:h264,ext:mp4:m4a", ""),
        MP3("MP3", MediaKind.AUDIO, "", "mp3")
    }

    private lateinit var prefs: Prefs
    private lateinit var palette: ThemePalette
    private lateinit var drawerHost: DrawerHostView

    // Header
    private lateinit var statusPill: TextView

    // Drawer live labels
    private lateinit var drawerUpdateSubtitle: TextView
    private lateinit var drawerIgAccountSubtitle: TextView
    private lateinit var drawerYtAccountSubtitle: TextView
    private val drawerPresetUpdaters = mutableListOf<() -> Unit>()

    // App Update Card
    private lateinit var appUpdateCard: LinearLayout
    private lateinit var appUpdateTitle: TextView
    private lateinit var appUpdateMeta: TextView
    private lateinit var appUpdateAction: TextView
    private lateinit var appUpdateDismiss: ImageView
    private lateinit var appUpdateBar: PillProgressBarView

    // Link Input Card
    private lateinit var clipboardChipRow: LinearLayout
    private lateinit var clipboardChipText: TextView
    private var detectedClipboardUrl: String? = null
    private lateinit var urlInput: EditText
    private lateinit var clearUrlBtn: ImageView
    private lateinit var fetchBtnLabel: TextView
    private lateinit var fetchProgressBar: PillProgressBarView
    private var legacyStorageRow: View? = null

    // Dynamic Media Preview Card (shown ONLY after fetching a link / pasting batch links!)
    private lateinit var previewCard: LinearLayout
    private lateinit var previewThumbImg: ImageView
    private lateinit var previewThumbFallback: ImageView
    private lateinit var previewTitleText: TextView
    private lateinit var previewSubText: TextView
    private lateinit var previewSaveThumbBtn: TextView
    private lateinit var playlistChoiceRow: LinearLayout
    private lateinit var mediaTabsRow: LinearLayout
    private lateinit var optionsGridContainer: LinearLayout
    private lateinit var extrasRow: LinearLayout
    private lateinit var trimChipBtn: TextView
    private lateinit var ccChipBtn: TextView
    private lateinit var trimInputsRow: LinearLayout
    private lateinit var trimStartInput: EditText
    private lateinit var trimEndInput: EditText

    // Carousel / Photo section
    private lateinit var carouselSection: LinearLayout
    private lateinit var carouselCountLabel: TextView
    private lateinit var carouselSelectAllBtn: TextView
    private lateinit var carouselStripContainer: LinearLayout
    private lateinit var carouselDownloadBtn: TextView

    // Playlist / Multi-URL Batch Checklist section
    private lateinit var playlistSection: LinearLayout
    private lateinit var playlistCountLabel: TextView
    private lateinit var playlistSelectAllBtn: TextView
    private lateinit var playlistListContainer: LinearLayout
    private lateinit var playlistDownloadBtn: TextView
    private var selectedBatchPreset = BatchPreset.P1080
    private val batchPresetUpdaters = mutableListOf<() -> Unit>()

    // Login Prompt section (e.g., Instagram Stories when user hasn't signed in locally)
    private lateinit var loginPromptSection: LinearLayout
    private lateinit var loginPromptText: TextView
    private lateinit var loginPromptBtn: TextView

    private var currentInspected: InspectedMedia? = null
    private var previewTabIsAudio = false
    private var downloadPlaylistSelected = false
    private var trimExpanded = false
    private var subtitlesSelected = false
    private val previewTabUpdaters = mutableListOf<() -> Unit>()
    private val playlistToggleUpdaters = mutableListOf<() -> Unit>()
    private val carouselSlideThumbViews = HashMap<Int, ImageView>()
    private var activeGalleryRefresh: ((Int, String) -> Unit)? = null

    // Active / Paused Download Card
    private lateinit var activeCard: LinearLayout
    private lateinit var activeThumbImage: ImageView
    private lateinit var activeThumbFallback: ImageView
    private lateinit var activeTitleText: TextView
    private lateinit var activeBadgeText: TextView
    private lateinit var activeQueueChip: TextView
    private lateinit var activeProgressBar: PillProgressBarView
    private lateinit var activeStatsText: TextView
    private lateinit var activePauseResumeBtn: TextView
    private var lastActiveThumbPath: String? = null

    // Recent Downloads Card
    private lateinit var recentHeaderTitle: TextView
    private lateinit var recentCountBadge: TextView
    private lateinit var recentSelectBtn: TextView
    private lateinit var recentSelectAllBtn: TextView
    private lateinit var recentDoneBtn: TextView
    private lateinit var recentSelectionBar: LinearLayout
    private lateinit var recentBulkShareBtn: LinearLayout
    private lateinit var recentBulkLinksBtn: LinearLayout
    private lateinit var recentBulkDeleteBtn: LinearLayout
    private lateinit var recentFilterBar: LinearLayout
    private lateinit var recentEmptyText: TextView
    private lateinit var recentListContainer: LinearLayout
    private var activeFilter = RecentFilter.ALL
    private var recentSelectionMode = false
    private val selectedRecentIds = LinkedHashSet<String>()
    private val filterUpdaters = mutableListOf<() -> Unit>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        palette = ThemePalette.of(this)
        DownloadRepository.ensureLoaded(this)

        setContentView(buildContent())
        UiKit.configureSystemBars(window, palette)

        refreshDrawerPresets()
        refreshAccountSubtitles()
        onEngineChanged(DownloadRepository.engineState)
        onActiveChanged(DownloadRepository.activeDownload)
        onRecentsChanged(DownloadRepository.recentDownloads)
        onAppUpdateChanged(AppUpdater.state)
        refreshLegacyPermissionRow()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        DownloadRepository.addListener(this)
        AppUpdater.addListener(this)
        onEngineChanged(DownloadRepository.engineState)
        onActiveChanged(DownloadRepository.activeDownload)
        onRecentsChanged(DownloadRepository.recentDownloads)
        onAppUpdateChanged(AppUpdater.state)
    }

    override fun onStop() {
        DownloadRepository.removeListener(this)
        AppUpdater.removeListener(this)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshLegacyPermissionRow()
        refreshAccountSubtitles()
        FalconApp.checkUpdatesOnForeground(this)
        AppUpdater.resumePendingInstallIfPermitted(this)
        AppUpdater.checkIfDue(this)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            checkClipboardForUrl()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_COOKIE_LOGIN && resultCode == RESULT_OK) {
            refreshAccountSubtitles()
            val cur = currentInspected
            if (cur?.requiresLoginSite != null && CookieStore.hasCookies(this, cur.requiresLoginSite)) {
                startFetchForUrl(cur.url)
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            checkClipboardForUrl()
            window.decorView.postDelayed({
                if (!isFinishing && !isDestroyed && hasWindowFocus()) {
                    checkClipboardForUrl()
                }
            }, 140L)
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (::drawerHost.isInitialized && drawerHost.isDrawerOpen()) {
            drawerHost.close()
            return
        }
        if (recentSelectionMode) {
            exitRecentSelectionMode()
            return
        }
        if (currentInspected != null) {
            dismissPreview()
            return
        }
        super.onBackPressed()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LEGACY_STORAGE) refreshLegacyPermissionRow()
    }

    private fun handleIncomingIntent(intent: Intent) {
        val prefill = intent.getStringExtra(EXTRA_PREFILL_URL)
        if (!prefill.isNullOrBlank()) {
            urlInput.setText(prefill)
            urlInput.setSelection(prefill.length)
            clipboardChipRow.visibility = View.GONE
            triggerFetchFromInput()
            return
        }
        if (intent.action == ACTION_FROM_TILE) {
            window.decorView.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    val clip = readClipboardRaw()
                    val urls = UrlExtractor.extractAll(clip)
                    if (urls.isNotEmpty()) {
                        val filled = if (urls.size > 1) urls.joinToString("\n") else urls.first()
                        urlInput.setText(filled)
                        urlInput.setSelection(filled.length)
                        clipboardChipRow.visibility = View.GONE
                        triggerFetchFromInput()
                    }
                }
            }, 180L)
        }
    }

    // --- UI Construction ---

    private fun buildContent(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.pageBg)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val hPad = dp(18f)

        // 1. Pinned Top Header: 2-line minimal menu + custom Dark/Light 'falcon' wordmark + status pill
        val headerWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(hPad, dp(10f), hPad, 0)
            addView(buildHeader())
        }
        outer.addView(headerWrap)

        // 2. Smooth zero-bounce vertical ScrollView with isFillViewport so:
        //    - When content fits on screen (normal idle state), ZERO accidental scrolling or bounce!
        //    - When Preview Card (Playlist checklist / 6 resolutions + Trim) + Active Card stack,
        //      NOTHING ever clips off-screen!
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(hPad, 0, hPad, dp(14f))
        }
        body.addView(buildAppUpdateCard())
        body.addView(buildLinkInputCard())
        body.addView(buildMediaPreviewCard())
        body.addView(buildActiveDownloadCard())
        body.addView(buildRecentDownloadsCard())

        scroll.addView(body)
        outer.addView(scroll)

        drawerHost = DrawerHostView(
            context = this,
            palette = palette,
            contentView = outer,
            drawerContent = buildDrawerContent(),
            onBeforeOpen = { hideKeyboard() }
        )
        drawerHost.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                outer.setPadding(sys.left, sys.top, sys.right, sys.bottom)
                drawerHost.applyDrawerInsets(sys.left, sys.top, sys.bottom)
            } else {
                @Suppress("DEPRECATION")
                val l = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                val t = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                val r = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                val b = insets.systemWindowInsetBottom
                outer.setPadding(l, t, r, b)
                drawerHost.applyDrawerInsets(l, t, b)
            }
            insets
        }
        return drawerHost
    }

    private fun buildHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2f), dp(2f), dp(12f))
        }

        val menuBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_menu)
            setColorFilter(palette.textSecondary)
            val p = dp(6f)
            setPadding(dp(2f), p, dp(8f), p)
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f)).apply {
                marginEnd = dp(4f)
            }
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                drawerHost.open()
            }
        }

        // Custom transparent Dark/Light 'falcon' wordmark — zero redundant square icon!
        val wordmark = ImageView(this).apply {
            setImageResource(R.drawable.ic_falcon_wordmark)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_START
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(29f))
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        statusPill = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(11f), dp(5f), dp(11f), dp(5f))
            UiKit.attachPressScale(this, 0.95f)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.CLICK)
                triggerUnifiedUpdateCheck()
            }
        }

        row.addView(menuBtn)
        row.addView(wordmark)
        row.addView(spacer)
        row.addView(statusPill)
        return row
    }

    private fun buildDrawerContent(): View {
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(24f), dp(20f), dp(18f))
        }

        // Clean flagship brand header: falcon wordmark + subtle version only (zero extra tagline clutter!)
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, dp(2f), 0, dp(14f))
        }
        brandRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_falcon_wordmark)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_START
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30f))
        })
        brandRow.addView(TextView(this).apply {
            text = "v${AppUpdater.installedVersionName(this@MainActivity)}"
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            fontFeatureSettings = "tnum"
            setPadding(dp(8f), 0, 0, dp(3f))
        })
        col.addView(brandRow)

        col.addView(UiKit.makeDivider(this, palette, bottomMargin = 10f))

        // Preferences
        col.addView(drawerSectionTitle("PREFERENCES"))
        col.addView(makeDrawerSwitchRow("Auto-download on Share", prefs.autoDownloadOnShare) {
            prefs.autoDownloadOnShare = it
        })
        col.addView(drawerMiniLabel("Quick / Share quality"))
        col.addView(
            UiKit.makeSegmentedControl(
                context = this,
                palette = palette,
                options = Prefs.SharePreset.entries.map { it.label },
                isSelected = { idx -> prefs.sharePreset.id == idx },
                onSelect = { idx ->
                    prefs.sharePreset = Prefs.SharePreset.fromId(idx)
                    refreshDrawerPresets()
                },
                registry = drawerPresetUpdaters
            ).apply {
                (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(8f)
            }
        )
        col.addView(makeDrawerSwitchRow("Skip YouTube sponsors", prefs.skipSponsors) {
            prefs.skipSponsors = it
        })
        col.addView(makeDrawerSwitchRow("Audio cover art & tags", prefs.embedAudioCover) {
            prefs.embedAudioCover = it
        })

        col.addView(UiKit.makeDivider(this, palette, topMargin = 8f, bottomMargin = 10f))

        // Optional Local Accounts (Seal-style WebView Cookies for Stories / Highlights / Age-Restricted)
        col.addView(drawerSectionTitle("ACCOUNTS (LOCAL COOKIES)"))

        val igAcct = makeDrawerActionRow("Instagram", "Sign in for Stories & Highlights") {
            drawerHost.close()
            CookieLoginActivity.launchForResult(this, CookieStore.Site.INSTAGRAM, REQ_COOKIE_LOGIN)
        }
        drawerIgAccountSubtitle = igAcct.second
        col.addView(igAcct.first)

        val ytAcct = makeDrawerActionRow("YouTube", "Optional · Age-restricted videos") {
            drawerHost.close()
            CookieLoginActivity.launchForResult(this, CookieStore.Site.YOUTUBE, REQ_COOKIE_LOGIN)
        }
        drawerYtAccountSubtitle = ytAcct.second
        col.addView(ytAcct.first)

        col.addView(UiKit.makeDivider(this, palette, topMargin = 8f, bottomMargin = 10f))

        // Single Unified Updates row (app + background core combined cleanly — zero technical jargon!)
        val updateItem = makeDrawerActionRow("Updates", "Up to date · v${AppUpdater.installedVersionName(this)}") {
            drawerHost.close()
            triggerUnifiedUpdateCheck()
        }
        drawerUpdateSubtitle = updateItem.second
        col.addView(updateItem.first)

        col.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })

        col.addView(UiKit.makeDivider(this, palette, topMargin = 10f, bottomMargin = 14f))

        // Clean centered GitHub icon + Made with ♥ footer (no repo URL text, no License clutter!)
        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(2f))
        }
        footerRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_github)
            setColorFilter(palette.textSecondary)
            background = UiKit.pillBg(this@MainActivity, palette.segmentBg, 999f)
            val p = dp(7f)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(dp(32f), dp(32f)).apply { marginEnd = dp(10f) }
            UiKit.attachPressScale(this, 0.90f)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                drawerHost.close()
                openExternalUrl("https://github.com/RahulKartikey/Falcon")
            }
        })
        footerRow.addView(buildDrawerFooterCredit())
        col.addView(footerRow)

        scroll.addView(col)
        return scroll
    }

    private fun buildAppUpdateCard(): View {
        appUpdateCard = UiKit.makeCard(this, palette, padVertical = 10f).apply {
            visibility = View.GONE
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
        }
        appUpdateTitle = TextView(this).apply {
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        appUpdateMeta = TextView(this).apply {
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(appUpdateTitle)
        col.addView(appUpdateMeta)

        appUpdateAction = TextView(this).apply {
            text = "Update"
            setTextColor(palette.onAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.accentButtonBg(this@MainActivity, palette, 10f)
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            UiKit.attachPressScale(this, 0.95f)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.CLICK)
                AppUpdater.startDownloadOrInstall(this@MainActivity)
            }
        }

        appUpdateDismiss = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(palette.textSecondary)
            val p = dp(5f)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { marginStart = dp(4f) }
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                AppUpdater.dismissCurrent(this@MainActivity)
            }
        }

        row.addView(col)
        row.addView(appUpdateAction)
        row.addView(appUpdateDismiss)
        appUpdateCard.addView(row)

        appUpdateBar = PillProgressBarView(this, palette.trackBg, palette.accent, 7f).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12f)).apply {
                topMargin = dp(8f)
            }
        }
        appUpdateCard.addView(appUpdateBar)
        return appUpdateCard
    }

    private fun buildLinkInputCard(): View {
        val card = UiKit.makeCard(this, palette, padVertical = 12f)

        clipboardChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.pillBg(this@MainActivity, palette.accentSoft, 10f)
            setPadding(dp(10f), dp(5.5f), dp(6f), dp(5.5f))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(9f) }
        }
        clipboardChipRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_link)
            setColorFilter(palette.accent)
            layoutParams = LinearLayout.LayoutParams(dp(14f), dp(14f)).apply { marginEnd = dp(7f) }
        })
        clipboardChipText = TextView(this).apply {
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val url = detectedClipboardUrl ?: return@setOnClickListener
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                urlInput.setText(url)
                urlInput.setSelection(url.length)
                clipboardChipRow.visibility = View.GONE
                triggerFetchFromInput()
            }
        }
        clipboardChipRow.addView(clipboardChipText)
        clipboardChipRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(palette.accent)
            val p = dp(4f)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(dp(24f), dp(24f))
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                prefs.lastDismissedClipboardUrl = detectedClipboardUrl
                clipboardChipRow.visibility = View.GONE
            }
        })
        card.addView(clipboardChipRow)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val fieldBoxBg = UiKit.borderedRoundedBg(this@MainActivity, palette.inputBg, palette.inputBorder, 12f)
        val fieldBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = fieldBoxBg
            setPadding(dp(12f), 0, dp(6f), 0)
            minimumHeight = dp(43f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
        }

        // Supports single URL cleanly OR multi-URL paste for instant Batch downloads!
        urlInput = EditText(this).apply {
            hint = "Paste link(s) — video, reel, photo, playlist…"
            setHintTextColor(palette.textSecondary)
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            background = null
            maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(0, dp(10f), dp(4f), dp(10f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnFocusChangeListener { _, hasFocus ->
                val strokePx = if (hasFocus) dp(1.25f).coerceAtLeast(1) else dp(1f).coerceAtLeast(1)
                fieldBoxBg.setStroke(strokePx, if (hasFocus) palette.accent else palette.inputBorder)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                    triggerFetchFromInput()
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    clearUrlBtn.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                }
            })
        }

        clearUrlBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(palette.textSecondary)
            val p = dp(6f)
            setPadding(p, p, p, p)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(28f), dp(28f))
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                urlInput.setText("")
                dismissPreview()
                checkClipboardForUrl()
            }
        }
        fieldBox.addView(urlInput)
        fieldBox.addView(clearUrlBtn)

        val pasteBtn = TextView(this).apply {
            text = "Paste"
            gravity = Gravity.CENTER
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.pillBg(this@MainActivity, palette.accentSoft, 12f)
            setPadding(dp(14f), 0, dp(14f), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(43f))
            UiKit.attachPressScale(this, 0.95f)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                pasteAndFetch()
            }
        }

        inputRow.addView(fieldBox)
        inputRow.addView(pasteBtn)
        card.addView(inputRow)

        // Primary Fetch Formats + Secondary Quick 1-Tap Download (skip fetch wait when desired!)
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(43f)).apply {
                topMargin = dp(9f)
            }
        }

        val fetchBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = UiKit.accentButtonBg(this@MainActivity, palette, 13f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                marginEnd = dp(8f)
            }
            UiKit.attachPressScale(this, 0.98f)
            setOnClickListener { triggerFetchFromInput() }
        }
        fetchBtn.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_download)
            setColorFilter(palette.onAccent)
            layoutParams = LinearLayout.LayoutParams(dp(17f), dp(17f)).apply { marginEnd = dp(7f) }
        })
        fetchBtnLabel = TextView(this).apply {
            text = "Fetch Formats"
            setTextColor(palette.onAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        fetchBtn.addView(fetchBtnLabel)

        val quickBtn = TextView(this).apply {
            text = "Quick"
            gravity = Gravity.CENTER
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.borderedRoundedBg(this@MainActivity, palette.inputBg, palette.inputBorder, 13f)
            setPadding(dp(16f), 0, dp(16f), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
            UiKit.attachPressScale(this, 0.95f)
            setOnClickListener { triggerQuickDownload() }
            setOnLongClickListener {
                Toast.makeText(
                    this@MainActivity,
                    "Instant download (${prefs.sharePreset.label}) — change preset in Drawer",
                    Toast.LENGTH_SHORT
                ).show()
                true
            }
        }

        actionsRow.addView(fetchBtn)
        actionsRow.addView(quickBtn)
        card.addView(actionsRow)

        fetchProgressBar = PillProgressBarView(this, palette.trackBg, palette.accent, 6.5f).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12f)).apply {
                topMargin = dp(9f)
            }
        }
        card.addView(fetchProgressBar)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2f), dp(9f), dp(2f), 0)
                setOnClickListener {
                    Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                    requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_LEGACY_STORAGE)
                }
                addView(TextView(context).apply {
                    text = "Storage access (Gallery save)"
                    setTextColor(palette.warning)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(TextView(context).apply {
                    text = "Allow"
                    setTextColor(palette.accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
            }
            legacyStorageRow = row
            card.addView(row)
        }

        return card
    }

    private fun buildMediaPreviewCard(): View {
        previewCard = UiKit.makeCard(this, palette, padVertical = 12f).apply {
            visibility = View.GONE
        }

        // Top meta row
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val thumbBox = FrameLayout(this).apply {
            background = UiKit.pillBg(this@MainActivity, palette.accentSoft, 11f)
            UiKit.applyRoundedClip(this, 11f)
            layoutParams = LinearLayout.LayoutParams(dp(50f), dp(50f)).apply { marginEnd = dp(11f) }
        }
        previewThumbFallback = ImageView(this).apply {
            setImageResource(R.drawable.ic_play)
            setColorFilter(palette.accent)
            layoutParams = FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER)
        }
        previewThumbImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener {
                currentInspected?.localThumbPath?.let { showFullScreenImagePreview(it, null) }
            }
        }
        thumbBox.addView(previewThumbFallback)
        thumbBox.addView(previewThumbImg)

        val metaCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
        }
        previewTitleText = TextView(this).apply {
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        previewSubText = TextView(this).apply {
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2f), 0, 0)
        }
        metaCol.addView(previewTitleText)
        metaCol.addView(previewSubText)

        val closePreview = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(palette.textSecondary)
            val p = dp(5f)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f))
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                dismissPreview()
            }
        }

        topRow.addView(thumbBox)
        topRow.addView(metaCol)
        topRow.addView(closePreview)
        previewCard.addView(topRow)

        // Playlist choice pill (when a single watch URL also belongs to a playlist -> tapping "Full playlist" loads fast checklist!)
        playlistChoiceRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(9f) }
            addView(
                UiKit.makeSegmentedControl(
                    context = this@MainActivity,
                    palette = palette,
                    options = listOf("This video", "Full playlist"),
                    isSelected = { idx -> (idx == 0 && !downloadPlaylistSelected) || (idx == 1 && downloadPlaylistSelected) },
                    onSelect = { idx ->
                        val wantPlaylist = idx == 1
                        if (wantPlaylist != downloadPlaylistSelected) {
                            downloadPlaylistSelected = wantPlaylist
                            playlistToggleUpdaters.forEach { it() }
                            val u = currentInspected?.url
                            if (wantPlaylist && u != null && currentInspected?.playlistEntries.isNullOrEmpty()) {
                                startFetchForUrl(u, forcePlaylistFlat = true)
                            }
                        }
                    },
                    registry = playlistToggleUpdaters
                )
            )
        }
        previewCard.addView(playlistChoiceRow)

        // Video | Audio tabs
        mediaTabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10f) }
            addView(
                UiKit.makeSegmentedControl(
                    context = this@MainActivity,
                    palette = palette,
                    options = listOf("Video", "Audio"),
                    isSelected = { idx -> (idx == 0 && !previewTabIsAudio) || (idx == 1 && previewTabIsAudio) },
                    onSelect = { idx ->
                        previewTabIsAudio = idx == 1
                        previewTabUpdaters.forEach { it() }
                        renderDynamicOptions()
                    },
                    registry = previewTabUpdaters
                )
            )
        }
        previewCard.addView(mediaTabsRow)

        optionsGridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(9f) }
        }
        previewCard.addView(optionsGridContainer)

        extrasRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f) }
        }
        trimChipBtn = makeToggleChip("Trim") {
            trimExpanded = !trimExpanded
            updateExtraChips()
        }
        ccChipBtn = makeToggleChip("CC") {
            subtitlesSelected = !subtitlesSelected
            updateExtraChips()
        }
        previewSaveThumbBtn = TextView(this).apply {
            text = "Save Cover"
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.pillBg(this@MainActivity, palette.segmentBg, 9f)
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            UiKit.attachPressScale(this, 0.94f)
            setOnClickListener {
                val info = currentInspected ?: return@setOnClickListener
                val thumb = info.thumbnailUrl ?: return@setOnClickListener
                Haptics.perform(this@MainActivity, Haptics.Kind.CLICK)
                requestOptionalNotificationPermissionOnce()
                DownloadService.enqueueDirectSlides(
                    context = this@MainActivity,
                    sourceUrl = info.url,
                    title = "${info.title} Cover",
                    slides = listOf(DownloadService.DirectSlideItem(thumb, isVideo = false)),
                    thumbPath = info.localThumbPath
                )
            }
        }
        extrasRow.addView(trimChipBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(7f) })
        extrasRow.addView(ccChipBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(7f) })
        extrasRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        extrasRow.addView(previewSaveThumbBtn)
        previewCard.addView(extrasRow)

        trimInputsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f) }
        }
        trimStartInput = makeTrimField("00:00")
        trimEndInput = makeTrimField("00:30")
        trimInputsRow.addView(trimStartInput, LinearLayout.LayoutParams(0, dp(36f), 1f))
        trimInputsRow.addView(TextView(this).apply {
            text = "→"
            setTextColor(palette.textSecondary)
            setPadding(dp(8f), 0, dp(8f), 0)
        })
        trimInputsRow.addView(trimEndInput, LinearLayout.LayoutParams(0, dp(36f), 1f))
        previewCard.addView(trimInputsRow)

        // Photo / Multi-Slide Carousel Section (Instagram, Reddit, Pinterest)
        carouselSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10f) }
        }
        val cHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2f), 0, dp(2f), dp(7f))
        }
        carouselCountLabel = TextView(this).apply {
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        carouselSelectAllBtn = TextView(this).apply {
            text = "Deselect all"
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                val slides = currentInspected?.carouselSlides ?: return@setOnClickListener
                val selectAll = slides.any { !it.selected }
                slides.forEach { it.selected = selectAll }
                renderCarouselStrip()
            }
        }
        cHeader.addView(carouselCountLabel)
        cHeader.addView(carouselSelectAllBtn)
        carouselSection.addView(cHeader)

        val hScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        carouselStripContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        hScroll.addView(carouselStripContainer)
        carouselSection.addView(hScroll)

        carouselDownloadBtn = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(palette.onAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.accentButtonBg(this@MainActivity, palette, 12f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(41f)).apply {
                topMargin = dp(10f)
            }
            UiKit.attachPressScale(this, 0.97f)
            setOnClickListener { downloadSelectedSlides() }
        }
        carouselSection.addView(carouselDownloadBtn)
        previewCard.addView(carouselSection)

        // Playlist & Multi-Link Batch Checklist Section!
        playlistSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10f) }
        }
        playlistSection.addView(
            UiKit.makeSegmentedControl(
                context = this,
                palette = palette,
                options = BatchPreset.entries.map { it.label },
                isSelected = { idx -> selectedBatchPreset.ordinal == idx },
                onSelect = { idx ->
                    selectedBatchPreset = BatchPreset.entries[idx]
                    batchPresetUpdaters.forEach { it() }
                },
                registry = batchPresetUpdaters
            ).apply {
                (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(8f)
            }
        )
        val pHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2f), 0, dp(2f), dp(6f))
        }
        playlistCountLabel = TextView(this).apply {
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        playlistSelectAllBtn = TextView(this).apply {
            text = "Deselect all"
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                val entries = currentInspected?.playlistEntries ?: return@setOnClickListener
                val selectAll = entries.any { !it.selected }
                entries.forEach { it.selected = selectAll }
                renderPlaylistChecklist()
            }
        }
        pHeader.addView(playlistCountLabel)
        pHeader.addView(playlistSelectAllBtn)
        playlistSection.addView(pHeader)

        val plScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200f))
        }
        playlistListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        plScroll.addView(playlistListContainer)
        playlistSection.addView(plScroll)

        playlistDownloadBtn = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(palette.onAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.accentButtonBg(this@MainActivity, palette, 12f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(41f)).apply {
                topMargin = dp(10f)
            }
            UiKit.attachPressScale(this, 0.97f)
            setOnClickListener { downloadSelectedPlaylistEntries() }
        }
        playlistSection.addView(playlistDownloadBtn)
        previewCard.addView(playlistSection)

        // Optional Login Prompt Section (Instagram Stories / Highlights)
        loginPromptSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10f) }
        }
        loginPromptText = TextView(this).apply {
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            setPadding(dp(2f), 0, dp(2f), dp(10f))
        }
        loginPromptBtn = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(palette.onAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.accentButtonBg(this@MainActivity, palette, 12f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(41f))
            UiKit.attachPressScale(this, 0.97f)
            setOnClickListener {
                val site = currentInspected?.requiresLoginSite ?: return@setOnClickListener
                Haptics.perform(this@MainActivity, Haptics.Kind.CLICK)
                CookieLoginActivity.launchForResult(this@MainActivity, site, REQ_COOKIE_LOGIN)
            }
        }
        loginPromptSection.addView(loginPromptText)
        loginPromptSection.addView(loginPromptBtn)
        previewCard.addView(loginPromptSection)

        return previewCard
    }

    private fun buildActiveDownloadCard(): View {
        activeCard = UiKit.makeCard(this, palette, padVertical = 12f).apply {
            visibility = View.GONE
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val thumbFrame = FrameLayout(this).apply {
            background = UiKit.pillBg(this@MainActivity, palette.accentSoft, 11f)
            UiKit.applyRoundedClip(this, 11f)
            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f)).apply { marginEnd = dp(11f) }
        }
        activeThumbFallback = ImageView(this).apply {
            setImageResource(R.drawable.ic_download)
            setColorFilter(palette.accent)
            layoutParams = FrameLayout.LayoutParams(dp(19f), dp(19f), Gravity.CENTER)
        }
        activeThumbImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        thumbFrame.addView(activeThumbFallback)
        thumbFrame.addView(activeThumbImage)

        val metaCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        activeTitleText = TextView(this).apply {
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2f), 0, 0)
        }
        activeBadgeText = TextView(this).apply {
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            fontFeatureSettings = "tnum"
        }
        activeQueueChip = TextView(this).apply {
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.pillBg(this@MainActivity, palette.accentSoft, 8f)
            setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(7f) }
            setOnClickListener {
                val titles = DownloadRepository.activeDownload?.queuedTitles.orEmpty()
                if (titles.isEmpty()) return@setOnClickListener
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                showQueueSheet(titles)
            }
        }
        badgeRow.addView(activeBadgeText)
        badgeRow.addView(activeQueueChip)

        metaCol.addView(activeTitleText)
        metaCol.addView(badgeRow)
        topRow.addView(thumbFrame)
        topRow.addView(metaCol)
        activeCard.addView(topRow)

        activeProgressBar = PillProgressBarView(this, palette.trackBg, palette.accent, 10f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(15f)).apply {
                topMargin = dp(10f)
                bottomMargin = dp(8f)
            }
        }
        activeCard.addView(activeProgressBar)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        activeStatsText = TextView(this).apply {
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
        }

        activePauseResumeBtn = TextView(this).apply {
            text = "Pause"
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.pillBg(this@MainActivity, palette.accentSoft, 9f)
            setPadding(dp(11f), dp(5f), dp(11f), dp(5f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6f) }
            UiKit.attachPressScale(this, 0.94f)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.CLICK)
                val phase = DownloadRepository.activeDownload?.phase
                if (phase == DownloadPhase.PAUSED) {
                    DownloadService.resume(this@MainActivity)
                } else {
                    DownloadService.pause(this@MainActivity)
                }
            }
        }

        val cancelBtn = TextView(this).apply {
            text = "Cancel"
            setTextColor(palette.danger)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.pillBg(this@MainActivity, palette.dangerSoft, 9f)
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            UiKit.attachPressScale(this, 0.94f)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.CLICK)
                DownloadService.cancel(this@MainActivity)
            }
        }

        bottomRow.addView(activeStatsText)
        bottomRow.addView(activePauseResumeBtn)
        bottomRow.addView(cancelBtn)
        activeCard.addView(bottomRow)

        return activeCard
    }

    private fun buildRecentDownloadsCard(): View {
        val card = UiKit.makeCard(this, palette, padVertical = 11f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 0
            }
        }

        val neutralRipple = if (palette.isDark) Color.argb(26, 255, 255, 255) else Color.argb(18, 12, 24, 41)
        val dangerRipple = if (palette.isDark) Color.argb(38, 251, 113, 133) else Color.argb(26, 225, 29, 72)

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2f), 0, dp(2f), dp(7f))
        }
        recentHeaderTitle = TextView(this).apply {
            text = "Recent"
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        recentCountBadge = TextView(this).apply {
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.4f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8f)
                marginEnd = dp(6f)
            }
        }
        recentSelectBtn = TextView(this).apply {
            text = "Select"
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.makeRippleRoundedBg(this@MainActivity, palette.accentSoft, neutralRipple, 999f)
            setPadding(dp(11f), dp(4.5f), dp(11f), dp(4.5f))
            visibility = View.GONE
            UiKit.attachPressScale(this, 0.94f)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                enterRecentSelectionMode()
            }
        }
        recentSelectAllBtn = TextView(this).apply {
            text = "Select all"
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.4f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.makeRippleRoundedBg(this@MainActivity, palette.segmentBg, neutralRipple, 999f)
            setPadding(dp(10f), dp(4.5f), dp(10f), dp(4.5f))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6f) }
            UiKit.attachPressScale(this, 0.94f)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                toggleSelectAllFilteredRecents()
            }
        }
        recentDoneBtn = TextView(this).apply {
            text = "Done"
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.makeRippleRoundedBg(this@MainActivity, palette.accentSoft, neutralRipple, 999f)
            setPadding(dp(11f), dp(4.5f), dp(11f), dp(4.5f))
            visibility = View.GONE
            UiKit.attachPressScale(this, 0.94f)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                exitRecentSelectionMode()
            }
        }
        headerRow.addView(recentHeaderTitle)
        headerRow.addView(recentCountBadge)
        headerRow.addView(recentSelectBtn)
        headerRow.addView(recentSelectAllBtn)
        headerRow.addView(recentDoneBtn)
        card.addView(headerRow)

        recentFilterBar = UiKit.makeSegmentedControl(
            context = this,
            palette = palette,
            options = RecentFilter.entries.map { it.label },
            isSelected = { idx -> activeFilter.ordinal == idx },
            onSelect = { idx ->
                activeFilter = RecentFilter.entries[idx]
                filterUpdaters.forEach { it() }
                renderFilteredRecents(DownloadRepository.recentDownloads)
            },
            registry = filterUpdaters
        ).apply {
            visibility = View.GONE
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(7f)
        }
        card.addView(recentFilterBar)

        // Compact multi-select action bar (always immediately accessible above the list)
        recentSelectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8f)
            }
        }
        recentBulkShareBtn = makeBulkActionPill(
            iconRes = R.drawable.ic_share,
            label = "Share",
            fillColor = palette.segmentBg,
            contentColor = palette.textPrimary,
            rippleColor = neutralRipple
        ) {
            Haptics.perform(this, Haptics.Kind.CLICK)
            shareSelectedRecents()
        }
        recentBulkLinksBtn = makeBulkActionPill(
            iconRes = R.drawable.ic_link,
            label = "Links",
            fillColor = palette.segmentBg,
            contentColor = palette.textPrimary,
            rippleColor = neutralRipple
        ) {
            Haptics.perform(this, Haptics.Kind.TICK)
            copySelectedLinks()
        }
        recentBulkDeleteBtn = makeBulkActionPill(
            iconRes = R.drawable.ic_delete,
            label = "Delete",
            fillColor = palette.dangerSoft,
            contentColor = palette.danger,
            rippleColor = dangerRipple
        ) {
            Haptics.perform(this, Haptics.Kind.CLICK)
            confirmDeleteSelectedRecents()
        }
        recentSelectionBar.addView(recentBulkShareBtn, LinearLayout.LayoutParams(0, dp(37f), 1f).apply {
            marginEnd = dp(7f)
        })
        recentSelectionBar.addView(recentBulkLinksBtn, LinearLayout.LayoutParams(0, dp(37f), 1f).apply {
            marginEnd = dp(7f)
        })
        recentSelectionBar.addView(recentBulkDeleteBtn, LinearLayout.LayoutParams(0, dp(37f), 1f))
        card.addView(recentSelectionBar)

        recentEmptyText = TextView(this).apply {
            text = "Paste or share any link — videos, playlists, audio, and photos save directly to Gallery."
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            setPadding(dp(2f), dp(4f), dp(2f), dp(4f))
        }
        card.addView(recentEmptyText)

        recentListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(recentListContainer)
        return card
    }

    private fun makeBulkActionPill(
        iconRes: Int,
        label: String,
        fillColor: Int,
        contentColor: Int,
        rippleColor: Int,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = UiKit.makeRippleRoundedBg(this@MainActivity, fillColor, rippleColor, 11f)
            UiKit.attachPressScale(this, 0.95f)
            setOnClickListener { onClick() }
            addView(ImageView(context).apply {
                setImageResource(iconRes)
                setColorFilter(contentColor)
                layoutParams = LinearLayout.LayoutParams(dp(15f), dp(15f)).apply { marginEnd = dp(6f) }
            })
            addView(TextView(context).apply {
                text = label
                setTextColor(contentColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.3f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
            })
        }
    }

    // --- Dynamic Fetch, Batch & Quick Download ---

    private fun triggerFetchFromInput() {
        val urls = UrlExtractor.extractAll(urlInput.text?.toString())
        if (urls.isEmpty()) {
            Haptics.perform(this, Haptics.Kind.HEAVY)
            Toast.makeText(this, "Paste a valid link first", Toast.LENGTH_SHORT).show()
            return
        }
        Haptics.perform(this, Haptics.Kind.CLICK)
        hideKeyboard()
        if (urls.size > 1) {
            showMultiUrlBatchPreview(urls)
        } else {
            startFetchForUrl(urls.first())
        }
    }

    private fun triggerQuickDownload() {
        val urls = UrlExtractor.extractAll(urlInput.text?.toString())
        if (urls.isEmpty()) {
            Haptics.perform(this, Haptics.Kind.HEAVY)
            Toast.makeText(this, "Paste a link first", Toast.LENGTH_SHORT).show()
            return
        }
        Haptics.perform(this, Haptics.Kind.CLICK)
        hideKeyboard()
        requestOptionalNotificationPermissionOnce()

        // Photo posts, Stories, Pure Playlists, and Multi-URLs route straight to their smart inspector/batch picker
        if (urls.size > 1) {
            showMultiUrlBatchPreview(urls)
            return
        }
        val u = urls.first()
        if (UrlExtractor.isInstagramPostPath(u) ||
            UrlExtractor.isInstagramStoryUrl(u) ||
            UrlExtractor.isInstagramShareUrl(u) ||
            UrlExtractor.isPurePlaylistUrl(u) ||
            UrlExtractor.isPinterestUrl(u) ||
            UrlExtractor.isRedditUrl(u) ||
            UrlExtractor.isFacebookShareUrl(u)
        ) {
            startFetchForUrl(u)
            return
        }

        prefs.lastDismissedClipboardUrl = u
        when (prefs.sharePreset) {
            Prefs.SharePreset.AUDIO_MP3 -> DownloadService.enqueue(
                context = this, url = u, kind = MediaKind.AUDIO,
                audioFormat = "mp3", formatLabel = "Audio · MP3"
            )
            Prefs.SharePreset.VIDEO_1080 -> DownloadService.enqueue(
                context = this, url = u, kind = MediaKind.VIDEO,
                sortSpec = "res:1080,vcodec:h264,ext:mp4:m4a", formatLabel = "Video · 1080p"
            )
            Prefs.SharePreset.VIDEO_720 -> DownloadService.enqueue(
                context = this, url = u, kind = MediaKind.VIDEO,
                sortSpec = "res:720,vcodec:h264,ext:mp4:m4a", formatLabel = "Video · 720p"
            )
            Prefs.SharePreset.BEST_VIDEO -> DownloadService.enqueue(
                context = this, url = u, kind = MediaKind.VIDEO,
                sortSpec = "res,ext:mp4:m4a", formatLabel = "Video · Best"
            )
        }
        urlInput.setText("")
        dismissPreview()
    }

    private fun pasteAndFetch() {
        val raw = readClipboardRaw()
        val urls = UrlExtractor.extractAll(raw)
        if (urls.isNotEmpty()) {
            val text = if (urls.size > 1) urls.joinToString("\n") else urls.first()
            urlInput.setText(text)
            urlInput.setSelection(text.length)
            clipboardChipRow.visibility = View.GONE
            triggerFetchFromInput()
        } else if (!raw.isNullOrBlank()) {
            urlInput.setText(raw.trim())
            urlInput.setSelection(urlInput.text.length)
        } else {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showMultiUrlBatchPreview(urls: List<String>) {
        val entries = urls.mapIndexed { idx, u ->
            PlaylistEntry(
                index = idx + 1,
                title = "${UrlExtractor.hostLabel(u)} · ${u.substringAfterLast('/').take(32).ifBlank { "Link ${idx + 1}" }}",
                url = u,
                durationSec = 0L,
                thumbnailUrl = null,
                selected = true
            )
        }
        val batchMedia = InspectedMedia(
            url = urls.first(),
            title = "Batch Queue (${urls.size} links)",
            uploader = "",
            hostLabel = "Multi-link batch",
            durationSec = 0L,
            thumbnailUrl = null,
            localThumbPath = null,
            hasSubtitles = false,
            isPlaylist = true,
            videoOptions = emptyList(),
            audioOptions = emptyList(),
            playlistEntries = entries
        )
        showMediaPreview(batchMedia)
    }

    private fun startFetchForUrl(url: String, forcePlaylistFlat: Boolean = false) {
        fetchBtnLabel.text = if (forcePlaylistFlat) "Loading playlist…" else "Fetching…"
        fetchProgressBar.visibility = View.VISIBLE
        fetchProgressBar.setProgress(-1f)
        if (!forcePlaylistFlat) {
            previewCard.visibility = View.GONE
            currentInspected = null
        }

        MediaInspector.inspectAsync(
            context = this,
            rawUrl = url,
            forcePlaylistFlat = forcePlaylistFlat,
            onSuccess = { media ->
                fetchBtnLabel.text = "Fetch Formats"
                fetchProgressBar.visibility = View.GONE
                showMediaPreview(media)
            },
            onSlideThumbReady = { idx, path ->
                carouselSlideThumbViews[idx]?.let { iv ->
                    ThumbLoader.load(path, iv)
                }
                activeGalleryRefresh?.invoke(idx, path)
            },
            onError = { err ->
                fetchBtnLabel.text = "Fetch Formats"
                fetchProgressBar.visibility = View.GONE
                Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun showMediaPreview(media: InspectedMedia) {
        currentInspected = media
        previewTabIsAudio = false
        downloadPlaylistSelected = media.playlistEntries.isNotEmpty()
        trimExpanded = false
        subtitlesSelected = false
        trimStartInput.setText("")
        trimEndInput.setText("")

        previewCard.visibility = View.VISIBLE
        previewTitleText.text = media.title

        val dur = UiKit.formatDuration(media.durationSec)
        val countHint = if (media.playlistEntries.isNotEmpty()) "${media.playlistEntries.size} items" else ""
        previewSubText.text = listOf(media.hostLabel, media.uploader, countHint, dur)
            .filter { it.isNotBlank() }
            .joinToString(" · ")

        previewThumbFallback.setImageResource(
            if (media.carouselSlides.isNotEmpty()) R.drawable.ic_photo else R.drawable.ic_play
        )
        ThumbLoader.load(media.localThumbPath, previewThumbImg) { loaded ->
            previewThumbImg.visibility = if (loaded) View.VISIBLE else View.GONE
            previewThumbFallback.visibility = if (loaded) View.GONE else View.VISIBLE
        }

        // Hide all sub-sections first, then reveal the exact active mode
        playlistChoiceRow.visibility = View.GONE
        mediaTabsRow.visibility = View.GONE
        optionsGridContainer.visibility = View.GONE
        extrasRow.visibility = View.GONE
        trimInputsRow.visibility = View.GONE
        carouselSection.visibility = View.GONE
        playlistSection.visibility = View.GONE
        loginPromptSection.visibility = View.GONE

        when {
            media.requiresLoginSite != null -> {
                val site = media.requiresLoginSite
                loginPromptSection.visibility = View.VISIBLE
                loginPromptText.text = media.loginReason?.takeIf { it.isNotBlank() }
                    ?: "${site.displayName} requires an active account session to access this content. Sign in locally on your phone (stored only on-device)."
                loginPromptBtn.text = "Connect ${site.displayName}"
            }

            media.carouselSlides.isNotEmpty() -> {
                carouselSection.visibility = View.VISIBLE
                renderCarouselStrip()
            }

            media.playlistEntries.isNotEmpty() -> {
                playlistSection.visibility = View.VISIBLE
                batchPresetUpdaters.forEach { it() }
                renderPlaylistChecklist()
            }

            else -> {
                playlistChoiceRow.visibility = if (media.isPlaylist) View.VISIBLE else View.GONE
                playlistToggleUpdaters.forEach { it() }
                mediaTabsRow.visibility = View.VISIBLE
                previewTabUpdaters.forEach { it() }
                optionsGridContainer.visibility = View.VISIBLE
                extrasRow.visibility = View.VISIBLE
                ccChipBtn.visibility = if (media.hasSubtitles) View.VISIBLE else View.GONE
                previewSaveThumbBtn.visibility = if (media.thumbnailUrl != null) View.VISIBLE else View.GONE
                updateExtraChips()
                renderDynamicOptions()
            }
        }
    }

    private fun renderDynamicOptions() {
        val media = currentInspected ?: return
        optionsGridContainer.removeAllViews()

        if (!previewTabIsAudio) {
            val opts = media.videoOptions
            var i = 0
            while (i < opts.size) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { if (i > 0) topMargin = dp(7f) }
                }
                row.addView(buildVideoOptionPill(opts[i], media))
                if (i + 1 < opts.size) {
                    row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(7f), 1) })
                    row.addView(buildVideoOptionPill(opts[i + 1], media))
                } else {
                    row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(7f), 1) })
                    row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                }
                optionsGridContainer.addView(row)
                i += 2
            }
        } else {
            val opts = media.audioOptions
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            opts.forEachIndexed { idx, opt ->
                if (idx > 0) row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(7f), 1) })
                row.addView(buildAudioOptionPill(opt, media))
            }
            optionsGridContainer.addView(row)
        }
    }

    private fun resolveValidatedTrim(): Pair<String, String>? {
        if (!trimExpanded) return "" to ""
        val rawS = trimStartInput.text.toString().trim()
        val rawE = trimEndInput.text.toString().trim()
        if (rawS.isEmpty() && rawE.isEmpty()) return "" to ""
        val secS = if (rawS.isEmpty()) 0L else UrlExtractor.parseSeconds(rawS)
        val secE = if (rawE.isEmpty()) null else UrlExtractor.parseSeconds(rawE)
        if (secS == null || (rawE.isNotEmpty() && secE == null)) {
            Toast.makeText(this, "Enter time as MM:SS (e.g. 00:15)", Toast.LENGTH_SHORT).show()
            return null
        }
        if (secE != null && secE <= secS) {
            Toast.makeText(this, "End time must be after Start time", Toast.LENGTH_SHORT).show()
            return null
        }
        val normS = if (rawS.isEmpty()) "" else UrlExtractor.formatTimestamp(secS)
        val normE = if (secE == null) "" else UrlExtractor.formatTimestamp(secE)
        return normS to normE
    }

    private fun buildVideoOptionPill(opt: VideoQualityOption, media: InspectedMedia): View {
        val sizeStr = UiKit.formatFileSize(opt.sizeBytes)
        val meta = listOf(opt.subLabel, sizeStr).filter { it.isNotBlank() }.joinToString(" · ")
            .ifBlank { "Original" }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = UiKit.borderedRoundedBg(this@MainActivity, palette.inputBg, palette.inputBorder, 12f)
            setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            UiKit.attachPressScale(this, 0.95f)
            setOnClickListener {
                val trim = resolveValidatedTrim() ?: return@setOnClickListener
                Haptics.perform(this@MainActivity, Haptics.Kind.CLICK)
                requestOptionalNotificationPermissionOnce()
                prefs.lastDismissedClipboardUrl = media.url
                val noCustomPost = trim.first.isBlank() && trim.second.isBlank() &&
                    !subtitlesSelected && !downloadPlaylistSelected &&
                    !(prefs.skipSponsors && UrlExtractor.isYouTubeUrl(media.url))
                DownloadService.enqueue(
                    context = this@MainActivity,
                    url = media.url,
                    title = media.title,
                    kind = MediaKind.VIDEO,
                    formatSelector = opt.formatSelector,
                    sortSpec = opt.sortSpec,
                    formatLabel = "Video · ${opt.label}",
                    trimStart = trim.first,
                    trimEnd = trim.second,
                    includeSubtitles = subtitlesSelected,
                    downloadPlaylist = downloadPlaylistSelected,
                    thumbPath = media.localThumbPath,
                    infoJsonPath = if (!downloadPlaylistSelected) media.infoJsonPath else null,
                    directVideoUrl = if (noCustomPost) opt.directDownloadUrl else null,
                    directAudioUrl = if (noCustomPost) opt.directAudioUrl else null,
                    directVideoMime = opt.directVideoMime,
                    directAudioMime = opt.directAudioMime,
                    directUserAgent = opt.directUserAgent,
                    directVideoBytes = opt.directVideoBytes,
                    directAudioBytes = opt.directAudioBytes,
                    uploader = media.uploader
                )
                urlInput.setText("")
                dismissPreview()
            }
            addView(TextView(context).apply {
                text = opt.label
                setTextColor(palette.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            addView(TextView(context).apply {
                text = meta
                setTextColor(palette.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                fontFeatureSettings = "tnum"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
    }

    private fun buildAudioOptionPill(opt: AudioQualityOption, media: InspectedMedia): View {
        val sizeStr = UiKit.formatFileSize(opt.sizeBytes).ifBlank { "Auto" }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = UiKit.borderedRoundedBg(this@MainActivity, palette.inputBg, palette.inputBorder, 12f)
            setPadding(dp(8f), dp(9f), dp(8f), dp(9f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            UiKit.attachPressScale(this, 0.95f)
            setOnClickListener {
                val trim = resolveValidatedTrim() ?: return@setOnClickListener
                Haptics.perform(this@MainActivity, Haptics.Kind.CLICK)
                requestOptionalNotificationPermissionOnce()
                prefs.lastDismissedClipboardUrl = media.url
                val noCustomPost = trim.first.isBlank() && trim.second.isBlank() && !downloadPlaylistSelected
                DownloadService.enqueue(
                    context = this@MainActivity,
                    url = media.url,
                    title = media.title,
                    kind = MediaKind.AUDIO,
                    audioFormat = opt.audioFormat,
                    formatLabel = "Audio · ${opt.label.substringBefore(' ')}",
                    trimStart = trim.first,
                    trimEnd = trim.second,
                    downloadPlaylist = downloadPlaylistSelected,
                    thumbPath = media.localThumbPath,
                    infoJsonPath = if (!downloadPlaylistSelected) media.infoJsonPath else null,
                    directAudioUrl = if (noCustomPost) opt.directAudioUrl else null,
                    directAudioMime = opt.directAudioMime,
                    directUserAgent = opt.directUserAgent,
                    directAudioBytes = opt.directAudioBytes,
                    uploader = media.uploader
                )
                urlInput.setText("")
                dismissPreview()
            }
            addView(TextView(context).apply {
                text = opt.label.substringBefore(' ')
                setTextColor(palette.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            addView(TextView(context).apply {
                text = sizeStr
                setTextColor(palette.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                fontFeatureSettings = "tnum"
            })
        }
    }

    private fun renderPlaylistChecklist() {
        val media = currentInspected ?: return
        val entries = media.playlistEntries
        playlistListContainer.removeAllViews()

        val selectedCount = entries.count { it.selected }
        playlistCountLabel.text = "$selectedCount of ${entries.size} selected"
        playlistSelectAllBtn.text = if (selectedCount == entries.size) "Deselect all" else "Select all"
        playlistDownloadBtn.text = if (selectedCount == 0) {
            "Select items to download"
        } else {
            "Download Selected ($selectedCount)"
        }
        playlistDownloadBtn.alpha = if (selectedCount == 0) 0.5f else 1f

        entries.forEachIndexed { idx, entry ->
            if (idx > 0) playlistListContainer.addView(UiKit.makeDivider(this, palette))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2f), dp(8f), dp(2f), dp(8f))
                setOnClickListener {
                    Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                    entry.selected = !entry.selected
                    renderPlaylistChecklist()
                }
            }
            val check = FrameLayout(this).apply {
                background = if (entry.selected) {
                    UiKit.pillBg(this@MainActivity, palette.accent, 6f)
                } else {
                    UiKit.borderedRoundedBg(this@MainActivity, palette.inputBg, palette.inputBorder, 6f)
                }
                layoutParams = LinearLayout.LayoutParams(dp(20f), dp(20f)).apply { marginEnd = dp(10f) }
                if (entry.selected) {
                    addView(ImageView(context).apply {
                        setImageResource(R.drawable.ic_check)
                        setColorFilter(palette.onAccent)
                        layoutParams = FrameLayout.LayoutParams(dp(13f), dp(13f), Gravity.CENTER)
                    })
                }
            }
            val titleTv = TextView(this).apply {
                text = "${entry.index}. ${entry.title}"
                setTextColor(if (entry.selected) palette.textPrimary else palette.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8f)
                }
            }
            val durStr = UiKit.formatDuration(entry.durationSec)
            row.addView(check)
            row.addView(titleTv)
            if (durStr.isNotEmpty()) {
                row.addView(TextView(this).apply {
                    text = durStr
                    setTextColor(palette.textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    fontFeatureSettings = "tnum"
                })
            }
            playlistListContainer.addView(row)
        }
    }

    private fun downloadSelectedPlaylistEntries() {
        val media = currentInspected ?: return
        val chosen = media.playlistEntries.filter { it.selected }
        if (chosen.isEmpty()) {
            Toast.makeText(this, "Select at least one item", Toast.LENGTH_SHORT).show()
            return
        }
        Haptics.perform(this, Haptics.Kind.CLICK)
        requestOptionalNotificationPermissionOnce()
        prefs.lastDismissedClipboardUrl = media.url
        val preset = selectedBatchPreset
        val label = if (preset.kind == MediaKind.AUDIO) "Audio · MP3" else "Video · ${preset.label}"
        DownloadService.enqueueBatch(
            context = this,
            entries = chosen.map { DownloadService.BatchEntry(it.url, it.title) },
            kind = preset.kind,
            sortSpec = preset.sortSpec,
            audioFormat = preset.audioFmt,
            formatLabel = label
        )
        urlInput.setText("")
        dismissPreview()
    }

    private fun renderCarouselStrip() {
        val media = currentInspected ?: return
        val slides = media.carouselSlides
        carouselStripContainer.removeAllViews()
        carouselSlideThumbViews.clear()

        val selectedCount = slides.count { it.selected }
        carouselCountLabel.text = "${slides.size} slide${if (slides.size == 1) "" else "s"} · Tap to preview"
        carouselSelectAllBtn.text = if (selectedCount == slides.size) "Deselect all" else "Select all"
        carouselDownloadBtn.text = if (selectedCount == 0) {
            "Select items to save"
        } else {
            "Download Selected ($selectedCount)"
        }
        carouselDownloadBtn.alpha = if (selectedCount == 0) 0.5f else 1f

        slides.forEachIndexed { idx, slide ->
            val card = FrameLayout(this).apply {
                background = UiKit.borderedRoundedBg(
                    this@MainActivity,
                    palette.segmentBg,
                    if (slide.selected) palette.accent else palette.cardBorder,
                    12f
                )
                UiKit.applyRoundedClip(this, 12f)
                layoutParams = LinearLayout.LayoutParams(dp(86f), dp(104f)).apply {
                    if (idx > 0) marginStart = dp(8f)
                }
            }

            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
                setOnClickListener {
                    Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                    showFullScreenGallery(slides, idx)
                }
            }
            carouselSlideThumbViews[slide.index] = img
            ThumbLoader.load(slide.localPreviewPath, img)
            card.addView(img)

            card.addView(TextView(this).apply {
                text = if (slide.isVideo) "Video" else "${idx + 1}/${slides.size}"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                background = UiKit.pillBg(this@MainActivity, Color.argb(180, 8, 12, 21), 7f)
                setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START
                ).apply { setMargins(dp(5f), 0, 0, dp(5f)) }
            })

            val checkBadge = FrameLayout(this).apply {
                background = UiKit.pillBg(
                    this@MainActivity,
                    if (slide.selected) palette.accent else Color.argb(165, 11, 16, 27),
                    999f
                )
                layoutParams = FrameLayout.LayoutParams(dp(24f), dp(24f), Gravity.TOP or Gravity.END).apply {
                    setMargins(0, dp(5f), dp(5f), 0)
                }
                setOnClickListener {
                    Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                    slide.selected = !slide.selected
                    renderCarouselStrip()
                }
                if (slide.selected) {
                    addView(ImageView(context).apply {
                        setImageResource(R.drawable.ic_check)
                        setColorFilter(palette.onAccent)
                        layoutParams = FrameLayout.LayoutParams(dp(14f), dp(14f), Gravity.CENTER)
                    })
                }
            }
            card.addView(checkBadge)
            carouselStripContainer.addView(card)
        }
    }

    private fun downloadSelectedSlides() {
        val media = currentInspected ?: return
        val chosen = media.carouselSlides.filter { it.selected }
        if (chosen.isEmpty()) {
            Toast.makeText(this, "Select at least one slide", Toast.LENGTH_SHORT).show()
            return
        }
        Haptics.perform(this, Haptics.Kind.CLICK)
        requestOptionalNotificationPermissionOnce()
        prefs.lastDismissedClipboardUrl = media.url
        DownloadService.enqueueDirectSlides(
            context = this,
            sourceUrl = media.url,
            title = media.title,
            slides = chosen.map { DownloadService.DirectSlideItem(it.downloadUrl, it.isVideo) },
            thumbPath = media.localThumbPath
        )
        urlInput.setText("")
        dismissPreview()
    }

    private fun showFullScreenImagePreview(localPath: String, slide: CarouselSlide?) {
        val single = slide ?: CarouselSlide(0, isVideo = false, previewUrl = "", downloadUrl = "", localPreviewPath = localPath)
        showFullScreenGallery(listOf(single), 0, allowSave = slide != null, allowSelectToggle = false)
    }

    /**
     * True edge-to-edge full-screen swipeable photo lightbox with smooth pinch-to-zoom,
     * double-tap zoom, bounded panning, and flick paging between slides.
     */
    private fun showFullScreenGallery(
        slides: List<CarouselSlide>,
        startIndex: Int,
        allowSave: Boolean = true,
        allowSelectToggle: Boolean = slides.size > 1
    ) {
        if (slides.isEmpty()) return
        var curIdx = startIndex.coerceIn(0, slides.lastIndex)

        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.parseColor("#05080F")))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            @Suppress("DEPRECATION")
            statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            navigationBarColor = Color.TRANSPARENT
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#05080F"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Fixed gesture stage so coordinate deltas never oscillate while imgView transforms
        val touchStage = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val imgView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        touchStage.addView(imgView)
        root.addView(touchStage)

        var zoomScale = 1f
        var panX = 0f
        var panY = 0f

        fun clampPan(tx: Float, ty: Float, scale: Float): Pair<Float, Float> {
            val cw = touchStage.width.toFloat()
            val ch = touchStage.height.toFloat()
            if (cw <= 0f || ch <= 0f || scale <= 1.01f) return 0f to 0f
            val d = imgView.drawable
            val iw = (d?.intrinsicWidth ?: 0).toFloat()
            val ih = (d?.intrinsicHeight ?: 0).toFloat()
            val drawnW: Float
            val drawnH: Float
            if (iw > 0f && ih > 0f) {
                val baseFit = minOf(cw / iw, ch / ih)
                drawnW = iw * baseFit * scale
                drawnH = ih * baseFit * scale
            } else {
                drawnW = cw * scale
                drawnH = ch * scale
            }
            val maxTx = ((drawnW - cw) * 0.5f).coerceAtLeast(0f)
            val maxTy = ((drawnH - ch) * 0.5f).coerceAtLeast(0f)
            return tx.coerceIn(-maxTx, maxTx) to ty.coerceIn(-maxTy, maxTy)
        }

        fun applyTransform(animate: Boolean = false) {
            val clamped = clampPan(panX, panY, zoomScale)
            panX = clamped.first
            panY = clamped.second
            imgView.animate().cancel()
            if (animate) {
                imgView.animate()
                    .scaleX(zoomScale)
                    .scaleY(zoomScale)
                    .translationX(panX)
                    .translationY(panY)
                    .setDuration(190L)
                    .start()
            } else {
                imgView.scaleX = zoomScale
                imgView.scaleY = zoomScale
                imgView.translationX = panX
                imgView.translationY = panY
            }
        }

        fun resetZoom(animate: Boolean = false) {
            zoomScale = 1f
            panX = 0f
            panY = 0f
            applyTransform(animate)
        }

        val loadingWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            addView(ProgressBar(context).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(palette.accent)
                layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f))
            })
            addView(TextView(context).apply {
                text = "Loading preview…"
                setTextColor(Color.parseColor("#B8C7DE"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, dp(10f), 0, 0)
            })
        }
        root.addView(loadingWrap)

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f), dp(14f), dp(16f), dp(10f))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        val counterPill = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            background = UiKit.pillBg(this@MainActivity, Color.argb(155, 16, 23, 38), 999f)
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            visibility = if (slides.size > 1) View.VISIBLE else View.GONE
        }
        val selectPill = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            visibility = if (allowSelectToggle) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10f) }
            UiKit.attachPressScale(this, 0.93f)
        }
        val closeBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(Color.WHITE)
            background = UiKit.pillBg(this@MainActivity, Color.argb(155, 16, 23, 38), 999f)
            val p = dp(9f)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(dp(38f), dp(38f))
            UiKit.attachPressScale(this, 0.90f)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                dialog.dismiss()
            }
        }
        topBar.addView(counterPill)
        topBar.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        topBar.addView(selectPill)
        topBar.addView(closeBtn)
        root.addView(topBar)

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20f), dp(12f), dp(20f), dp(22f))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }
        val dotsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = if (slides.size in 2..12) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14f) }
        }
        val saveBtn = TextView(this).apply {
            setTextColor(palette.onAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.accentButtonBg(this@MainActivity, palette, 14f)
            setPadding(dp(28f), dp(12f), dp(28f), dp(12f))
            visibility = if (allowSave) View.VISIBLE else View.GONE
            UiKit.attachPressScale(this, 0.95f)
        }
        bottomBar.addView(dotsRow)
        bottomBar.addView(saveBtn)
        root.addView(bottomBar)

        fun renderCurrentSlide(enterDirection: Int = 0) {
            val s = slides[curIdx]
            counterPill.text = if (s.isVideo) "Video · ${curIdx + 1} / ${slides.size}" else "${curIdx + 1} / ${slides.size}"
            saveBtn.text = if (s.isVideo) "Save Video" else "Save Photo"
            if (allowSelectToggle) {
                if (s.selected) {
                    selectPill.text = "✓ Selected"
                    selectPill.setTextColor(palette.onAccent)
                    selectPill.background = UiKit.pillBg(this, palette.accent, 999f)
                } else {
                    selectPill.text = "Select"
                    selectPill.setTextColor(Color.WHITE)
                    selectPill.background = UiKit.pillBg(this, Color.argb(155, 16, 23, 38), 999f)
                }
            }
            if (slides.size in 2..12) {
                dotsRow.removeAllViews()
                for (i in slides.indices) {
                    val active = i == curIdx
                    val dot = View(this).apply {
                        background = UiKit.pillBg(
                            this@MainActivity,
                            if (active) Color.WHITE else Color.argb(95, 255, 255, 255),
                            999f
                        )
                        layoutParams = LinearLayout.LayoutParams(
                            if (active) dp(18f) else dp(6f),
                            dp(6f)
                        ).apply {
                            if (i > 0) marginStart = dp(5f)
                        }
                    }
                    dotsRow.addView(dot)
                }
            }
            resetZoom(animate = false)
            val previewPath = s.localPreviewPath
            if (previewPath.isNullOrBlank()) {
                ThumbLoader.load(null, imgView, maxDimPx = 1600)
                loadingWrap.visibility = View.VISIBLE
            } else {
                loadingWrap.visibility = View.GONE
                ThumbLoader.load(previewPath, imgView, maxDimPx = 1600) { loaded ->
                    if (slides[curIdx].index == s.index) {
                        loadingWrap.visibility = if (loaded) View.GONE else View.VISIBLE
                    }
                }
            }
            if (enterDirection != 0) {
                val startOffset = enterDirection * dpF(56f)
                imgView.translationX = startOffset
                imgView.alpha = 0.35f
                imgView.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(190L)
                    .start()
            } else {
                imgView.translationX = 0f
                imgView.alpha = 1f
            }
        }

        selectPill.setOnClickListener {
            Haptics.perform(this, Haptics.Kind.TICK)
            val s = slides[curIdx]
            s.selected = !s.selected
            renderCurrentSlide(0)
            renderCarouselStrip()
        }

        saveBtn.setOnClickListener {
            val media = currentInspected ?: return@setOnClickListener
            val s = slides[curIdx]
            Haptics.perform(this, Haptics.Kind.CLICK)
            requestOptionalNotificationPermissionOnce()
            DownloadService.enqueueDirectSlides(
                context = this,
                sourceUrl = media.url,
                title = media.title,
                slides = listOf(DownloadService.DirectSlideItem(s.downloadUrl, s.isVideo)),
                thumbPath = s.localPreviewPath
            )
            dialog.dismiss()
        }

        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val flingMin = dpF(320f)
        var downX = 0f
        var downY = 0f
        var lastPanX = 0f
        var lastPanY = 0f
        var swiping = false
        var multiTouchUsed = false
        var vt: VelocityTracker? = null

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    multiTouchUsed = true
                    swiping = false
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val prevScale = zoomScale
                    val nextScale = (zoomScale * detector.scaleFactor).coerceIn(1f, 3.5f)
                    val ratio = if (prevScale > 0f) nextScale / prevScale else 1f
                    val focusX = detector.focusX - touchStage.width * 0.5f
                    val focusY = detector.focusY - touchStage.height * 0.5f
                    zoomScale = nextScale
                    panX = (panX - focusX) * ratio + focusX
                    panY = (panY - focusY) * ratio + focusY
                    applyTransform(animate = false)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    if (zoomScale < 1.05f) {
                        resetZoom(animate = true)
                    } else {
                        applyTransform(animate = true)
                    }
                }
            }
        )

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (zoomScale > 1.05f) {
                        resetZoom(animate = true)
                    } else {
                        val targetScale = 2.25f
                        val focusX = e.x - touchStage.width * 0.5f
                        val focusY = e.y - touchStage.height * 0.5f
                        zoomScale = targetScale
                        panX = -focusX * (targetScale - 1f)
                        panY = -focusY * (targetScale - 1f)
                        applyTransform(animate = true)
                    }
                    return true
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (slides.size == 1 && zoomScale <= 1.05f) {
                        dialog.dismiss()
                        return true
                    }
                    return false
                }
            }
        )

        touchStage.setOnTouchListener { _, ev ->
            val wasScaling = scaleDetector.isInProgress
            scaleDetector.onTouchEvent(ev)
            val isScalingNow = scaleDetector.isInProgress
            gestureDetector.onTouchEvent(ev)

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    vt?.recycle()
                    vt = VelocityTracker.obtain().also { it.addMovement(ev) }
                    downX = ev.x
                    downY = ev.y
                    lastPanX = ev.x
                    lastPanY = ev.y
                    swiping = false
                    multiTouchUsed = false
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    multiTouchUsed = true
                    swiping = false
                    if (zoomScale > 1.05f) {
                        panX = imgView.translationX
                        panY = imgView.translationY
                    } else {
                        imgView.animate().translationX(0f).setDuration(100L).start()
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    // Re-anchor drag to remaining finger to avoid jump on finger lift
                    val upIdx = ev.actionIndex
                    val remainIdx = if (upIdx == 0) 1 else 0
                    if (remainIdx < ev.pointerCount) {
                        lastPanX = ev.getX(remainIdx)
                        lastPanY = ev.getY(remainIdx)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isScalingNow || wasScaling || ev.pointerCount > 1) {
                        lastPanX = ev.x
                        lastPanY = ev.y
                        return@setOnTouchListener true
                    }
                    if (zoomScale > 1.05f) {
                        val dx = ev.x - lastPanX
                        val dy = ev.y - lastPanY
                        lastPanX = ev.x
                        lastPanY = ev.y
                        panX += dx
                        panY += dy
                        applyTransform(animate = false)
                    } else if (!multiTouchUsed) {
                        vt?.addMovement(ev)
                        val dx = ev.x - downX
                        val dy = ev.y - downY
                        if (!swiping && abs(dx) > slop && abs(dx) > abs(dy) * 1.15f) {
                            swiping = true
                        }
                        if (swiping) {
                            val atEdge = (dx > 0f && curIdx == 0) || (dx < 0f && curIdx == slides.lastIndex)
                            imgView.translationX = if (atEdge) dx * 0.28f else dx
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = ev.x - downX
                    val vx = vt?.let {
                        it.computeCurrentVelocity(1000)
                        it.xVelocity
                    } ?: 0f
                    vt?.recycle()
                    vt = null
                    if (swiping && !multiTouchUsed && zoomScale <= 1.05f && slides.size > 1) {
                        val threshold = (root.width * 0.22f).coerceAtLeast(dpF(64f))
                        when {
                            (dx < -threshold || vx < -flingMin) && curIdx < slides.lastIndex -> {
                                curIdx++
                                Haptics.perform(this, Haptics.Kind.TICK)
                                renderCurrentSlide(enterDirection = 1)
                            }
                            (dx > threshold || vx > flingMin) && curIdx > 0 -> {
                                curIdx--
                                Haptics.perform(this, Haptics.Kind.TICK)
                                renderCurrentSlide(enterDirection = -1)
                            }
                            else -> {
                                imgView.animate().translationX(0f).setDuration(160L).start()
                            }
                        }
                    } else if (zoomScale <= 1.05f && imgView.translationX != 0f) {
                        imgView.animate().translationX(0f).setDuration(160L).start()
                    }
                    swiping = false
                    multiTouchUsed = false
                    true
                }
                else -> false
            }
        }

        root.setOnApplyWindowInsetsListener { _, insets ->
            val topI: Int
            val botI: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                topI = sys.top
                botI = sys.bottom
            } else {
                @Suppress("DEPRECATION")
                topI = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                botI = insets.systemWindowInsetBottom
            }
            topBar.setPadding(dp(16f), topI + dp(12f), dp(16f), dp(10f))
            bottomBar.setPadding(dp(20f), dp(12f), dp(20f), botI + dp(20f))
            insets
        }

        if (allowSave && slides.any { it.downloadUrl.isNotBlank() }) {
            activeGalleryRefresh = { readyIdx, readyPath ->
                val match = slides.firstOrNull { it.index == readyIdx && it.downloadUrl.isNotBlank() }
                if (match != null) {
                    match.localPreviewPath = readyPath
                    if (dialog.isShowing && slides[curIdx].index == readyIdx) {
                        loadingWrap.visibility = View.GONE
                        ThumbLoader.load(readyPath, imgView, maxDimPx = 1600) { loaded ->
                            if (slides[curIdx].index == readyIdx) {
                                loadingWrap.visibility = if (loaded) View.GONE else View.VISIBLE
                            }
                        }
                    }
                }
            }
        }
        dialog.setOnDismissListener {
            activeGalleryRefresh = null
        }

        renderCurrentSlide(0)
        dialog.setContentView(root)
        dialog.show()
    }

    private fun dismissPreview() {
        MediaInspector.cancelActive()
        currentInspected = null
        previewCard.visibility = View.GONE
        fetchBtnLabel.text = "Fetch Formats"
        fetchProgressBar.visibility = View.GONE
    }

    private fun triggerUnifiedUpdateCheck() {
        val appState = AppUpdater.state
        val engState = DownloadRepository.engineState
        when {
            appState.phase == AppUpdatePhase.AVAILABLE || appState.phase == AppUpdatePhase.READY_TO_INSTALL -> {
                AppUpdater.startDownloadOrInstall(this)
            }
            engState.status == EngineStatus.ERROR -> {
                FalconApp.initEngineAsync(this, forceRetry = true)
            }
            engState.status == EngineStatus.UPDATE_AVAILABLE -> {
                FalconApp.updateYtDlpAsync(this, silent = false)
                AppUpdater.checkNow(this, manual = false)
            }
            else -> {
                AppUpdater.checkNow(this, manual = true)
                if (engState.status != EngineStatus.UPDATING && engState.status != EngineStatus.INITIALIZING) {
                    FalconApp.checkUpdatesOnForeground(this, force = true)
                }
            }
        }
    }

    private fun refreshUnifiedUpdatesUi() {
        val installed = AppUpdater.installedVersionName(this)
        val appState = AppUpdater.state
        val engState = DownloadRepository.engineState

        when {
            appState.phase == AppUpdatePhase.AVAILABLE || appState.phase == AppUpdatePhase.READY_TO_INSTALL -> {
                statusPill.text = "Update ↑"
                statusPill.setTextColor(palette.accent)
                statusPill.background = UiKit.pillBg(this, palette.accentSoft)
            }
            appState.phase == AppUpdatePhase.DOWNLOADING || engState.status == EngineStatus.UPDATING -> {
                statusPill.text = "Updating…"
                statusPill.setTextColor(palette.accent)
                statusPill.background = UiKit.pillBg(this, palette.accentSoft)
            }
            engState.status == EngineStatus.UPDATE_AVAILABLE -> {
                statusPill.text = "Update ↑"
                statusPill.setTextColor(palette.accent)
                statusPill.background = UiKit.pillBg(this, palette.accentSoft)
            }
            engState.status == EngineStatus.INITIALIZING -> {
                statusPill.text = "Init…"
                statusPill.setTextColor(palette.textSecondary)
                statusPill.background = UiKit.pillBg(this, palette.segmentBg)
            }
            engState.status == EngineStatus.ERROR -> {
                statusPill.text = "Retry"
                statusPill.setTextColor(palette.warning)
                statusPill.background = UiKit.pillBg(this, palette.warningSoft)
            }
            else -> {
                statusPill.text = "Ready"
                statusPill.setTextColor(palette.positive)
                statusPill.background = UiKit.pillBg(this, palette.positiveSoft)
            }
        }

        when {
            appState.phase == AppUpdatePhase.AVAILABLE && appState.release != null -> {
                drawerUpdateSubtitle.text = "Falcon v${appState.release.versionName} available · Tap to update"
                drawerUpdateSubtitle.setTextColor(palette.accent)
            }
            appState.phase == AppUpdatePhase.READY_TO_INSTALL && appState.release != null -> {
                drawerUpdateSubtitle.text = "v${appState.release.versionName} ready · Tap to install"
                drawerUpdateSubtitle.setTextColor(palette.accent)
            }
            appState.phase == AppUpdatePhase.DOWNLOADING -> {
                drawerUpdateSubtitle.text = "Downloading update…"
                drawerUpdateSubtitle.setTextColor(palette.accent)
            }
            appState.phase == AppUpdatePhase.CHECKING -> {
                drawerUpdateSubtitle.text = "Checking for updates…"
                drawerUpdateSubtitle.setTextColor(palette.accent)
            }
            engState.status == EngineStatus.UPDATE_AVAILABLE -> {
                drawerUpdateSubtitle.text = "Core update available · Tap to update"
                drawerUpdateSubtitle.setTextColor(palette.accent)
            }
            engState.status == EngineStatus.UPDATING -> {
                drawerUpdateSubtitle.text = "Updating downloader core…"
                drawerUpdateSubtitle.setTextColor(palette.accent)
            }
            engState.status == EngineStatus.ERROR -> {
                drawerUpdateSubtitle.text = "Core error · Tap to repair"
                drawerUpdateSubtitle.setTextColor(palette.warning)
            }
            else -> {
                drawerUpdateSubtitle.text = "Up to date · v$installed"
                drawerUpdateSubtitle.setTextColor(palette.textSecondary)
            }
        }
    }

    private fun updateExtraChips() {
        trimChipBtn.setTextColor(if (trimExpanded) palette.accent else palette.textSecondary)
        trimChipBtn.background = UiKit.pillBg(this, if (trimExpanded) palette.accentSoft else palette.segmentBg, 9f)
        trimInputsRow.visibility = if (trimExpanded) View.VISIBLE else View.GONE

        ccChipBtn.setTextColor(if (subtitlesSelected) palette.accent else palette.textSecondary)
        ccChipBtn.background = UiKit.pillBg(this, if (subtitlesSelected) palette.accentSoft else palette.segmentBg, 9f)
    }

    // --- State Listeners ---

    override fun onEngineChanged(state: EngineState) {
        refreshUnifiedUpdatesUi()
    }

    override fun onActiveChanged(active: ActiveDownload?) {
        if (active == null) {
            activeCard.visibility = View.GONE
            lastActiveThumbPath = null
            return
        }

        activeCard.visibility = View.VISIBLE
        activeTitleText.text = active.title
        activeBadgeText.text = active.formatLabel

        if (active.queuedTitles.isNotEmpty()) {
            activeQueueChip.text = "+${active.queuedTitles.size} queued"
            activeQueueChip.visibility = View.VISIBLE
        } else {
            activeQueueChip.visibility = View.GONE
        }

        if (active.thumbnailPath != lastActiveThumbPath) {
            lastActiveThumbPath = active.thumbnailPath
            activeThumbFallback.setImageResource(
                when (active.kind) {
                    MediaKind.AUDIO -> R.drawable.ic_audio
                    MediaKind.PHOTO -> R.drawable.ic_photo
                    MediaKind.VIDEO -> R.drawable.ic_play
                }
            )
            ThumbLoader.load(active.thumbnailPath, activeThumbImage) { loaded ->
                activeThumbImage.visibility = if (loaded) View.VISIBLE else View.GONE
                activeThumbFallback.visibility = if (loaded) View.GONE else View.VISIBLE
            }
        }

        when (active.phase) {
            DownloadPhase.PREPARING -> {
                activeProgressBar.setActiveColor(palette.accent)
                activeProgressBar.setProgress(-1f)
                activeStatsText.text = active.statusNote.ifBlank { "Preparing download…" }
                activePauseResumeBtn.visibility = View.GONE
            }
            DownloadPhase.DOWNLOADING -> {
                activeProgressBar.setActiveColor(palette.accent)
                activeProgressBar.setProgress(active.progress, animate = true)
                val pct = active.progress.coerceIn(0f, 100f)
                val pctStr = if (pct >= 99.9f) "100%" else String.format("%.1f%%", pct)
                activeStatsText.text = active.statusNote.ifBlank {
                    buildString {
                        append(pctStr)
                        if (active.speedText.isNotEmpty()) append(" · ${active.speedText}")
                        if (active.etaText.isNotEmpty()) append(" · ${active.etaText}")
                    }
                }
                activePauseResumeBtn.visibility = if (active.canPause) View.VISIBLE else View.GONE
                activePauseResumeBtn.text = "Pause"
                activePauseResumeBtn.setTextColor(palette.accent)
                activePauseResumeBtn.background = UiKit.pillBg(this, palette.accentSoft, 9f)
            }
            DownloadPhase.PAUSED -> {
                activeProgressBar.setActiveColor(palette.warning)
                activeProgressBar.setProgress(active.progress.coerceAtLeast(0f), animate = false)
                activeStatsText.text = active.statusNote.ifBlank { "Paused" }
                activePauseResumeBtn.visibility = View.VISIBLE
                activePauseResumeBtn.text = "Resume"
                activePauseResumeBtn.setTextColor(palette.onAccent)
                activePauseResumeBtn.background = UiKit.pillBg(this, palette.accent, 9f)
            }
            DownloadPhase.PROCESSING -> {
                activeProgressBar.setActiveColor(palette.accent)
                activeProgressBar.setProgress(-1f)
                activeStatsText.text = active.statusNote.ifBlank { "Processing…" }
                activePauseResumeBtn.visibility = View.GONE
            }
            DownloadPhase.SAVING -> {
                activeProgressBar.setActiveColor(palette.positive)
                activeProgressBar.setProgress(100f, animate = true)
                activeStatsText.text = "Saving to gallery…"
                activePauseResumeBtn.visibility = View.GONE
            }
            DownloadPhase.IDLE -> Unit
        }
    }

    override fun onRecentsChanged(items: List<RecentDownload>) {
        val validIds = items.mapTo(HashSet()) { it.id }
        selectedRecentIds.retainAll(validIds)
        if (recentSelectionMode && items.isEmpty()) {
            recentSelectionMode = false
        }
        recentFilterBar.visibility = if (items.size >= 5) View.VISIBLE else View.GONE
        if (items.size < 5) activeFilter = RecentFilter.ALL
        filterUpdaters.forEach { it() }
        renderFilteredRecents(items)
    }

    private fun getFilteredRecents(allItems: List<RecentDownload>): List<RecentDownload> {
        return when (activeFilter) {
            RecentFilter.ALL -> allItems
            RecentFilter.VIDEO -> allItems.filter { it.kind == MediaKind.VIDEO }
            RecentFilter.AUDIO -> allItems.filter { it.kind == MediaKind.AUDIO }
            RecentFilter.PHOTO -> allItems.filter { it.kind == MediaKind.PHOTO }
        }
    }

    private fun enterRecentSelectionMode(initialSelectedId: String? = null) {
        recentSelectionMode = true
        if (initialSelectedId != null) {
            selectedRecentIds.add(initialSelectedId)
        }
        renderFilteredRecents(DownloadRepository.recentDownloads)
    }

    private fun exitRecentSelectionMode() {
        recentSelectionMode = false
        selectedRecentIds.clear()
        renderFilteredRecents(DownloadRepository.recentDownloads)
    }

    private fun toggleSelectAllFilteredRecents() {
        val filtered = getFilteredRecents(DownloadRepository.recentDownloads)
        if (filtered.isEmpty()) return
        val allSelected = filtered.all { it.id in selectedRecentIds }
        if (allSelected) {
            filtered.forEach { selectedRecentIds.remove(it.id) }
        } else {
            filtered.forEach { selectedRecentIds.add(it.id) }
        }
        renderFilteredRecents(DownloadRepository.recentDownloads)
    }

    private fun renderFilteredRecents(allItems: List<RecentDownload>) {
        val validIds = allItems.mapTo(HashSet()) { it.id }
        selectedRecentIds.retainAll(validIds)
        if (recentSelectionMode && allItems.isEmpty()) {
            recentSelectionMode = false
        }

        val filtered = getFilteredRecents(allItems)
        recentListContainer.removeAllViews()

        if (allItems.isEmpty()) {
            recentEmptyText.visibility = View.VISIBLE
            recentHeaderTitle.text = "Recent"
            recentHeaderTitle.setTextColor(palette.textSecondary)
            recentCountBadge.text = ""
            recentSelectBtn.visibility = View.GONE
            recentSelectAllBtn.visibility = View.GONE
            recentDoneBtn.visibility = View.GONE
            recentSelectionBar.visibility = View.GONE
            return
        }
        recentEmptyText.visibility = View.GONE

        if (recentSelectionMode) {
            val selectedItems = allItems.filter { it.id in selectedRecentIds }
            val selSize = UiKit.formatFileSize(selectedItems.sumOf { it.fileSizeBytes })
            recentHeaderTitle.text = "${selectedItems.size} selected"
            recentHeaderTitle.setTextColor(palette.textPrimary)
            recentCountBadge.text = if (selSize.isNotEmpty()) selSize else ""
            recentSelectBtn.visibility = View.GONE
            recentSelectAllBtn.visibility = if (filtered.isNotEmpty()) View.VISIBLE else View.GONE
            val allFilteredSelected = filtered.isNotEmpty() && filtered.all { it.id in selectedRecentIds }
            recentSelectAllBtn.text = if (allFilteredSelected) "Deselect all" else "Select all"
            recentDoneBtn.visibility = View.VISIBLE
            recentSelectionBar.visibility = View.VISIBLE

            val hasSelection = selectedItems.isNotEmpty()
            val hasLinks = selectedItems.any { it.sourceUrl.isNotBlank() }
            recentBulkShareBtn.alpha = if (hasSelection) 1f else 0.42f
            recentBulkShareBtn.isEnabled = hasSelection
            recentBulkLinksBtn.alpha = if (hasLinks) 1f else 0.42f
            recentBulkLinksBtn.isEnabled = hasLinks
            recentBulkDeleteBtn.alpha = if (hasSelection) 1f else 0.42f
            recentBulkDeleteBtn.isEnabled = hasSelection
        } else {
            recentHeaderTitle.text = "Recent"
            recentHeaderTitle.setTextColor(palette.textSecondary)
            val totalBytes = allItems.sumOf { it.fileSizeBytes }
            val totalSize = UiKit.formatFileSize(totalBytes)
            recentCountBadge.text = if (totalSize.isNotEmpty()) "${filtered.size} · $totalSize" else "${filtered.size}"
            recentSelectBtn.visibility = if (allItems.size >= 2) View.VISIBLE else View.GONE
            recentSelectAllBtn.visibility = View.GONE
            recentDoneBtn.visibility = View.GONE
            recentSelectionBar.visibility = View.GONE
        }

        filtered.forEachIndexed { idx, item ->
            if (!recentSelectionMode && idx > 0) {
                recentListContainer.addView(UiKit.makeDivider(this, palette))
            }
            recentListContainer.addView(buildRecentRow(item, idx))
        }
    }

    override fun onAppUpdateChanged(state: AppUpdateState) {
        when (state.phase) {
            AppUpdatePhase.IDLE, AppUpdatePhase.CHECKING -> {
                appUpdateCard.visibility = View.GONE
            }
            AppUpdatePhase.AVAILABLE -> {
                val rel = state.release ?: return
                appUpdateCard.visibility = View.VISIBLE
                appUpdateBar.visibility = View.GONE
                appUpdateDismiss.visibility = View.VISIBLE
                appUpdateAction.visibility = View.VISIBLE
                appUpdateAction.text = "Update"
                appUpdateTitle.text = "Falcon v${rel.versionName} available"
                val sizeStr = UiKit.formatFileSize(rel.sizeBytes)
                appUpdateMeta.text = if (sizeStr.isNotEmpty()) "$sizeStr · Tap to install in-app" else "Tap to install in-app"
            }
            AppUpdatePhase.DOWNLOADING -> {
                val rel = state.release ?: return
                appUpdateCard.visibility = View.VISIBLE
                appUpdateBar.visibility = View.VISIBLE
                appUpdateBar.setProgress(state.progress, animate = true)
                appUpdateDismiss.visibility = View.GONE
                appUpdateAction.visibility = View.GONE
                appUpdateTitle.text = "Downloading v${rel.versionName}…"
                val dl = UiKit.formatFileSize(state.downloadedBytes)
                val tot = UiKit.formatFileSize(state.totalBytes)
                appUpdateMeta.text = if (tot.isNotEmpty()) "$dl / $tot" else dl
            }
            AppUpdatePhase.READY_TO_INSTALL -> {
                val rel = state.release ?: return
                appUpdateCard.visibility = View.VISIBLE
                appUpdateBar.visibility = View.GONE
                appUpdateDismiss.visibility = View.VISIBLE
                appUpdateAction.visibility = View.VISIBLE
                appUpdateAction.text = "Install"
                appUpdateTitle.text = "Falcon v${rel.versionName} ready"
                appUpdateMeta.text = "Tap Install to update seamlessly"
            }
        }
        refreshUnifiedUpdatesUi()
    }

    override fun onMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // --- Recent Row, Multi-Select Actions & Native Bottom Sheets ---

    private fun mediaIconRes(kind: MediaKind): Int = when (kind) {
        MediaKind.AUDIO -> R.drawable.ic_audio
        MediaKind.PHOTO -> R.drawable.ic_photo
        MediaKind.VIDEO -> R.drawable.ic_play
    }

    private fun recentMetaLine(item: RecentDownload): String {
        val defaultExt = when (item.kind) {
            MediaKind.AUDIO -> "MP3"
            MediaKind.PHOTO -> "JPG"
            MediaKind.VIDEO -> "MP4"
        }
        val extBadge = item.filePath.substringAfterLast('.', defaultExt).uppercase().take(4)
        return listOf(
            extBadge,
            UiKit.formatFileSize(item.fileSizeBytes),
            UiKit.formatRelativeTime(item.timestampMs)
        ).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    private fun buildRecentRow(item: RecentDownload, indexInList: Int): View {
        val isSelected = recentSelectionMode && item.id in selectedRecentIds
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (recentSelectionMode) {
                background = UiKit.pillBg(
                    this@MainActivity,
                    if (isSelected) palette.accentSoft else Color.TRANSPARENT,
                    12f
                )
                setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (indexInList > 0) topMargin = dp(3f)
                }
            } else {
                setPadding(0, dp(8.5f), 0, dp(8.5f))
            }
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                if (recentSelectionMode) {
                    if (!selectedRecentIds.remove(item.id)) {
                        selectedRecentIds.add(item.id)
                    }
                    renderFilteredRecents(DownloadRepository.recentDownloads)
                } else {
                    openMedia(item)
                }
            }
            setOnLongClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.CLICK)
                if (recentSelectionMode) {
                    if (!selectedRecentIds.remove(item.id)) {
                        selectedRecentIds.add(item.id)
                    }
                    renderFilteredRecents(DownloadRepository.recentDownloads)
                } else {
                    showRecentMenu(item)
                }
                true
            }
        }

        if (recentSelectionMode) {
            val ringStroke = if (palette.isDark) Color.parseColor("#475B80") else Color.parseColor("#9EB0C9")
            val checkCircle = FrameLayout(this).apply {
                background = if (isSelected) {
                    UiKit.pillBg(this@MainActivity, palette.accent, 999f)
                } else {
                    UiKit.borderedRoundedBg(this@MainActivity, palette.inputBg, ringStroke, 999f).apply {
                        setStroke(dp(1.5f).coerceAtLeast(2), ringStroke)
                    }
                }
                layoutParams = LinearLayout.LayoutParams(dp(22f), dp(22f)).apply {
                    marginEnd = dp(11f)
                }
                if (isSelected) {
                    addView(ImageView(context).apply {
                        setImageResource(R.drawable.ic_check)
                        setColorFilter(palette.onAccent)
                        layoutParams = FrameLayout.LayoutParams(dp(13f), dp(13f), Gravity.CENTER)
                    })
                    scaleX = 0.82f
                    scaleY = 0.82f
                    animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
                }
            }
            row.addView(checkCircle)
        }

        val thumbFrame = FrameLayout(this).apply {
            background = UiKit.pillBg(
                this@MainActivity,
                if (item.kind == MediaKind.AUDIO) palette.accentSoft else palette.segmentBg,
                10f
            )
            UiKit.applyRoundedClip(this, 10f)
            layoutParams = LinearLayout.LayoutParams(dp(42f), dp(42f)).apply { marginEnd = dp(11f) }
        }
        val fallback = ImageView(this).apply {
            setImageResource(mediaIconRes(item.kind))
            setColorFilter(palette.accent)
            layoutParams = FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.CENTER)
        }
        val thumbImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        thumbFrame.addView(fallback)
        thumbFrame.addView(thumbImg)
        ThumbLoader.load(item.thumbnailPath, thumbImg) { loaded ->
            thumbImg.visibility = if (loaded) View.VISIBLE else View.GONE
            fallback.visibility = if (loaded) View.GONE else View.VISIBLE
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (!recentSelectionMode) marginEnd = dp(6f)
            }
        }
        infoCol.addView(TextView(this).apply {
            text = item.title
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        infoCol.addView(TextView(this).apply {
            text = recentMetaLine(item)
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2f), 0, 0)
        })

        row.addView(thumbFrame)
        row.addView(infoCol)

        if (!recentSelectionMode) {
            val shareBtn = makeCompactIconButton(R.drawable.ic_share, palette.textSecondary) {
                Haptics.perform(this, Haptics.Kind.TICK)
                shareMedia(item)
            }
            val deleteBtn = makeCompactIconButton(R.drawable.ic_delete, palette.textSecondary) {
                Haptics.perform(this, Haptics.Kind.CLICK)
                MediaStoreSaver.deleteMedia(this, item)
                DownloadRepository.removeRecent(this, item.id)
                Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
            }
            row.addView(shareBtn)
            row.addView(deleteBtn)
        }
        return row
    }

    private fun showRecentMenu(item: RecentDownload) {
        val actions = ArrayList<SheetAction>()
        actions.add(
            SheetAction(
                label = "Open",
                iconRes = mediaIconRes(item.kind),
                onClick = { openMedia(item) }
            )
        )
        actions.add(
            SheetAction(
                label = "Share",
                iconRes = R.drawable.ic_share,
                onClick = { shareMedia(item) }
            )
        )
        if (item.sourceUrl.isNotBlank() && item.kind == MediaKind.VIDEO) {
            actions.add(
                SheetAction(
                    label = "Re-download as Audio (MP3)",
                    iconRes = R.drawable.ic_audio,
                    subtitle = "Save original audio track as MP3",
                    onClick = {
                        requestOptionalNotificationPermissionOnce()
                        DownloadService.enqueue(
                            context = this,
                            url = item.sourceUrl,
                            title = item.title,
                            kind = MediaKind.AUDIO,
                            audioFormat = "mp3",
                            formatLabel = "Audio · MP3",
                            thumbPath = item.thumbnailPath
                        )
                    }
                )
            )
        }
        if (item.sourceUrl.isNotBlank()) {
            actions.add(
                SheetAction(
                    label = "Copy source link",
                    iconRes = R.drawable.ic_link,
                    subtitle = UrlExtractor.hostLabel(item.sourceUrl),
                    onClick = {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("link", item.sourceUrl))
                        prefs.lastDismissedClipboardUrl = item.sourceUrl
                        Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show()
                    }
                )
            )
        }
        if (DownloadRepository.recentDownloads.size >= 2) {
            actions.add(
                SheetAction(
                    label = "Select multiple",
                    iconRes = R.drawable.ic_check,
                    subtitle = "Share, copy links, or delete items",
                    onClick = { enterRecentSelectionMode(initialSelectedId = item.id) }
                )
            )
        }
        actions.add(
            SheetAction(
                label = "Delete",
                iconRes = R.drawable.ic_delete,
                destructive = true,
                onClick = {
                    MediaStoreSaver.deleteMedia(this, item)
                    DownloadRepository.removeRecent(this, item.id)
                    Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
                }
            )
        )

        UiKit.showBottomSheet(
            context = this,
            palette = palette,
            title = item.title,
            subtitle = recentMetaLine(item),
            thumbPath = item.thumbnailPath,
            fallbackIconRes = mediaIconRes(item.kind),
            actions = actions
        )
    }

    private fun showQueueSheet(titles: List<String>) {
        val listLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2f), dp(2f), dp(2f), dp(4f))
        }
        titles.forEachIndexed { idx, title ->
            if (idx > 0) {
                listLayout.addView(UiKit.makeDivider(this, palette))
            }
            val itemRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2f), dp(10f), dp(2f), dp(10f))
            }
            itemRow.addView(TextView(this).apply {
                text = "${idx + 1}"
                gravity = Gravity.CENTER
                setTextColor(palette.accent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                fontFeatureSettings = "tnum"
                background = UiKit.pillBg(this@MainActivity, palette.accentSoft, 8f)
                layoutParams = LinearLayout.LayoutParams(dp(24f), dp(24f)).apply {
                    marginEnd = dp(11f)
                }
            })
            itemRow.addView(TextView(this).apply {
                text = title
                setTextColor(palette.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            listLayout.addView(itemRow)
        }

        UiKit.showBottomSheet(
            context = this,
            palette = palette,
            title = "Queued (${titles.size})",
            subtitle = "Items download automatically in order",
            customContent = listLayout,
            secondaryLabel = "Close",
            primaryLabel = "Clear Queue",
            primaryDestructive = true,
            onPrimary = {
                DownloadService.clearQueue(this)
                Toast.makeText(this, "Queue cleared", Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun shareSelectedRecents() {
        val selected = DownloadRepository.recentDownloads.filter { it.id in selectedRecentIds }
        if (selected.isEmpty()) return
        val uris = ArrayList<Uri>(selected.size)
        selected.forEach { item ->
            try {
                uris.add(Uri.parse(item.mediaUri))
            } catch (_: Throwable) {
            }
        }
        if (uris.isEmpty()) {
            Toast.makeText(this, "Unable to share selected files", Toast.LENGTH_SHORT).show()
            return
        }
        val commonMime = when {
            selected.size == 1 -> selected.first().mimeType.ifBlank { "*/*" }
            selected.all { it.mimeType.startsWith("image/") } -> "image/*"
            selected.all { it.mimeType.startsWith("video/") } -> "video/*"
            selected.all { it.mimeType.startsWith("audio/") } -> "audio/*"
            else -> "*/*"
        }
        try {
            val intent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).apply {
                    type = commonMime
                    putExtra(Intent.EXTRA_STREAM, uris.first())
                    clipData = ClipData.newRawUri("media", uris.first())
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = commonMime
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    val clip = ClipData.newRawUri("media", uris.first())
                    for (i in 1 until uris.size) {
                        clip.addItem(ClipData.Item(uris[i]))
                    }
                    clipData = clip
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            startActivity(Intent.createChooser(intent, if (uris.size == 1) "Share" else "Share ${uris.size} items"))
        } catch (_: Throwable) {
            Toast.makeText(this, "Unable to share selected files", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copySelectedLinks() {
        val links = DownloadRepository.recentDownloads
            .filter { it.id in selectedRecentIds && it.sourceUrl.isNotBlank() }
            .map { it.sourceUrl }
            .distinct()
        if (links.isEmpty()) {
            Toast.makeText(this, "No source links in selection", Toast.LENGTH_SHORT).show()
            return
        }
        val joined = links.joinToString("\n")
        val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(if (links.size == 1) "link" else "links", joined))
        prefs.lastDismissedClipboardUrl = joined
        Toast.makeText(
            this,
            if (links.size == 1) "Link copied" else "${links.size} links copied",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun confirmDeleteSelectedRecents() {
        val selected = DownloadRepository.recentDownloads.filter { it.id in selectedRecentIds }
        if (selected.isEmpty()) return
        val count = selected.size
        val sizeStr = UiKit.formatFileSize(selected.sumOf { it.fileSizeBytes })
        val title = if (count == 1) "Delete 1 item?" else "Delete $count items?"
        val noun = if (count == 1) "this file" else "these files"
        val sizeClause = if (sizeStr.isNotEmpty()) " ($sizeStr)" else ""
        val message = "Deletes $noun$sizeClause from your device and Recent history."

        UiKit.showConfirmSheet(
            context = this,
            palette = palette,
            title = title,
            message = message,
            confirmLabel = if (count == 1) "Delete" else "Delete ($count)",
            cancelLabel = "Cancel",
            destructive = true
        ) {
            val idsToDelete = selected.mapTo(HashSet()) { it.id }
            val appCtx = applicationContext
            Thread {
                MediaStoreSaver.deleteMediaBatch(appCtx, selected)
                DownloadRepository.removeRecents(appCtx, idsToDelete)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        exitRecentSelectionMode()
                        Toast.makeText(
                            this,
                            if (count == 1) "Deleted" else "Deleted $count items",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }.start()
        }
    }

    // --- Small Helpers ---

    private fun refreshAccountSubtitles() {
        if (!::drawerIgAccountSubtitle.isInitialized) return
        val ig = CookieStore.hasCookies(this, CookieStore.Site.INSTAGRAM)
        drawerIgAccountSubtitle.text = if (ig) "Connected ✓ · Stories & Highlights ready" else "Sign in for Stories & Highlights"
        drawerIgAccountSubtitle.setTextColor(if (ig) palette.positive else palette.textSecondary)

        val yt = CookieStore.hasCookies(this, CookieStore.Site.YOUTUBE)
        drawerYtAccountSubtitle.text = if (yt) "Connected ✓ · Age-restricted ready" else "Optional · Age-restricted videos"
        drawerYtAccountSubtitle.setTextColor(if (yt) palette.positive else palette.textSecondary)
    }

    private fun makeToggleChip(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.pillBg(this@MainActivity, palette.segmentBg, 9f)
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            UiKit.attachPressScale(this, 0.94f)
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                onClick()
            }
        }
    }

    private fun makeTrimField(hintText: String): EditText {
        return EditText(this).apply {
            hint = hintText
            setHintTextColor(palette.textSecondary)
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            keyListener = DigitsKeyListener.getInstance("0123456789:")
            background = UiKit.borderedRoundedBg(this@MainActivity, palette.inputBg, palette.inputBorder, 10f)
            setPadding(dp(8f), 0, dp(8f), 0)
        }
    }

    private fun drawerSectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(palette.textSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.08f
        setPadding(dp(2f), dp(2f), 0, dp(6f))
    }

    private fun drawerMiniLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(palette.textSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        setPadding(dp(2f), dp(4f), 0, dp(5f))
    }

    private fun makeDrawerSwitchRow(title: String, checked: Boolean, onChanged: (Boolean) -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2f), dp(6f), 0, dp(6f))
            addView(TextView(context).apply {
                text = title
                setTextColor(palette.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(UiKit.createStyledSwitch(this@MainActivity, palette).apply {
                isChecked = checked
                setOnCheckedChangeListener { _, isChecked ->
                    onChanged(isChecked)
                    Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                }
            })
        }
    }

    private fun makeDrawerActionRow(
        title: String,
        subtitle: String,
        onClick: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val sub = TextView(this).apply {
            text = subtitle
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            fontFeatureSettings = "tnum"
            setPadding(0, dp(2f), 0, 0)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2f), dp(8.5f), dp(2f), dp(8.5f))
            setOnClickListener {
                Haptics.perform(this@MainActivity, Haptics.Kind.TICK)
                onClick()
            }
            addView(TextView(context).apply {
                text = title
                setTextColor(palette.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            addView(sub)
        }
        return row to sub
    }

    private fun buildDrawerFooterCredit(): View = TextView(this).apply {
        val prefix = "Made with "
        val heart = "♥"
        val suffix = " by "
        val author = "Rahul Kartikey"
        val ssb = SpannableStringBuilder("$prefix$heart$suffix$author")
        val heartStart = prefix.length
        ssb.setSpan(ForegroundColorSpan(palette.accent), heartStart, heartStart + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val authorStart = heartStart + 1 + suffix.length
        ssb.setSpan(ForegroundColorSpan(palette.textPrimary), authorStart, authorStart + author.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ssb.setSpan(StyleSpan(Typeface.BOLD), authorStart, authorStart + author.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text = ssb
        setTextColor(palette.textSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        gravity = Gravity.CENTER
    }

    private fun makeCompactIconButton(iconRes: Int, tint: Int, onClick: () -> Unit): ImageView {
        return ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(tint)
            val p = dp(8f)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f))
            UiKit.attachPressScale(this, 0.88f)
            setOnClickListener { onClick() }
        }
    }

    private fun refreshDrawerPresets() {
        drawerPresetUpdaters.forEach { it() }
    }

    private fun checkClipboardForUrl() {
        val raw = readClipboardRaw()
        val urls = UrlExtractor.extractAll(raw)
        val clipText = if (urls.size > 1) urls.joinToString("\n") else urls.firstOrNull()
        val currentText = urlInput.text?.toString()?.trim().orEmpty()
        if (clipText != null && clipText != currentText && clipText != prefs.lastDismissedClipboardUrl) {
            detectedClipboardUrl = clipText
            clipboardChipText.text = if (urls.size > 1) {
                "Copied ${urls.size} links · Tap to batch"
            } else {
                "Copied link · ${UrlExtractor.hostLabel(clipText)}"
            }
            clipboardChipRow.visibility = View.VISIBLE
        } else {
            detectedClipboardUrl = null
            clipboardChipRow.visibility = View.GONE
        }
    }

    private fun readClipboardRaw(): String? {
        return try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            clip.getItemAt(0).coerceToText(this)?.toString()
        } catch (_: Throwable) {
            null
        }
    }

    private fun openMedia(item: RecentDownload) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(item.mediaUri), item.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (_: Throwable) {
            Toast.makeText(this, "No app found or file was moved", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareMedia(item: RecentDownload) {
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = item.mimeType
                putExtra(Intent.EXTRA_STREAM, Uri.parse(item.mediaUri))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "Share"))
        } catch (_: Throwable) {
            Toast.makeText(this, "Unable to share file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
            Toast.makeText(this, "No browser found", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshLegacyPermissionRow() {
        val row = legacyStorageRow ?: return
        val granted = checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        row.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun requestOptionalNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (prefs.notifPermissionAsked) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        prefs.notifPermissionAsked = true
        try {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        } catch (_: Throwable) {
        }
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(urlInput.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val ACTION_FROM_TILE = "dev.falcon.app.action.FROM_TILE"
        const val EXTRA_PREFILL_URL = "prefill_url"
        private const val REQ_NOTIF = 1001
        private const val REQ_LEGACY_STORAGE = 1002
        private const val REQ_COOKIE_LOGIN = 1003
    }
}
