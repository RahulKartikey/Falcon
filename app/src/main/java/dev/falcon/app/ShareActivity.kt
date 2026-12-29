package dev.falcon.app

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class ShareActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var palette: ThemePalette

    private var cardView: LinearLayout? = null
    private val presetUpdaters = mutableListOf<() -> Unit>()
    private var selectedPreset = Prefs.SharePreset.BEST_VIDEO
    private var sharedUrl = ""
    private var dismissed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        palette = ThemePalette.of(this)

        val rawText = intent?.getStringExtra(Intent.EXTRA_TEXT)
            ?: intent?.getStringExtra(Intent.EXTRA_SUBJECT)
        val extractedList = UrlExtractor.extractAll(rawText)
        val extracted = extractedList.firstOrNull()
        if (extracted == null) {
            Toast.makeText(this, "No supported link found", Toast.LENGTH_SHORT).show()
            finishCleanly()
            return
        }

        // Multiple URLs, Instagram /p/ photo posts, /share/ links, Stories, Reddit, Facebook share, or Pure Playlists open Falcon's interactive picker
        val needsPicker = extractedList.size > 1 ||
            UrlExtractor.isInstagramPostPath(extracted) ||
            UrlExtractor.isInstagramStoryUrl(extracted) ||
            UrlExtractor.isInstagramShareUrl(extracted) ||
            UrlExtractor.isPurePlaylistUrl(extracted) ||
            UrlExtractor.isPinterestUrl(extracted) ||
            UrlExtractor.isRedditUrl(extracted) ||
            UrlExtractor.isFacebookShareUrl(extracted)

        if (needsPicker) {
            startActivity(Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_PREFILL_URL, if (extractedList.size > 1) extractedList.joinToString("\n") else extracted)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
            finishCleanly()
            return
        }

        sharedUrl = extracted
        selectedPreset = prefs.sharePreset

        if (prefs.autoDownloadOnShare) {
            Haptics.perform(this, Haptics.Kind.TICK)
            enqueueWithPreset(selectedPreset)
            Toast.makeText(this, "Falcon · Downloading…", Toast.LENGTH_SHORT).show()
            finishCleanly()
            return
        }

        UiKit.configureSystemBars(window, palette, translucent = true)
        val titleHint = extractTitleHint(rawText, sharedUrl)
        setContentView(buildMiniSheet(titleHint))
        presetUpdaters.forEach { it() }
        animateIn()
    }

    private fun buildMiniSheet(titleHint: String): View {
        val backdrop = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { dismissAndFinish() }
        }

        backdrop.setOnApplyWindowInsetsListener { v, insets ->
            val hPad = dp(18f)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(sys.left + hPad, sys.top + dp(16f), sys.right + hPad, sys.bottom + dp(20f))
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    insets.systemWindowInsetLeft + hPad,
                    insets.systemWindowInsetTop + dp(16f),
                    insets.systemWindowInsetRight + hPad,
                    insets.systemWindowInsetBottom + dp(20f)
                )
            }
            insets
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(22f)
                setColor(palette.panelBg)
                setStroke(dp(1f).coerceAtLeast(1), palette.panelBorder)
            }
            elevation = dpF(18f)
            setPadding(dp(16f), dp(15f), dp(16f), dp(15f))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_falcon_wordmark)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_START
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(25f))
        })
        header.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        header.addView(TextView(this).apply {
            text = UrlExtractor.hostLabel(sharedUrl)
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = UiKit.pillBg(this@ShareActivity, palette.accentSoft)
            setPadding(dp(9f), dp(3.5f), dp(9f), dp(3.5f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6f) }
        })
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(palette.textSecondary)
            val p = dp(5f)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(dp(28f), dp(28f))
            setOnClickListener {
                Haptics.perform(this@ShareActivity, Haptics.Kind.TICK)
                dismissAndFinish()
            }
        })
        card.addView(header)

        card.addView(TextView(this).apply {
            text = titleHint
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2f), dp(9f), dp(2f), dp(12f))
        })

        card.addView(
            UiKit.makeSegmentedControl(
                context = this,
                palette = palette,
                options = Prefs.SharePreset.entries.map { it.label },
                isSelected = { idx -> selectedPreset.id == idx },
                onSelect = { idx ->
                    selectedPreset = Prefs.SharePreset.fromId(idx)
                    prefs.sharePreset = selectedPreset
                    presetUpdaters.forEach { it() }
                },
                registry = presetUpdaters
            )
        )

        val dlBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = UiKit.accentButtonBg(this@ShareActivity, palette, 13f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)).apply {
                topMargin = dp(12f)
            }
            UiKit.attachPressScale(this, 0.97f)
            setOnClickListener {
                Haptics.perform(this@ShareActivity, Haptics.Kind.CLICK)
                enqueueWithPreset(selectedPreset)
                Toast.makeText(this@ShareActivity, "Downloading…", Toast.LENGTH_SHORT).show()
                dismissAndFinish()
            }
        }
        dlBtn.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_download)
            setColorFilter(palette.onAccent)
            layoutParams = LinearLayout.LayoutParams(dp(17f), dp(17f)).apply { marginEnd = dp(7f) }
        })
        dlBtn.addView(TextView(this).apply {
            text = "Quick Download"
            setTextColor(palette.onAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        card.addView(dlBtn)

        card.addView(TextView(this).apply {
            text = "Choose Quality · Trim · Playlist"
            gravity = Gravity.CENTER
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(8f), dp(11f), dp(8f), dp(2f))
            setOnClickListener {
                Haptics.perform(this@ShareActivity, Haptics.Kind.TICK)
                startActivity(Intent(this@ShareActivity, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_PREFILL_URL, sharedUrl)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                })
                dismissAndFinish()
            }
        })

        val maxCardWidth = minOf(resources.displayMetrics.widthPixels - dp(36f), dp(380f))
        val lp = FrameLayout.LayoutParams(maxCardWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        }

        cardView = card
        backdrop.addView(card, lp)
        return backdrop
    }

    private fun enqueueWithPreset(preset: Prefs.SharePreset) {
        prefs.lastDismissedClipboardUrl = sharedUrl
        when (preset) {
            Prefs.SharePreset.AUDIO_MP3 -> DownloadService.enqueue(
                context = this,
                url = sharedUrl,
                kind = MediaKind.AUDIO,
                audioFormat = "mp3",
                formatLabel = "Audio · MP3"
            )
            Prefs.SharePreset.VIDEO_1080 -> DownloadService.enqueue(
                context = this,
                url = sharedUrl,
                kind = MediaKind.VIDEO,
                sortSpec = "res:1080,vcodec:h264,ext:mp4:m4a",
                formatLabel = "Video · 1080p"
            )
            Prefs.SharePreset.VIDEO_720 -> DownloadService.enqueue(
                context = this,
                url = sharedUrl,
                kind = MediaKind.VIDEO,
                sortSpec = "res:720,vcodec:h264,ext:mp4:m4a",
                formatLabel = "Video · 720p"
            )
            Prefs.SharePreset.BEST_VIDEO -> DownloadService.enqueue(
                context = this,
                url = sharedUrl,
                kind = MediaKind.VIDEO,
                sortSpec = "res,ext:mp4:m4a",
                formatLabel = "Video · Best"
            )
        }
    }

    private fun animateIn() {
        val card = cardView ?: return
        card.alpha = 0f
        card.translationY = dpF(28f)
        card.scaleX = 0.96f
        card.scaleY = 0.96f
        card.animate()
            .alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setDuration(210L)
            .setInterpolator(PathInterpolator(0.2f, 0.95f, 0.25f, 1f))
            .start()
    }

    private fun dismissAndFinish() {
        if (dismissed) return
        dismissed = true
        val card = cardView ?: run { finishCleanly(); return }
        card.animate()
            .alpha(0f).translationY(dpF(20f)).scaleX(0.97f).scaleY(0.97f)
            .setDuration(140L)
            .withEndAction { finishCleanly() }
            .start()
    }

    private fun finishCleanly() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun extractTitleHint(rawText: String?, url: String): String {
        val withoutUrl = rawText?.replace(url, "")?.trim().orEmpty()
        return if (withoutUrl.length >= 4) withoutUrl else url
    }
}
