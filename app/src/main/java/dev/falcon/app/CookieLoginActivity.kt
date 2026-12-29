package dev.falcon.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Minimal Seal-style optional local account login screen.
 * Signs in via Android's built-in WebView and saves only the site's cookies locally to private
 * storage (`filesDir/cookies/<site>.txt`) for `yt-dlp --cookies`.
 */
class CookieLoginActivity : Activity() {

    private lateinit var palette: ThemePalette
    private lateinit var site: CookieStore.Site
    private lateinit var webView: WebView
    private lateinit var statusHint: TextView
    private lateinit var saveBtn: TextView
    private lateinit var loadBar: PillProgressBarView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = ThemePalette.of(this)
        site = CookieStore.Site.fromId(intent.getStringExtra(EXTRA_SITE))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.pageBg)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(10f), dp(14f), dp(10f))
        }

        val closeBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(palette.textSecondary)
            val p = dp(6f)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { marginEnd = dp(8f) }
            setOnClickListener {
                Haptics.perform(this@CookieLoginActivity, Haptics.Kind.TICK)
                finish()
            }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
        }
        titleCol.addView(TextView(this).apply {
            text = "Connect ${site.displayName}"
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        statusHint = TextView(this).apply {
            text = "Sign in, then tap Save · Local on-device only"
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        titleCol.addView(statusHint)

        if (CookieStore.hasCookies(this, site)) {
            topBar.addView(closeBtn)
            topBar.addView(titleCol)
            topBar.addView(TextView(this).apply {
                text = "Clear"
                setTextColor(palette.danger)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                background = UiKit.pillBg(this@CookieLoginActivity, palette.dangerSoft, 9f)
                setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6f) }
                setOnClickListener {
                    Haptics.perform(this@CookieLoginActivity, Haptics.Kind.CLICK)
                    CookieStore.clear(this@CookieLoginActivity, site)
                    Toast.makeText(this@CookieLoginActivity, "${site.displayName} session cleared", Toast.LENGTH_SHORT).show()
                    setResult(RESULT_OK)
                    finish()
                }
            })
        } else {
            topBar.addView(closeBtn)
            topBar.addView(titleCol)
        }

        saveBtn = TextView(this).apply {
            text = "Save"
            setTextColor(palette.onAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.accentButtonBg(this@CookieLoginActivity, palette, 10f)
            setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            UiKit.attachPressScale(this, 0.94f)
            setOnClickListener {
                Haptics.perform(this@CookieLoginActivity, Haptics.Kind.CLICK)
                val count = CookieStore.saveFromWebView(this@CookieLoginActivity, site)
                val signedIn = CookieStore.hasWebViewAuthCookie(site)
                if (count > 0 && signedIn) {
                    Toast.makeText(this@CookieLoginActivity, "${site.displayName} connected locally", Toast.LENGTH_SHORT).show()
                    setResult(RESULT_OK)
                    finish()
                } else if (count > 0) {
                    Toast.makeText(this@CookieLoginActivity, "Please finish signing in first", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@CookieLoginActivity, "No session cookies yet — sign in first", Toast.LENGTH_SHORT).show()
                }
            }
        }
        topBar.addView(saveBtn)
        root.addView(topBar)

        loadBar = PillProgressBarView(this, palette.trackBg, palette.accent, 3.5f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4f))
        }
        root.addView(loadBar)
        root.addView(View(this).apply {
            setBackgroundColor(palette.cardBorder)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(0.8f).coerceAtLeast(1)
            )
        })

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            // Standard mobile Chrome UA without `; wv)` — shared with MediaInspector so IG/YT accept cookies seamlessly
            settings.userAgentString = CookieStore.WEBVIEW_UA

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (newProgress >= 100) {
                        loadBar.visibility = View.INVISIBLE
                    } else {
                        loadBar.visibility = View.VISIBLE
                        loadBar.setProgress(newProgress.toFloat(), animate = true)
                    }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString().orEmpty()
                    return !(u.startsWith("http://") || u.startsWith("https://"))
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    refreshSignedInHint()
                    view?.postDelayed({ if (!isFinishing && !isDestroyed) refreshSignedInHint() }, 900L)
                }
            }
        }
        root.addView(webView)

        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            insets
        }

        setContentView(root)
        UiKit.configureSystemBars(window, palette)
        webView.loadUrl(site.loginUrl)
    }

    private fun refreshSignedInHint() {
        if (CookieStore.hasWebViewAuthCookie(site)) {
            statusHint.text = "Signed in detected · Tap Save ✓"
            statusHint.setTextColor(palette.positive)
            saveBtn.text = "Save ✓"
            saveBtn.background = UiKit.pillBg(this, palette.positive, 10f)
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_SITE = "site"

        fun launch(context: Context, site: CookieStore.Site) {
            context.startActivity(Intent(context, CookieLoginActivity::class.java).apply {
                putExtra(EXTRA_SITE, site.id)
            })
        }

        fun launchForResult(activity: Activity, site: CookieStore.Site, requestCode: Int) {
            activity.startActivityForResult(
                Intent(activity, CookieLoginActivity::class.java).apply {
                    putExtra(EXTRA_SITE, site.id)
                },
                requestCode
            )
        }
    }
}
