package com.aether.reader.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.provider.Settings
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import java.util.regex.Pattern
import android.view.ViewGroup
import android.widget.*
import com.aether.reader.App
import com.aether.reader.data.*
import com.aether.reader.domain.display.*
import com.aether.reader.engine.*
import com.aether.reader.platform.FeatureFlag
import com.aether.reader.platform.FrontlightController
import com.aether.reader.platform.KeyEventDispatcher
import com.aether.reader.platform.OrientationManager
import com.aether.reader.platform.TtsController
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

class ReaderActivity : Activity(), ReaderView.Listener, FrontlightHost {

    override fun getFrontlightController(): FrontlightController? =
        if (::frontlight.isInitialized) frontlight else null
    override fun attachBaseContext(newBase: android.content.Context) {
        val p = Prefs(newBase)
        val lang = p.getEffectiveLanguage(newBase)
        val localized = L10n.applyLocale(newBase, lang)
        super.attachBaseContext(localized)
    }

    private lateinit var app: App
    private lateinit var rootFrame: FrameLayout
    private lateinit var view: ReaderView
    private lateinit var warmOverlay: View
    private lateinit var flash: View
    private lateinit var hud: TextView
    private lateinit var loadingCard: LinearLayout
    private lateinit var loadingText: TextView

    // Clean Minimalist Floating Overlay Controls
    private lateinit var overlayContainer: FrameLayout
    private lateinit var topBarTitle: TextView
    private lateinit var topBarSubtitle: TextView
    private lateinit var scrubberLabel: TextView
    private lateinit var scrubberSeek: SeekBar

    private lateinit var frontlight: FrontlightController
    private lateinit var keys: KeyEventDispatcher
    private lateinit var tts: TtsController
    data class TtsSentence(
        val index: Int,
        val startChar: Int,
        val endChar: Int,
        val text: String,
        val isDialogue: Boolean = false
    )

    private var ttsControlPanel: LinearLayout? = null
    private var ttsSentences = listOf<TtsSentence>()
    private var ttsSentenceIdx = 0
    private var ttsCurrentChapter = -1
    private var ttsStatusTv: TextView? = null
    private var ttsProgressTv: TextView? = null
    private var ttsPlayPauseBtn: TextView? = null
    private var ttsVoiceBadgeTv: TextView? = null
    private var ttsChapterLimitBtn: TextView? = null
    private var ttsVoiceSettingsBtn: TextView? = null
    private var ttsWakeLock: PowerManager.WakeLock? = null
    private var mediaSessionHelper: com.aether.reader.features.tts.MediaButtonSessionHelper? = null
    private var noisyReceiverRegistered: Boolean = false
    private val noisyAudioReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (ttsPlaybackRequested || (::tts.isInitialized && tts.speaking)) {
                    pauseTts()
                    toast(L10n.t("이어폰/블루투스 연결이 해제되어 낭독을 일시정지했습니다", "Audio disconnected — TTS paused"))
                }
            }
        }
    }
    private val ttsSpeedButtons = mutableListOf<Pair<Float, TextView>>()
    private lateinit var orientationMgr: OrientationManager
    private lateinit var strategy: DisplayStrategy
    private lateinit var path: String

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val pool = BitmapPoolImpl()
    private val engine = PagingEngineImpl(pool)
    private val handler = Handler(Looper.getMainLooper())

    private var book: BookEntity? = null
    @Volatile private var highlights: List<HighlightEntity> = emptyList()
        set(value) {
            field = value
            updateSplitMarksCache()
        }
    @Volatile private var cachedSplitMarks: Map<Int, Pair<List<Mark>, List<Mark>>> = emptyMap()
    private var cachedPalette: IntArray = intArrayOf()

    private fun updateSplitMarksCache() {
        val list = highlights
        val pal = cachedPalette
        if (pal.isEmpty()) return
        val map = HashMap<Int, Pair<ArrayList<Mark>, ArrayList<Mark>>>()
        for (h in list) {
            if (h.kind != 0) continue
            val pair = map.getOrPut(h.chapter) { Pair(ArrayList(), ArrayList()) }
            val col = pal[h.colorTag.coerceIn(0, 3)]
            val mark = Mark(h.startChar.toInt(), h.endChar.toInt(), h.style, col)
            if (h.style == 2) {
                pair.first.add(mark)
            } else {
                pair.second.add(mark)
            }
        }
        cachedSplitMarks = map
    }
    private var opened = false
    private var relayoutJob: Job? = null
    private var pendingRelayoutLoc: BookLocation? = null
    private var pendingRelayoutRawPage: Int = -1
    private var pagesSincePurge = 0
    private var edgeBase = 0f
    private val navHistory = NavigationHistoryManager()
    private var pomodoroSeconds = 25 * 60
    private var pageStartTimeMs: Long = System.currentTimeMillis()
    private var avgSecondsPerPage: Double = 45.0
    private var jumpSnackbar: Button? = null
    private var activeHighlightDeleteAnchor: View? = null
    private lateinit var bookmarkRibbonView: View

    private val autoTurnRunnable = object : Runnable {
        override fun run() {
            if (!app.prefs.autoTurnEnabled) return
            turn(forward = true, spatialGesture = false)
            val sec = app.prefs.autoTurnSeconds.coerceIn(10, 120)
            handler.postDelayed(this, sec * 1000L)
        }
    }

    private fun startAutoPageTurn() {
        handler.removeCallbacks(autoTurnRunnable)
        val sec = app.prefs.autoTurnSeconds.coerceIn(10, 120)
        handler.postDelayed(autoTurnRunnable, sec * 1000L)
        toast("핸즈프리 자동 책넘김 시작 (${sec}초 간격)")
    }

    private fun stopAutoPageTurn() {
        handler.removeCallbacks(autoTurnRunnable)
    }

    private fun resetAutoPageTurnTimer() {
        if (app.prefs.autoTurnEnabled) {
            handler.removeCallbacks(autoTurnRunnable)
            val sec = app.prefs.autoTurnSeconds.coerceIn(10, 120)
            handler.postDelayed(autoTurnRunnable, sec * 1000L)
        }
    }

    private class BookmarkRibbonView(context: Context, val isEink: Boolean) : View(context) {
        private val ribbonPath = Path()
        private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isEink) ReaderTheme.EINK_INK else 0xFFD32F2F.toInt()
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = if (isEink) 0xFF000000.toInt() else 0xFFB71C1C.toInt()
            strokeWidth = context.resources.displayMetrics.density * 1.2f
        }
        private val innerMarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = context.resources.displayMetrics.density * 1.2f
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val notch = h * 0.28f
            ribbonPath.reset()
            ribbonPath.moveTo(0f, 0f)
            ribbonPath.lineTo(w, 0f)
            ribbonPath.lineTo(w, h)
            ribbonPath.lineTo(w / 2f, h - notch)
            ribbonPath.lineTo(0f, h)
            ribbonPath.close()

            canvas.drawPath(ribbonPath, ribbonPaint)
            canvas.drawPath(ribbonPath, borderPaint)

            canvas.drawLine(w * 0.28f, h * 0.25f, w * 0.72f, h * 0.25f, innerMarkPaint)
            canvas.drawLine(w * 0.28f, h * 0.40f, w * 0.72f, h * 0.40f, innerMarkPaint)
        }
    }
    private val idleDim = Runnable {
        if (tts.speaking) {
            resetIdle()
            return@Runnable
        }
        if (::frontlight.isInitialized && ::strategy.isInitialized && strategy.kind != DisplayKind.LCD_OLED) {
            frontlight.dim()
        }
    }

    private val refreshController = object : PanelRefreshController {
        override fun requestRefresh(mode: RefreshMode) {
            if (mode == RefreshMode.PARTIAL) return
            pagesSincePurge = 0
            doFlash(mode)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as App
        L10n.applyLocale(this, app.prefs.getEffectiveLanguage(this))
        val rawPath = intent.getStringExtra("path") ?: intent.data?.toString() ?: run { finish(); return }
        path = Containers.normalizePath(rawPath)
        overridePendingTransition(0, 0)

        view = ReaderView(this).also { it.listener = this }
        warmOverlay = View(this).apply { isClickable = false; isFocusable = false }
        frontlight = FrontlightController(this, warmOverlay, app.prefs)
        configureEngine()
        frontlight.apply()
        flash = View(this).apply { visibility = View.GONE; setBackgroundColor(Color.BLACK) }
        hud = TextView(this).apply {
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xDD111111.toInt())
                cornerRadius = dp(8).toFloat()
            }
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            visibility = View.GONE
        }

        buildLoadingIndicator()
        buildFloatingOverlay()

        rootFrame = FrameLayout(this)
        rootFrame.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val isLcdDevice = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        bookmarkRibbonView = BookmarkRibbonView(this, !isLcdDevice).apply {
            visibility = View.GONE
            setOnClickListener {
                val bm = findCurrentPageBookmark()
                if (bm != null) {
                    scope.launch {
                        withContext(Dispatchers.IO) { app.db.highlights().delete(bm.id) }
                        highlights = withContext(Dispatchers.IO) { app.db.highlights().forBook(path) }
                        toast(L10n.t("북마크가 해제되었습니다", "Bookmark removed"))
                        updateBookmarkIndicator()
                    }
                }
            }
        }
        rootFrame.addView(
            bookmarkRibbonView,
            FrameLayout.LayoutParams(dp(28), dp(40), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(4)
                rightMargin = dp(14)
            }
        )
        rootFrame.addView(overlayContainer, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        rootFrame.addView(loadingCard, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        rootFrame.addView(warmOverlay, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        rootFrame.addView(flash, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        rootFrame.addView(hud, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        setContentView(rootFrame)
        view.hideSystemBars()

        orientationMgr = OrientationManager(this, app.prefs) {
            relayoutNow()
        }
        keys = KeyEventDispatcher(app.prefs) { perform(it, spatialGesture = false) }
        tts = TtsController(
            ctx = this,
            allowSpeaker = {
                if (::strategy.isInitialized) {
                    strategy.kind == DisplayKind.LCD_OLED
                } else {
                    app.hardware.spec.displayKind == DisplayKind.LCD_OLED || app.hardware.spec.isTablet
                }
            }
        ) { handler.post { if (tts.speaking) turn(true, speakAfter = true, spatialGesture = false) } }
        tts.onSentenceDone = {
            handler.post {
                if (tts.speaking) {
                    onTtsSentenceFinished()
                }
            }
        }
        tts.setSpeed(app.prefs.ttsSpeed)
        tts.setPitch(app.prefs.ttsPitch)
        if (app.prefs.ttsVoiceName.isNotBlank()) {
            tts.setVoiceByName(app.prefs.ttsVoiceName)
        }
        try {
            val filter = android.content.IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(noisyAudioReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(noisyAudioReceiver, filter)
            }
            noisyReceiverRegistered = true
        } catch (_: Throwable) {}
        mediaSessionHelper = com.aether.reader.features.tts.MediaButtonSessionHelper(
            context = this,
            handler = handler,
            onPlayPause = {
                if (ttsControlPanel?.visibility == View.VISIBLE) {
                    if (ttsPlaybackRequested || tts.speaking) pauseTts() else startOrResumeTts()
                } else {
                    openTtsControlPanel()
                }
            },
            onPlay = {
                if (ttsControlPanel?.visibility == View.VISIBLE) startOrResumeTts() else openTtsControlPanel()
            },
            onPause = {
                if (ttsControlPanel?.visibility == View.VISIBLE) pauseTts()
            },
            onNext = {
                if (ttsControlPanel?.visibility == View.VISIBLE) nextTtsSentence() else turn(true, spatialGesture = false)
            },
            onPrevious = {
                if (ttsControlPanel?.visibility == View.VISIBLE) prevTtsSentence() else turn(false, spatialGesture = false)
            }
        )

        engine.setListener(object : PagingListener {
            override fun onChapterLayoutFinished(chapter: Int, pageCount: Int) {
                runOnUiThread {
                    if (opened) {
                        updateProgressDisplay()
                        if (overlayContainer.visibility == View.VISIBLE) syncOverlayState()
                    }
                }
            }
        })

        scope.launch {
            book = withContext(Dispatchers.IO) {
                app.db.books().get(path) ?: app.db.books().get("file://$path")
            }
            highlights = withContext(Dispatchers.IO) {
                val h = app.db.highlights().forBook(path)
                if (h.isNotEmpty()) h else app.db.highlights().forBook("file://$path")
            }
            if (opened && !isFinishing && !isDestroyed) {
                updateBookmarkIndicator()
            }
        }
    }

    private fun buildLoadingIndicator() {
        loadingCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(18), dp(24), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                setStroke(dp(2), Color.BLACK)
                cornerRadius = dp(8).toFloat()
            }
            visibility = View.GONE
        }
        val icon = TextView(this).apply {
            text = "📖"
            textSize = 26f
            gravity = Gravity.CENTER
        }
        loadingText = TextView(this).apply {
            text = "도서 레이아웃 구성 중..."
            textSize = 13.5f
            setTextColor(Color.BLACK)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(8), 0, 0)
        }
        loadingCard.addView(icon)
        loadingCard.addView(loadingText)
    }

    private fun buildFloatingOverlay() {
        overlayContainer = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(0x18000000)
            setOnClickListener { hideOverlay() }
        }

        // 1. Top Floating Bar (Clean Minimalist style)
        val isEink = if (::strategy.isInitialized) strategy.kind != DisplayKind.LCD_OLED else true
        fun makeOverlayBarBg(): Drawable = if (isEink) {
            GradientDrawable().apply {
                setColor(ReaderTheme.EINK_CARD_BG)
                setStroke(dp(1), ReaderTheme.EINK_DIVIDER_CONTRAST, dp(4).toFloat(), dp(3).toFloat())
            }
        } else {
            GradientDrawable().apply {
                setColor(ReaderTheme.EINK_PAPER)
                setStroke(dp(1), ReaderTheme.EINK_BORDER)
            }
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeOverlayBarBg()
            isClickable = true
        }

        val backBtn = pillButton(L10n.t("← 서재", "← Library"), ReaderTheme.EINK_INK, ReaderTheme.EINK_CARD_BG, ReaderTheme.EINK_BORDER) {
            finish()
        }.apply {
            setPtSize(8f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
        }
        topBarTitle = TextView(this).apply {
            setPtSize(9f)
            setTextColor(ReaderTheme.EINK_INK)
            typeface = ReaderTheme.uiFontBold
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        topBarSubtitle = TextView(this).apply {
            setPtSize(7.5f)
            setTextColor(ReaderTheme.EINK_MUTED)
            typeface = ReaderTheme.uiFontRegular
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(topBarTitle)
        titleCol.addView(topBarSubtitle)

        val searchBtn = pillButton(L10n.t("🔍 검색", "🔍 Search"), ReaderTheme.EINK_INK, ReaderTheme.EINK_CARD_BG, ReaderTheme.EINK_BORDER) {
            hideOverlay()
            showSearchDialog()
        }.apply {
            setPtSize(8f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val bookmarkBtn = pillButton(L10n.t("🔖 북마크", "🔖 Bookmark"), ReaderTheme.EINK_INK, ReaderTheme.EINK_CARD_BG, ReaderTheme.EINK_BORDER) {
            hideOverlay()
            addBookmark()
        }.apply {
            setPtSize(8f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val moreBtn = pillButton(L10n.t("⚙ 설정", "⚙ Settings"), ReaderTheme.EINK_INK, ReaderTheme.EINK_CARD_BG, ReaderTheme.EINK_BORDER) {
            hideOverlay()
            showFullMenu()
        }.apply {
            setPtSize(8f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }

        topBar.addView(backBtn)
        topBar.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(searchBtn)
        topBar.addView(View(this), LinearLayout.LayoutParams(dp(6), 1))
        topBar.addView(bookmarkBtn)
        topBar.addView(View(this), LinearLayout.LayoutParams(dp(6), 1))
        topBar.addView(moreBtn)

        overlayContainer.addView(topBar, FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // 2. Bottom Floating Control Panel (Scrubber + Quick Actions)
        val bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = makeOverlayBarBg()
            isClickable = true
        }

        // Scrubber Card (Prev Chapter / Global Page Progress / Next Chapter + SeekBar)
        val scrubCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(6))
            background = cardDrawable(ReaderTheme.EINK_CARD_BG, 8, if (isEink) ReaderTheme.EINK_DIVIDER_CONTRAST else ReaderTheme.EINK_BORDER)
        }
        val scrubHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val prevChBtn = pillButton(L10n.t("◀ 이전 챕터", "◀ Prev Ch"), ReaderTheme.EINK_INK, ReaderTheme.EINK_PAPER, ReaderTheme.EINK_BORDER) {
            val curLoc = engine.currentLocation()
            if (curLoc.chapterIndex > 0) {
                pushHistoryAndJump(BookLocation(curLoc.chapterIndex - 1, 0L, 0f))
                syncOverlayState()
            } else toast(L10n.t("첫 번째 챕터입니다", "This is the first chapter"))
        }.apply {
            setPtSize(8f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        scrubberLabel = TextView(this).apply {
            setPtSize(8.2f)
            setTextColor(ReaderTheme.EINK_INK)
            gravity = Gravity.CENTER
            typeface = ReaderTheme.uiFontBold
            setLineSpacing(dp(2).toFloat(), 1f)
            maxLines = 2
        }
        val nextChBtn = pillButton(L10n.t("다음 챕터 ▶", "Next Ch ▶"), ReaderTheme.EINK_INK, ReaderTheme.EINK_PAPER, ReaderTheme.EINK_BORDER) {
            val curLoc = engine.currentLocation()
            if (curLoc.chapterIndex + 1 < engine.chapters.size) {
                pushHistoryAndJump(BookLocation(curLoc.chapterIndex + 1, 0L, 0f))
                syncOverlayState()
            } else toast(L10n.t("마지막 챕터입니다", "This is the last chapter"))
        }.apply {
            setPtSize(8f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        scrubHeader.addView(prevChBtn)
        scrubHeader.addView(scrubberLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        scrubHeader.addView(nextChBtn)
        scrubCard.addView(scrubHeader)

        // Page Scrubber SeekBar (Whole-Book Global Page Navigation with Chapter Tick Marks)
        scrubberSeek = com.aether.reader.features.viewer.ChapterTickSeekBar(this).apply {
            setPadding(dp(4), dp(8), dp(4), dp(4))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val (_, total) = engine.pageInfo()
                        val pct = if (total <= 1) 100 else ((p.toFloat() / (total - 1).coerceAtLeast(1)) * 100).toInt().coerceIn(0, 100)
                        val remP = (total - (p + 1)).coerceAtLeast(0)
                        val est = formatEstimatedTime(remP, avgSecondsPerPage)
                        val line1 = L10n.t("전체 ${p + 1} / $total 페이지  •  $pct%", "Page ${p + 1} / $total  •  $pct%")
                        val line2 = L10n.t("완독까지 $est", "$est to finish")
                        scrubberLabel.text = "$line1\n$line2"
                    }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {
                    navHistory.push(engine.currentLocation())
                }
                override fun onStopTrackingTouch(s: SeekBar?) {
                    val targetGlobalPage = (s?.progress ?: 0) + 1
                    scope.launch {
                        showResult(engine.goToGlobalPage(targetGlobalPage), 0)
                        syncOverlayState()
                        navHistory.pop()?.let { showJumpBackBar(it) }
                    }
                }
            })
        }
        scrubCard.addView(scrubberSeek)
        bottomPanel.addView(scrubCard, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        // Symmetrical 5-Item Quick Action Bar
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun addQuickBtn(label: String, onClick: () -> Unit) {
            val b = pillButton(label, ReaderTheme.EINK_INK, ReaderTheme.EINK_CARD_BG, ReaderTheme.EINK_BORDER) {
                hideOverlay()
                onClick()
            }.apply {
                setPtSize(7.8f)
                setPadding(dp(4), dp(8), dp(4), dp(8))
            }
            quickRow.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            })
        }
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        val isComic = (book?.format == "CBZ" || book?.format == "CBR" ||
            path.endsWith(".cbz", true) || path.endsWith(".cbr", true) ||
            (path.endsWith(".zip", true) && !path.endsWith(".fb2.zip", true) && book?.format != "FB2"))
        val isPdf = (book?.format == "PDF" || path.endsWith(".pdf", true))
        if (isComic) {
            addQuickBtn(L10n.t("🎨 만화설정", "🎨 Manga")) { showComicSettingsDialog() }
            addQuickBtn(L10n.t("☰ 목차", "☰ Contents")) { showTocAndNotesDialog() }
            addQuickBtn(L10n.t("☀ 화면/회전", "☀ Screen")) { frontlightAndDisplaySheet() }
            addQuickBtn(L10n.t("⚡ 보조도구", "⚡ Tools")) { showAdvancedFeaturesMenu() }
            if (!isLcd) {
                addQuickBtn(L10n.t("⟳ 잔상제거", "⟳ Refresh")) { perform(ReaderAction.FULL_REFRESH) }
            }
        } else if (isPdf) {
            addQuickBtn(L10n.t("📄 PDF설정", "📄 PDF")) { showPdfSettingsDialog() }
            addQuickBtn(L10n.t("☰ 목차", "☰ Contents")) { showTocAndNotesDialog() }
            addQuickBtn(L10n.t("☀ 화면/회전", "☀ Screen")) { frontlightAndDisplaySheet() }
            addQuickBtn(L10n.t("⚡ 보조도구", "⚡ Tools")) { showAdvancedFeaturesMenu() }
            if (!isLcd) {
                addQuickBtn(L10n.t("⟳ 잔상제거", "⟳ Refresh")) { perform(ReaderAction.FULL_REFRESH) }
            }
        } else {
            addQuickBtn(L10n.t("☰ 목차", "☰ Contents")) { showTocAndNotesDialog() }
            addQuickBtn(L10n.t("Aa 조판", "Aa Font")) { showTypographySheet() }
            addQuickBtn(L10n.t("☀ 화면/회전", "☀ Screen")) { frontlightAndDisplaySheet() }
            addQuickBtn(L10n.t("⚡ 보조도구", "⚡ Tools")) { showAdvancedFeaturesMenu() }
            if (!isLcd) {
                addQuickBtn(L10n.t("⟳ 잔상제거", "⟳ Refresh")) { perform(ReaderAction.FULL_REFRESH) }
            }
        }

        bottomPanel.addView(quickRow)
        overlayContainer.addView(bottomPanel, FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
    }

    private enum class ReaderMode { READING, OVERLAY, SELECTING, HIGHLIGHT_POPOVER, TTS }
    private var readerMode: ReaderMode = ReaderMode.READING

    /**
     * Unified interaction mode coordinator: entering any interactive mode automatically
     * cleans up mutually exclusive popups/overlays so features never conflict.
     */
    private fun enterReaderMode(next: ReaderMode) {
        if (next != ReaderMode.SELECTING) {
            if (activeSelectionBar != null || currentSelectionRange != null) {
                clearAllSelection()
            }
        }
        if (next != ReaderMode.HIGHLIGHT_POPOVER) {
            if (activeHighlightDeleteAnchor != null) {
                dismissHighlightDeleteButton()
            }
        }
        if (next != ReaderMode.OVERLAY) {
            if (::overlayContainer.isInitialized && overlayContainer.visibility == View.VISIBLE) {
                overlayContainer.visibility = View.GONE
                if (::view.isInitialized) view.hideSystemBars()
            }
        }
        readerMode = next
    }

    private fun toggleOverlay() {
        if (overlayContainer.visibility == View.VISIBLE) {
            hideOverlay()
        } else {
            enterReaderMode(ReaderMode.OVERLAY)
            syncOverlayState()
            overlayContainer.visibility = View.VISIBLE
        }
    }

    private fun hideOverlay() {
        overlayContainer.visibility = View.GONE
        view.hideSystemBars()
        if (readerMode == ReaderMode.OVERLAY) readerMode = ReaderMode.READING
    }

    private fun formatEstimatedTime(remainingPages: Int, secPerPage: Double): String {
        val totalSec = (remainingPages * secPerPage).toInt()
        val totalMin = (totalSec + 59) / 60
        return when {
            totalMin <= 0 -> L10n.t("곧 완독", "almost done")
            totalMin < 60 -> L10n.t("약 ${totalMin}분", "about ${totalMin}m")
            else -> {
                val h = totalMin / 60
                val m = totalMin % 60
                if (m == 0) L10n.t("약 ${h}시간", "about ${h}h") else L10n.t("약 ${h}시간 ${m}분", "about ${h}h ${m}m")
            }
        }
    }

    private fun syncOverlayState() {
        val b = book
        topBarTitle.text = (b?.title?.ifBlank { engine.bookTitle } ?: engine.bookTitle).ifBlank { "Aether SAGA" }
        val loc = engine.currentLocation()
        topBarSubtitle.text = engine.chapterTitle(loc.chapterIndex)
        val (pg, total) = engine.pageInfo()
        val pct = (loc.progress * 100).toInt().coerceIn(0, 100)
        val remPages = (total - pg).coerceAtLeast(0)
        val est = formatEstimatedTime(remPages, avgSecondsPerPage)
        val line1 = L10n.t("전체 $pg / $total 페이지  •  $pct%", "Page $pg / $total  •  $pct%")
        val line2 = L10n.t("완독까지 $est", "$est to finish")
        scrubberLabel.text = "$line1\n$line2"
        scrubberSeek.max = (total - 1).coerceAtLeast(0)
        scrubberSeek.progress = (pg - 1).coerceIn(0, (total - 1).coerceAtLeast(0))
        (scrubberSeek as? com.aether.reader.features.viewer.ChapterTickSeekBar)?.setChapterTicks(
            engine.chapterStartFractions(),
            isDarkTheme = false
        )
    }

    private fun updateProgressDisplay() {
        val (pg, total) = engine.pageInfo()
        val loc = engine.currentLocation()
        val pct = (loc.progress * 100).toInt().coerceIn(0, 100)
        view.statusChapter = engine.chapterTitle(loc.chapterIndex)
        val remPages = (total - pg).coerceAtLeast(0)
        val est = formatEstimatedTime(remPages, avgSecondsPerPage)
        val finishPart = L10n.t("완독 $est", "finish $est")
        view.statusProgress = "$pg / $total  •  $pct%  •  $finishPart"
        view.progressRatio = loc.progress
        book = book?.copy(chapter = loc.chapterIndex, charOffset = loc.charOffset, progress = loc.progress)
    }

    // ---- configuration -----------------------------------------------------------------

    private fun configureEngine() {
        engine.verticalTextEnabled = !engine.isImageBased && app.prefs.isBookVerticalText(path)
        val vw = if (view.width > 0) view.width else null
        val vh = if (view.height > 0) view.height else null
        strategy = app.profiles.detect(app.prefs.displaySettings(), vw, vh)
        val isLcd = app.isLcdMode(strategy)
        val bg: Int
        val fg: Int
        val dark: Boolean
        if (isLcd) {
            when (app.prefs.readingTheme) {
                "SEPIA" -> {
                    bg = ReaderTheme.SEPIA_PAPER
                    fg = ReaderTheme.SEPIA_INK
                    dark = false
                }
                "DARK" -> {
                    bg = ReaderTheme.DARK_SURFACE
                    fg = ReaderTheme.DARK_TEXT
                    dark = true
                }
                "OLED_BLACK" -> {
                    bg = ReaderTheme.TRUE_BLACK_PAPER
                    fg = ReaderTheme.TRUE_BLACK_INK
                    dark = true
                }
                else -> { // "WHITE"
                    bg = ReaderTheme.EINK_PAPER
                    fg = ReaderTheme.EINK_INK
                    dark = false
                }
            }
        } else {
            // E-Ink devices: pure paper off-white & deep ink black.
            // Software warm/sepia tints are strictly hidden and disabled to prevent optical contrast loss.
            bg = ReaderTheme.EINK_PAPER
            fg = ReaderTheme.EINK_INK
            dark = false
        }
        engine.fgColor = fg; engine.bgColor = bg
        engine.dropCapsEnabled = app.prefs.dropCaps
        engine.forcedEncoding = app.prefs.txtEncoding
        view.readingRulerEnabled = app.prefs.readingRuler
        view.isEinkDisplay = !isLcd
        if (::frontlight.isInitialized) {
            frontlight.isEink = !isLcd
        }
        engine.bitmapConfig = strategy.renderSpec.config
        view.bg = bg; view.fg = fg
        view.transition = PageTransition.INSTANT
        view.durationMs = 0
        val colorful = strategy.kind != DisplayKind.MONO_EINK
        val palette = if (colorful) intArrayOf(0xFFD32F2F.toInt(), 0xFF388E3C.toInt(), 0xFF1976D2.toInt(), 0xFFF9A825.toInt())
        else intArrayOf(Color.BLACK, 0xFF444444.toInt(), 0xFF777777.toInt(), 0xFFAAAAAA.toInt())
        val fixed = if (dark) palette.map { if (it == Color.BLACK) Color.WHITE else it }.toIntArray() else palette
        cachedPalette = fixed
        updateSplitMarksCache()
        engine.splitHighlightProvider = { ch ->
            cachedSplitMarks[ch] ?: Pair(emptyList(), emptyList())
        }
        engine.highlightProvider = { ch ->
            val pair = cachedSplitMarks[ch]
            if (pair != null) {
                pair.first + pair.second
            } else {
                highlights.filter { it.chapter == ch && it.kind == 0 }
                    .map { Mark(it.startChar.toInt(), it.endChar.toInt(), it.style, fixed[it.colorTag.coerceIn(0, 3)]) }
            }
        }
    }

    private fun typography(w: Int): TypographySpec {
        val p = app.prefs; val ls = strategy.layoutSpec
        val dm = resources.displayMetrics
        val fontPx = p.fontSizePt * dm.densityDpi / 72f
        val cols = ls.columns
        val gap = PagingEngineImpl.COLUMN_GAP
        val mv = (p.marginDp * dm.density * ls.marginScale).toInt()
        var mh = mv
        val maxW = ls.maxLineWidthEm * fontPx
        val colW = (w - 2 * mh - gap * (cols - 1)) / cols.toFloat()
        if (colW > maxW) mh = ((w - cols * maxW - gap * (cols - 1)) / 2).toInt()
        val footer = (dm.scaledDensity * 11f * 2.5f).toInt()
        return TypographySpec(p.useDocumentDefaults, p.fontPath.ifBlank { null }, p.fontSizePt, p.lineHeight,
            (p.paraSpacingDp * dm.density).toInt(), p.letterSpacingEm, mh, mv, mh, mv + footer,
            strategy.renderSpec.boldnessLevel)
    }

    private fun viewport() = Viewport(view.width, view.height, strategy.layoutSpec.columns, resources.displayMetrics.densityDpi)

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ActiveDialogRegistry.updateAll()
        app.profiles.onConfigurationChanged()
        val vw = if (view.width > 0) view.width else null
        val vh = if (view.height > 0) view.height else null
        strategy = app.profiles.detect(app.prefs.displaySettings(), vw, vh)
        if (opened && view.width > 0 && view.height > 0) {
            val isImgOrFixed = book?.format in listOf("PDF", "CBZ", "CBR", "EPUB") || engine.isImageBased
            relayoutNow(reopenContainer = isImgOrFixed)
        }
    }

    override fun onSizeReady(w: Int, h: Int) {
        scope.launch {
            configureEngine()
            if (!opened) {
                opened = true
                val showLoadJob = launch {
                    delay(250)
                    loadingText.text = "도서 분석 및 조판 중..."
                    loadingCard.visibility = View.VISIBLE
                }
                val b = withContext(Dispatchers.IO) {
                    app.db.books().get(path) ?: app.db.books().get("file://$path")
                }
                book = b
                try {
                    val resolvedFmt = b?.format?.let { runCatching { BookFormat.valueOf(it) }.getOrNull() }
                        ?: Containers.formatOf(path, this@ReaderActivity)
                        ?: BookFormat.TXT

                    var openPath = path
                    if (path.startsWith("content://")) {
                        try {
                            val localCandidate = Containers.resolveContentToFile(path, this@ReaderActivity, resolvedFmt, b?.title ?: "")
                            if (localCandidate.isNotBlank() && File(localCandidate).exists() && localCandidate != path) {
                                val oldPath = path
                                withContext(Dispatchers.IO) {
                                    app.db.books().updatePath(oldPath, localCandidate)
                                    app.db.highlights().updateBookPath(oldPath, localCandidate)
                                }
                                this@ReaderActivity.path = localCandidate
                                openPath = localCandidate
                                b?.let { book = it.copy(path = localCandidate) }
                            }
                        } catch (_: Throwable) {}
                    }

                    engine.open(openPath, resolvedFmt, typography(w), viewport(), this@ReaderActivity)

                    if (b != null) {
                        val liveTitle = engine.bookTitle.ifBlank { b.title }
                        val liveAuthor = engine.bookAuthor.ifBlank { b.author }
                        if (liveTitle != b.title || liveAuthor != b.author) {
                            book = b.copy(title = liveTitle, author = liveAuthor)
                        }
                    }
                    val jumpCh = intent.getIntExtra("jumpChapter", -1)
                    val jumpOffset = intent.getLongExtra("jumpOffset", -1L)
                    val loc = if (jumpCh >= 0 && jumpOffset >= 0L) {
                        BookLocation(jumpCh, jumpOffset, 0f)
                    } else {
                        BookLocation(b?.chapter ?: 0, b?.charOffset ?: 0L, b?.progress ?: 0f)
                    }
                    val res = engine.goTo(loc)
                    showLoadJob.cancel()
                    loadingCard.visibility = View.GONE
                    showResult(res, 0)
                    pullRemotePosition(b)
                } catch (e: Throwable) {
                    showLoadJob.cancel()
                    loadingCard.visibility = View.GONE
                    Toast.makeText(this@ReaderActivity, "도서를 열 수 없습니다: ${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                    return@launch
                }
            } else {
                val isImgOrFixed = book?.format in listOf("PDF", "CBZ", "CBR", "EPUB") || engine.isImageBased
                relayoutNow(reopenContainer = isImgOrFixed)
            }
        }
    }

    /** Re-layout while keeping the reader's place without blanking the current page bitmap. */
    private fun relayoutNow(reopenContainer: Boolean = false) {
        if (!opened || view.width <= 0 || view.height <= 0) return
        val targetLoc = pendingRelayoutLoc ?: engine.currentLocation()
        if (pendingRelayoutLoc == null) {
            pendingRelayoutLoc = targetLoc
            pendingRelayoutRawPage = if (reopenContainer && engine.isImageBased) {
                (engine as? PagingEngineImpl)?.rawPageForChapter(targetLoc.chapterIndex) ?: targetLoc.chapterIndex
            } else -1
        }
        val preservedRawPage = pendingRelayoutRawPage
        relayoutJob?.cancel()
        relayoutJob = scope.launch {
            configureEngine()
            val w = view.width.coerceAtLeast(100)
            val vp = viewport()
            val oldChapterCount = engine.chapters.size
            val oldRawPage = if (preservedRawPage >= 0) preservedRawPage else if (reopenContainer && engine.isImageBased) {
                (engine as? PagingEngineImpl)?.rawPageForChapter(targetLoc.chapterIndex) ?: targetLoc.chapterIndex
            } else -1
            if (reopenContainer) {
                val resolvedFmt = book?.format?.let { runCatching { BookFormat.valueOf(it) }.getOrNull() }
                    ?: Containers.formatOf(path, this@ReaderActivity)
                    ?: BookFormat.TXT
                engine.open(path, resolvedFmt, typography(w), vp, this@ReaderActivity)
            } else {
                engine.relayout(typography(w), vp)
            }
            val effectiveLoc = if (reopenContainer && engine.isImageBased && (oldRawPage >= 0 || (oldChapterCount > 0 && engine.chapters.size != oldChapterCount))) {
                val exactCh = if (oldRawPage >= 0) {
                    (engine as? PagingEngineImpl)?.chapterForRawPage(oldRawPage)
                } else null
                val mappedCh = exactCh ?: run {
                    val newTotal = engine.chapters.size.coerceAtLeast(1)
                    val ratio = (targetLoc.chapterIndex.toFloat() / oldChapterCount.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                    (ratio * newTotal).toInt().coerceIn(0, newTotal - 1)
                }
                BookLocation(mappedCh, 0L, targetLoc.progress)
            } else {
                targetLoc
            }
            val res = engine.goTo(effectiveLoc)
            pendingRelayoutLoc = null
            pendingRelayoutRawPage = -1
            showResult(res, 0)
            view.invalidate()
        }
    }

    // ---- paging ------------------------------------------------------------------------

    private fun showResult(r: PageResult, dir: Int) {
        dismissHighlightDeleteButton()
        if (!crossPageSelectionActive) {
            dismissSelectionBar()
            view.selectionRects = null
            currentSelectionRange = null
            selectionAnchorRange = null
        }
        when (r) {
            is PageResult.Ready -> {
                view.showPage(r.bitmap, dir)
                val now = System.currentTimeMillis()
                val elapsed = now - pageStartTimeMs
                pageStartTimeMs = now
                if (elapsed in 5_000L..180_000L) {
                    val sec = elapsed / 1000.0
                    avgSecondsPerPage = (avgSecondsPerPage * 0.7) + (sec * 0.3)
                    app.recordReadingSession(1, elapsed)
                }
                updateProgressDisplay()
                updateBookmarkIndicator()
                val loc = engine.currentLocation()
                checkPeriodicAutoSave(loc)
                if (crossPageSelectionActive) {
                    val anchor = selectionAnchorRange
                    val curSel = currentSelectionRange
                    if (anchor != null && curSel != null && loc.chapterIndex == anchor.chapterIndex) {
                        view.selectionRects = engine.selectionBounds(curSel)
                        showSelectionBar(curSel, continuingHint = true)
                    } else {
                        crossPageSelectionActive = false
                        if (curSel != null) {
                            view.selectionRects = null
                            showSelectionBar(curSel, continuingHint = false)
                            toast(L10n.t("챕터가 바뀌어 이전 챕터의 선택 영역을 유지합니다", "Chapter changed; keeping previous chapter selection"))
                        }
                    }
                }
                if (highlights.any { it.chapter == loc.chapterIndex && it.kind == 0 } || book?.format == "PDF" || path.endsWith(".pdf", true)) {
                    if (::strategy.isInitialized && strategy.kind != DisplayKind.LCD_OLED) {
                        view.postDelayed({
                            if (!isFinishing && !isDestroyed) {
                                doFlash(if (strategy.kind == DisplayKind.COLOR_EINK) RefreshMode.FULL_GC16 else RefreshMode.FULL_INVERT)
                            }
                        }, 50)
                    }
                }
                if (view.readingRulerEnabled) {
                    val targetY = if (view.rulerY > 0f) view.rulerY.toInt() else (view.height / 3).coerceAtLeast(100)
                    view.rulerSentenceRects = engine.sentenceBoundsAt(view.width / 2, targetY)
                }
            }
            PageResult.EndOfBook -> {
                if (crossPageSelectionActive) {
                    crossPageSelectionActive = false
                    currentSelectionRange?.let { showSelectionBar(it, continuingHint = false) }
                }
                val now = System.currentTimeMillis()
                val bTitle = book?.title?.ifBlank { null } ?: java.io.File(path).nameWithoutExtension
                val bAuthor = book?.author ?: ""
                app.recordBookCompleted(path, bTitle, bAuthor, now)
                if (app.prefs.autoTurnEnabled) {
                    app.prefs.autoTurnEnabled = false
                    stopAutoPageTurn()
                    toast("마지막 페이지에 도달하여 자동 책넘김을 종료합니다")
                } else {
                    toast("마지막 페이지입니다")
                }
            }
            PageResult.StartOfBook -> {
                if (crossPageSelectionActive) {
                    crossPageSelectionActive = false
                    currentSelectionRange?.let { showSelectionBar(it, continuingHint = false) }
                }
                toast("첫 페이지입니다")
            }
            is PageResult.Failure -> {
                if (crossPageSelectionActive) {
                    crossPageSelectionActive = false
                    currentSelectionRange?.let { showSelectionBar(it, continuingHint = false) }
                }
                toast("오류: ${r.cause.message}")
            }
        }
    }

    private fun turn(forward: Boolean, speakAfter: Boolean = false, spatialGesture: Boolean = true) {
        dismissHighlightDeleteButton()
        if (!crossPageSelectionActive) {
            dismissSelectionBar()
            view.selectionRects = null
            currentSelectionRange = null
            selectionAnchorRange = null
        }
        if (app.prefs.autoTurnEnabled) {
            resetAutoPageTurnTimer()
        }
        if (overlayContainer.visibility == View.VISIBLE) {
            hideOverlay()
            return
        }
        val isComicFile = (book?.format == "CBZ" || book?.format == "CBR" ||
            path.endsWith(".cbz", true) || path.endsWith(".cbr", true) ||
            (path.endsWith(".zip", true) && !path.endsWith(".fb2.zip", true) && book?.format != "FB2"))
        val isPdfFile = (book?.format == "PDF" || path.endsWith(".pdf", true))
        val isMangaRtl = when {
            isComicFile -> app.prefs.getBookDirection(path, app.prefs.comicDirection) == "RTL"
            isPdfFile -> app.prefs.getBookDirection(path, app.prefs.pdfDirection) == "RTL"
            else -> !engine.isImageBased && app.prefs.isBookVerticalText(path)
        }
        // Only invert spatial touch/swipe gestures for Right-to-Left Manga;
        // physical volume keys, Bluetooth remotes, and auto-turn always advance logically forward/backward.
        val actualForward = if (isMangaRtl && spatialGesture) !forward else forward

        scope.launch {
            val r = if (actualForward) engine.next() else engine.previous()
            showResult(r, if (actualForward) 1 else -1)
            if (r is PageResult.Ready) {
                pagesSincePurge++
                strategy.onPagePresented(pagesSincePurge, refreshController)
                if (speakAfter) speakPage()
            } else tts.stop()
        }
    }

    private fun doFlash(mode: RefreshMode) {
        val seq = if (mode == RefreshMode.FULL_GC16) listOf(Color.BLACK, Color.WHITE, Color.BLACK, Color.WHITE) else listOf(Color.BLACK, Color.WHITE)
        flash.visibility = View.VISIBLE
        var i = 0
        val step = object : Runnable {
            override fun run() {
                if (i < seq.size) { flash.setBackgroundColor(seq[i++]); handler.postDelayed(this, 85) } else flash.visibility = View.GONE
            }
        }
        handler.post(step)
    }

    // ---- ReaderView.Listener -------------------------------------------------------------

    override fun onAnyTouch() { resetIdle() }

    override fun onSingleTap(x: Float, y: Float): Boolean {
        if (activeSelectionBar != null && selectionAnchorRange != null && !engine.isImageBased) {
            val anchor = selectionAnchorRange!!
            if (anchor.chapterIndex != engine.currentLocation().chapterIndex) {
                return false
            }
            val extended = engine.extendSelectionToSentenceAt(anchor, x.toInt(), y.toInt())
            if (extended != null && extended != currentSelectionRange) {
                currentSelectionRange = extended
                view.selectionRects = engine.selectionBounds(extended)
                showSelectionBar(extended, continuingHint = crossPageSelectionActive)
            }
            return true
        }
        if (activeHighlightDeleteAnchor != null) {
            dismissHighlightDeleteButton()
            return true
        }
        if (overlayContainer.visibility == View.VISIBLE) {
            hideOverlay()
            return true
        }
        if (ttsControlPanel?.visibility == View.VISIBLE) {
            val hit = engine.hitTest(x.toInt(), y.toInt())
            if (hit != null && ttsSentences.isNotEmpty()) {
                val tappedIdx = ttsSentences.indexOfFirst {
                    hit.startChar >= it.startChar && hit.startChar <= it.endChar
                }
                if (tappedIdx >= 0) {
                    ttsSentenceIdx = tappedIdx
                    startOrResumeTts()
                    return true
                }
            }
        }
        val loc = engine.currentLocation()
        if (!engine.isImageBased) {
            val fnId = engine.footnoteIdAt(x.toInt(), y.toInt())
            if (fnId != null) {
                val notes = engine.footnotesForCurrentChapter()
                val noteBody = notes[fnId] ?: notes.entries.firstOrNull { it.key.equals(fnId, ignoreCase = true) }?.value
                if (!noteBody.isNullOrBlank()) {
                    val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
                    val isDark = app.prefs.dark && isLcd
                    InlineFootnoteResolver.show(
                        this,
                        L10n.t("각주 ($fnId)", "Footnote ($fnId)"),
                        noteBody,
                        isDark,
                        isLcd = isLcd
                    )
                    return true
                }
            }
        }
        val pageHighlights = highlights.filter { it.chapter == loc.chapterIndex && it.kind == 0 }
        for (h in pageHighlights) {
            val rects = engine.selectionBounds(TextRange(h.chapter, h.startChar, h.endChar, h.quote))
            if (!rects.isNullOrEmpty()) {
                val hit = rects.any { r ->
                    x >= (r.left - dp(8)) && x <= (r.right + dp(8)) &&
                    y >= (r.top - dp(8)) && y <= (r.bottom + dp(8))
                }
                if (hit) {
                    showHighlightDeleteAnchor(h, rects.last())
                    return true
                }
            }
        }
        return false
    }

    private fun dismissHighlightDeleteButton() {
        activeHighlightDeleteAnchor?.let {
            rootFrame.removeView(it)
            activeHighlightDeleteAnchor = null
        }
    }

    private fun showHighlightDeleteAnchor(h: HighlightEntity, lastRect: RectF) {
        enterReaderMode(ReaderMode.HIGHLIGHT_POPOVER)
        dismissHighlightDeleteButton()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(ReaderTheme.EINK_CARD_BG)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), ReaderTheme.EINK_INK)
            }
            setPadding(dp(4), dp(2), dp(4), dp(2))
            elevation = dp(4).toFloat()
        }

        val memoLabel = if (h.note.isNotBlank()) L10n.t("✎ 메모 보기", "✎ View Note") else L10n.t("✎ 메모", "✎ Note")
        val memoBtn = TextView(this).apply {
            text = memoLabel
            setPtSize(7.8f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(ReaderTheme.EINK_INK)
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener {
                dismissHighlightDeleteButton()
                inputDialog(L10n.t("독서 메모", "Reading Note"), initial = h.note, multiline = true) { newNote ->
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            app.db.highlights().updateNote(h.id, newNote)
                            this@ReaderActivity.highlights = app.db.highlights().forBook(path)
                        }
                        showResult(engine.refreshCurrent(), 0)
                        toast(if (newNote.isNotBlank()) L10n.t("메모가 저장되었습니다", "Note saved") else L10n.t("메모가 삭제되었습니다", "Note deleted"))
                    }
                }
            }
        }

        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)

        val sep = View(this).apply {
            setBackgroundColor(if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_DIVIDER_CONTRAST)
        }

        val delBtn = TextView(this).apply {
            text = L10n.t("✕ 삭제", "✕ Delete")
            setPtSize(7.8f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(ReaderTheme.EINK_INK)
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener {
                dismissHighlightDeleteButton()
                scope.launch {
                    withContext(Dispatchers.IO) { app.db.highlights().delete(h.id) }
                    this@ReaderActivity.highlights = withContext(Dispatchers.IO) { app.db.highlights().forBook(path) }
                    showResult(engine.refreshCurrent(), 0)
                    toast(L10n.t("하이라이트가 삭제되었습니다", "Highlight deleted"))
                }
            }
        }

        container.addView(memoBtn)
        container.addView(sep, LinearLayout.LayoutParams(dp(1), dp(16)))

        // Universal SNS Share shortcut (available on both LCD/OLED and E-Ink)
        val snsBtn = TextView(this).apply {
            text = L10n.t("📢 SNS 공유", "📢 Share")
            setPtSize(7.8f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(if (isLcd) ReaderTheme.ACCENT_PRIMARY_BLUE else ReaderTheme.EINK_INK)
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener {
                dismissHighlightDeleteButton()
                val bTitle = (book?.title?.ifBlank { null } ?: engine.bookTitle.ifBlank { null } ?: File(path).nameWithoutExtension)
                val bAuthor = book?.author?.ifBlank { null } ?: engine.bookAuthor
                scope.launch {
                    val coverBmp = decodeCoverSampledOnIo(book?.coverPath)
                    if (!isFinishing && !isDestroyed) {
                        AndroidShareHelper.showSnsShareDialog(this@ReaderActivity, bTitle, bAuthor, h.quote, h.note.ifBlank { null }, isEink = !isLcd, coverBitmap = coverBmp)
                    }
                }
            }
        }
        container.addView(snsBtn)
        val sep2 = View(this).apply {
            setBackgroundColor(if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_DIVIDER_CONTRAST)
        }
        container.addView(sep2, LinearLayout.LayoutParams(dp(1), dp(16)))

        if (isLcd && app.prefs.geminiAiEnabled) {
            val isDark = isLcd && (app.prefs.readingTheme == "DARK" || app.prefs.readingTheme == "OLED_BLACK")
            val geminiBtn = TextView(this).apply {
                text = L10n.t("✨ Gemini", "✨ Gemini")
                setPtSize(7.8f)
                typeface = ReaderTheme.uiFontBold
                setTextColor(if (isDark) 0xFF60A5FA.toInt() else (if (isLcd) ReaderTheme.ACCENT_PRIMARY_BLUE else ReaderTheme.EINK_INK))
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(dp(6), dp(4), dp(6), dp(4))
                setOnClickListener {
                    dismissHighlightDeleteButton()
                    val bTitle = (book?.title?.ifBlank { null } ?: engine.bookTitle.ifBlank { null } ?: File(path).nameWithoutExtension)
                    val bAuthor = book?.author?.ifBlank { null } ?: engine.bookAuthor
                    val chTitle = engine.chapterTitle(engine.currentLocation().chapterIndex)
                    GeminiDialogHelper.show(
                        activity = this@ReaderActivity,
                        bookTitle = bTitle,
                        bookAuthor = bAuthor,
                        chapterTitle = chTitle,
                        quote = h.quote,
                        highlight = h,
                        isLcd = isLcd,
                        isDark = isDark,
                        onSearchInBook = { keyword ->
                            scope.launch {
                                val matches = engine.search(keyword, 50)
                                if (matches.isEmpty()) {
                                    toast(L10n.t("본문 검색 결과가 없습니다: \"$keyword\"", "No matches found: \"$keyword\""))
                                } else {
                                    showSearchResultsDialog(matches, keyword)
                                }
                            }
                        },
                        onSaveMemo = { noteText ->
                            scope.launch {
                                val newNote = if (h.note.isNotBlank()) "${h.note}\n\n$noteText" else noteText
                                withContext(Dispatchers.IO) { app.db.highlights().updateNote(h.id, newNote) }
                                this@ReaderActivity.highlights = withContext(Dispatchers.IO) { app.db.highlights().forBook(path) }
                                showResult(engine.refreshCurrent(), 0)
                            }
                        },
                        onShareQuote = {
                            val coverBmp = book?.coverPath?.let { p -> if (java.io.File(p).exists()) android.graphics.BitmapFactory.decodeFile(p) else null }
                            AndroidShareHelper.showSnsShareDialog(this@ReaderActivity, bTitle, bAuthor, h.quote, h.note.ifBlank { null }, isEink = !isLcd, coverBitmap = coverBmp)
                        }
                    )
                }
            }
            container.addView(geminiBtn)
            val sepGemini = View(this).apply {
                setBackgroundColor(if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_DIVIDER_CONTRAST)
            }
            container.addView(sepGemini, LinearLayout.LayoutParams(dp(1), dp(16)))
        }

        container.addView(delBtn)

        val totalW = dp(295)
        val totalH = dp(32)
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels

        var targetX = (lastRect.right - dp(24)).toInt()
        var targetY = (lastRect.top - totalH - dp(4)).toInt()

        val maxX = (screenW - totalW - dp(8)).coerceAtLeast(dp(8))
        val maxY = (screenH - totalH - dp(8)).coerceAtLeast(dp(8))
        targetX = targetX.coerceIn(dp(8), maxX)
        targetY = targetY.coerceIn(dp(8), maxY)

        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = targetX
            topMargin = targetY
        }
        rootFrame.addView(container, lp)
        activeHighlightDeleteAnchor = container
    }

    override fun onRulerMove(x: Float, y: Float) {
        val rects = engine.sentenceBoundsAt(x.toInt(), y.toInt())
        view.rulerSentenceRects = rects
    }
    override fun onZone(row: Int, col: Int) {
        if (overlayContainer.visibility == View.VISIBLE) {
            hideOverlay()
            return
        }
        perform(app.prefs.zoneAction(row, col), spatialGesture = true)
    }
    override fun onSwipePage(forward: Boolean) { turn(forward, spatialGesture = true) }
    override fun onEdgeStart(side: Int) { edgeBase = if (side == 0) app.prefs.brightness else app.prefs.warmth }

    override fun onTwoFingerVertical(delta: Float) {
        val v = (app.prefs.brightness + delta).coerceIn(0.01f, 1f)
        frontlight.setBrightness(v)
        showHud("밝기 ${(v * 100).toInt()}%")
    }

    override fun onTwoFingerHorizontal(delta: Float) {
        val step = if (delta > 0) 1 else -1
        val n = (app.prefs.fontSizePt + step).coerceIn(5, 36)
        if (n != app.prefs.fontSizePt) {
            app.prefs.fontSizePt = n
            showHud("글꼴 크기 ${n}pt")
            relayoutNow()
        }
    }

    override fun onEdgeMove(side: Int, delta: Float) {
        val v = (edgeBase + delta).coerceIn(0f, 1f)
        if (side == 0) { frontlight.setBrightness(v); showHud("밝기 ${(v * 100).toInt()}%") }
        else { frontlight.setWarmth(v); showHud("색온도 ${(v * 100).toInt()}%") }
    }

    private suspend fun decodeCoverSampledOnIo(coverPath: String?): Bitmap? {
        if (coverPath.isNullOrBlank()) return null
        return withContext(Dispatchers.IO) {
            com.aether.reader.data.decodeSampledBitmapFile(coverPath, 720, 1024)
        }
    }

    private var currentSelectionRange: TextRange? = null
    private var selectionAnchorRange: TextRange? = null
    private var crossPageSelectionActive: Boolean = false
    private var activeSelectionBar: View? = null
    private var lastSelectionDragMs: Long = 0L
    private var hasPendingDrag: Boolean = false
    private var pendingDragX: Int = 0
    private var pendingDragY: Int = 0

    private fun dismissSelectionBar() {
        activeSelectionBar?.let {
            try { rootFrame.removeView(it) } catch (_: Throwable) {}
            activeSelectionBar = null
        }
    }

    private fun clearAllSelection() {
        crossPageSelectionActive = false
        hasPendingDrag = false
        dismissSelectionBar()
        currentSelectionRange = null
        selectionAnchorRange = null
        view.selectionRects = null
    }

    private var pendingLongPressImage: Bitmap? = null

    override fun onSelectionStart(x: Int, y: Int) {
        enterReaderMode(ReaderMode.SELECTING)
        clearAllSelection()
        pendingLongPressImage = null

        // Option A: Detect EPUB/HTML block image or CBZ/ZIP comic page on long-press
        if (!engine.isImageBased) {
            val imgBmp = engine.imageBitmapAt(x, y)
            if (imgBmp != null) {
                pendingLongPressImage = imgBmp
                return
            }
        } else {
            val fmt = (book?.format ?: File(path).extension).uppercase()
            if (fmt == "CBZ" || fmt == "CBR" || fmt == "ZIP") {
                val pageBmp = engine.currentPageBitmapCopy()
                if (pageBmp != null) {
                    pendingLongPressImage = pageBmp
                    return
                }
            }
        }

        val r = engine.hitTest(x, y) ?: run {
            readerMode = ReaderMode.READING
            return
        }
        selectionAnchorRange = r
        currentSelectionRange = r
        lastSelectionDragMs = System.currentTimeMillis()
        view.selectionRects = engine.selectionBounds(r)
    }

    override fun onSelectionDrag(x: Int, y: Int) {
        if (pendingLongPressImage != null) return
        val anchor = selectionAnchorRange ?: return
        val now = System.currentTimeMillis()
        // On E-Ink, throttle drag redraws to ~7fps (~140ms) to avoid 60Hz partial-refresh ghosting & lag
        if (view.isEinkDisplay && now - lastSelectionDragMs < 140L) {
            pendingDragX = x
            pendingDragY = y
            hasPendingDrag = true
            return
        }
        hasPendingDrag = false
        val extended = engine.extendSelection(anchor, x, y)
        val prev = currentSelectionRange
        if (prev != null && prev.startChar == extended.startChar && prev.endChar == extended.endChar) return
        lastSelectionDragMs = now
        currentSelectionRange = extended
        view.selectionRects = engine.selectionBounds(extended)
    }

    override fun onSelectionEnd() {
        val img = pendingLongPressImage
        if (img != null) {
            pendingLongPressImage = null
            readerMode = ReaderMode.READING
            showImageActionMenu(img)
            return
        }
        if (hasPendingDrag) {
            hasPendingDrag = false
            selectionAnchorRange?.let { anchor ->
                val extended = engine.extendSelection(anchor, pendingDragX, pendingDragY)
                currentSelectionRange = extended
                view.selectionRects = engine.selectionBounds(extended)
            }
        }
        val r = currentSelectionRange
        if (r == null) {
            clearAllSelection()
            return
        }
        if (engine.isImageBased) {
            showSelectionMenu(r)
        } else {
            showSelectionBar(r, continuingHint = false)
        }
    }

    override fun onSelectionCancel() {
        pendingLongPressImage = null
        clearAllSelection()
    }

    override fun onLongPress(x: Int, y: Int) {
        // Option A: EPUB/HTML inline block images -> immediate fullscreen zoom & card share menu
        if (!engine.isImageBased) {
            val imgBmp = engine.imageBitmapAt(x, y)
            if (imgBmp != null) {
                showImageActionMenu(imgBmp)
                return
            }
        } else {
            // CBZ/CBR/ZIP comic pages -> immediate image zoom & card share menu
            val fmt = (book?.format ?: File(path).extension).uppercase()
            if (fmt == "CBZ" || fmt == "CBR" || fmt == "ZIP") {
                val pageBmp = engine.currentPageBitmapCopy()
                if (pageBmp != null) {
                    showImageActionMenu(pageBmp)
                    return
                }
            }
        }
        val r = engine.hitTest(x, y) ?: return
        selectionAnchorRange = r
        currentSelectionRange = r
        view.selectionRects = engine.selectionBounds(r)
        if (engine.isImageBased) {
            showSelectionMenu(r)
        } else {
            showSelectionBar(r, continuingHint = false)
        }
    }

    private fun showImageActionMenu(imageBitmap: Bitmap) {
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        val bTitle = (book?.title?.ifBlank { null } ?: engine.bookTitle.ifBlank { null } ?: File(path).nameWithoutExtension)
        val bAuthor = book?.author?.ifBlank { null } ?: engine.bookAuthor

        val optZoom = L10n.t("🔍 이미지 확대 보기", "🔍 Zoom Image")
        val optShareCard = L10n.t("📢 이미지 독서 카드 공유", "📢 Share as Image Reading Card")
        val optSaveRaw = L10n.t("💾 원본 이미지 갤러리 저장", "💾 Save Original Image to Gallery")
        val optCancel = L10n.t("취소", "Cancel")

        val options = listOf(optZoom, optShareCard, optSaveRaw, optCancel)
        listDialog(L10n.t("🖼 이미지 옵션", "🖼 Image Options"), options) { idx ->
            when (options[idx]) {
                optZoom -> com.aether.reader.features.viewer.ImageZoomDialog.show(
                    activity = this,
                    sourceBitmap = imageBitmap,
                    bookTitle = bTitle,
                    isEink = !isLcd,
                    onShareCard = { orientedBmp ->
                        com.aether.reader.features.share.ImageCardRenderer.showImageShareDialog(
                            activity = this,
                            bookTitle = bTitle,
                            bookAuthor = bAuthor,
                            imageBitmap = orientedBmp,
                            isEink = !isLcd
                        )
                    },
                    onSaveRaw = { orientedBmp ->
                        com.aether.reader.features.share.ImageCardRenderer.saveRawImageToGallery(this, orientedBmp)
                    }
                )
                optShareCard -> com.aether.reader.features.share.ImageCardRenderer.showImageShareDialog(
                    activity = this,
                    bookTitle = bTitle,
                    bookAuthor = bAuthor,
                    imageBitmap = imageBitmap,
                    isEink = !isLcd
                )
                optSaveRaw -> com.aether.reader.features.share.ImageCardRenderer.saveRawImageToGallery(this, imageBitmap)
            }
        }
    }

    /**
     * E-Ink-optimized zero-drag Selection Adjustment & Cross-Page Continuation Bar.
     * Lets users expand by sentence or continue onto the next page with single crisp taps.
     */
    private fun showSelectionBar(r: TextRange, continuingHint: Boolean) {
        dismissSelectionBar()
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        val strokePx = ReaderTheme.einkStrokePx(this, isLcd)
        val bgCol = if (isLcd) Color.WHITE else ReaderTheme.EINK_PAPER
        val borderCol = if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_INK
        val inkCol = ReaderTheme.EINK_INK
        val mutedCol = ReaderTheme.EINK_MUTED

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(bgCol)
                cornerRadius = dp(10).toFloat()
                setStroke(strokePx, borderCol)
            }
            setPadding(dp(8), dp(6), dp(8), dp(6))
            elevation = if (isLcd) dp(6).toFloat() else 0f
            isClickable = true
            isFocusable = true
        }

        val cleanSnippet = r.text.replace(Regex("\\s+"), " ").trim()
        val headerText = if (continuingHint) {
            L10n.t("이어선택 중 · 끝 문장을 탭하세요 (${cleanSnippet.length}자)", "Continuing · Tap ending sentence (${cleanSnippet.length} chars)")
        } else {
            val preview = if (cleanSnippet.length > 34) cleanSnippet.take(34) + "…" else cleanSnippet
            "“$preview” (${cleanSnippet.length}${L10n.t("자", "c")})"
        }

        val headerTv = TextView(this).apply {
            text = headerText
            setPtSize(7.5f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(if (continuingHint && isLcd) ReaderTheme.ACCENT_PRIMARY_BLUE else mutedCol)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(4), 0, dp(4), dp(4))
        }
        bar.addView(headerTv)

        val isCompactW = resources.displayMetrics.widthPixels < dp(360)
        fun makeActionChip(label: String, emphasized: Boolean = false, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                setPtSize(if (isCompactW) 7.0f else 7.6f)
                typeface = ReaderTheme.uiFontBold
                setTextColor(if (emphasized) Color.WHITE else inkCol)
                gravity = Gravity.CENTER
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(if (isCompactW) 4 else 6), dp(5), dp(if (isCompactW) 4 else 6), dp(5))
                background = GradientDrawable().apply {
                    setColor(if (emphasized) (if (isLcd) ReaderTheme.ACCENT_PRIMARY_BLUE else inkCol) else (if (isLcd) 0xFFF3F4F6.toInt() else Color.WHITE))
                    cornerRadius = dp(6).toFloat()
                    setStroke(dp(1), if (emphasized) (if (isLcd) ReaderTheme.ACCENT_PRIMARY_BLUE else inkCol) else borderCol)
                }
                setOnClickListener { onClick() }
            }
        }

        val sameChapter = (r.chapterIndex == engine.currentLocation().chapterIndex)
        if (sameChapter) {
            // Row 1: Zero-drag E-Ink range tuning & Cross-Page Continuation
            val row1 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val prevSentBtn = makeActionChip(L10n.t("◀ 앞 문장", "◀ Prev")) {
                val cur = currentSelectionRange ?: return@makeActionChip
                val updated = engine.expandSelectionBySentence(cur, expandStart = true)
                currentSelectionRange = updated
                selectionAnchorRange = selectionAnchorRange?.let { a ->
                    a.copy(startChar = minOf(a.startChar, updated.startChar))
                } ?: updated
                view.selectionRects = engine.selectionBounds(updated)
                showSelectionBar(updated, continuingHint = crossPageSelectionActive)
            }
            val nextSentBtn = makeActionChip(L10n.t("뒤 문장 ▶", "Next ▶")) {
                val cur = currentSelectionRange ?: return@makeActionChip
                val updated = engine.expandSelectionBySentence(cur, expandStart = false)
                currentSelectionRange = updated
                view.selectionRects = engine.selectionBounds(updated)
                showSelectionBar(updated, continuingHint = crossPageSelectionActive)
            }
            val nextPageLabel = if (isCompactW) L10n.t("다음 페이지 ⏭", "Next Page ⏭") else L10n.t("다음 페이지 이어선택 ⏭", "Continue Next Page ⏭")
            val nextPageBtn = makeActionChip(nextPageLabel, emphasized = true) {
                crossPageSelectionActive = true
                turn(forward = true, spatialGesture = false)
            }
            row1.addView(prevSentBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(4) })
            row1.addView(nextSentBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(4) })
            row1.addView(nextPageBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.55f))
            bar.addView(row1, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })
        }

        // Row 2: Instant Save & Full Menu
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val solidBtn = makeActionChip(L10n.t("밑줄", "Underline")) {
            val cur = currentSelectionRange ?: return@makeActionChip
            clearAllSelection()
            saveHighlight(cur, 0, "")
        }
        val bgBtn = makeActionChip(L10n.t("배경", "Highlight")) {
            val cur = currentSelectionRange ?: return@makeActionChip
            clearAllSelection()
            saveHighlight(cur, 2, "")
        }
        val noteBtn = makeActionChip(L10n.t("✎ 메모", "✎ Note")) {
            val cur = currentSelectionRange ?: return@makeActionChip
            clearAllSelection()
            inputDialog(L10n.t("독서 메모 작성", "Write Reading Note"), multiline = true) { saveHighlight(cur, 0, it) }
        }
        val dictBtn = makeActionChip(L10n.t("📖 사전", "📖 Dict")) {
            val cur = currentSelectionRange ?: return@makeActionChip
            clearAllSelection()
            lookupInOfflineDict(cur.text)
        }
        val moreBtn = makeActionChip(L10n.t("더보기 ⋯", "More ⋯")) {
            val cur = currentSelectionRange ?: return@makeActionChip
            crossPageSelectionActive = false
            dismissSelectionBar()
            showSelectionMenu(cur)
        }
        val cancelBtn = makeActionChip("✕") {
            clearAllSelection()
        }
        row2.addView(solidBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(3) })
        row2.addView(bgBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(3) })
        row2.addView(noteBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(3) })
        row2.addView(dictBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(3) })
        row2.addView(moreBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(3) })
        row2.addView(cancelBtn, LinearLayout.LayoutParams(dp(32), ViewGroup.LayoutParams.WRAP_CONTENT))
        bar.addView(row2, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Smart placement: dock at bottom unless selection is near the bottom third, then dock at top;
        // cap width to 520dp so tablets/foldables/landscape keep a crisp, ergonomic bar width.
        val rects = view.selectionRects
        val selBottom = rects?.maxOfOrNull { it.bottom } ?: 0f
        val dockAtTop = rects != null && selBottom > (view.height * 0.65f)
        val gravity = if (dockAtTop) (Gravity.TOP or Gravity.CENTER_HORIZONTAL) else (Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        val availW = (resources.displayMetrics.widthPixels - dp(20)).coerceAtLeast(dp(240))
        val barW = minOf(availW, dp(520))
        val lp = FrameLayout.LayoutParams(barW, ViewGroup.LayoutParams.WRAP_CONTENT, gravity).apply {
            if (dockAtTop) topMargin = dp(14) else bottomMargin = dp(28)
        }
        rootFrame.addView(bar, lp)
        activeSelectionBar = bar
    }

    private fun showSelectionMenu(r: TextRange) {
        val chapterNotes = engine.footnotesForCurrentChapter()
        val hasFootnotes = chapterNotes.isNotEmpty() || r.text.contains(Regex("\\[\\d+]|\\[주\\d+]|\\*"))

        val optSolid = L10n.t("밑줄: 실선 (Solid)", "Underline: Solid")
        val optDotted = L10n.t("밑줄: 점선 (Dotted)", "Underline: Dotted")
        val optBg = L10n.t("하이라이트: 글자 배경색 (Background)", "Highlight: Background")
        val optNote = L10n.t("메모 추가 (Add Note)...", "Add Note...")
        val optGemini = L10n.t("✨ Gemini AI (Beta) 해석 & 토론", "✨ Gemini AI (Beta) Insights & Discussion")
        val optDict = L10n.t("📖 오프라인 사전 검색 (StarDict)", "📖 Offline Dictionary (StarDict)")
        val optVocab = L10n.t("📝 단어장에 추가 (Vocabulary)", "+ Add to Vocabulary")
        val optCopy = L10n.t("텍스트 복사 (Copy)", "Copy Text")
        val optFootnote = L10n.t("인라인 각주/미주 보기 (Footnote)", "View Footnote")
        val optShare = L10n.t("문장 공유하기 (이메일 · SNS)", "Share Quote (Email · SNS)")
        val optPageZoom = L10n.t("🔍 현재 페이지 확대 보기", "🔍 Zoom Page")
        val optPageCard = L10n.t("📢 현재 페이지 이미지 카드 공유", "📢 Share Page as Image Card")
        val optCancel = L10n.t("취소", "Cancel")

        val menuItems = ArrayList<String>()
        if (engine.isImageBased) {
            menuItems += optPageZoom
            menuItems += optPageCard
        }
        menuItems += optSolid
        menuItems += optDotted
        menuItems += optBg
        menuItems += optNote
        menuItems += optDict
        menuItems += optVocab
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        if (isLcd && app.prefs.geminiAiEnabled) {
            menuItems += optGemini
        }
        menuItems += optCopy
        if (hasFootnotes) menuItems += optFootnote
        menuItems += optShare
        menuItems += optCancel

        listDialog("“" + r.text.take(60) + "”", menuItems, onDismiss = { clearAllSelection() }) { idx ->
            clearAllSelection()
            val label = menuItems[idx]
            when (label) {
                optPageZoom -> {
                    val bmp = engine.currentPageBitmapCopy()
                    if (bmp != null) {
                        val bTitle = (book?.title?.ifBlank { null } ?: engine.bookTitle.ifBlank { null } ?: File(path).nameWithoutExtension)
                        val bAuthor = book?.author?.ifBlank { null } ?: engine.bookAuthor
                        com.aether.reader.features.viewer.ImageZoomDialog.show(
                            activity = this,
                            sourceBitmap = bmp,
                            bookTitle = bTitle,
                            isEink = !isLcd,
                            onShareCard = { oriented ->
                                com.aether.reader.features.share.ImageCardRenderer.showImageShareDialog(this, bTitle, bAuthor, oriented, !isLcd)
                            },
                            onSaveRaw = { oriented ->
                                com.aether.reader.features.share.ImageCardRenderer.saveRawImageToGallery(this, oriented)
                            }
                        )
                    }
                }
                optPageCard -> {
                    val bmp = engine.currentPageBitmapCopy()
                    if (bmp != null) {
                        val bTitle = (book?.title?.ifBlank { null } ?: engine.bookTitle.ifBlank { null } ?: File(path).nameWithoutExtension)
                        val bAuthor = book?.author?.ifBlank { null } ?: engine.bookAuthor
                        com.aether.reader.features.share.ImageCardRenderer.showImageShareDialog(this, bTitle, bAuthor, bmp, !isLcd)
                    }
                }
                optSolid -> saveHighlight(r, 0, "")
                optDotted -> saveHighlight(r, 1, "")
                optBg -> saveHighlight(r, 2, "")
                optNote -> inputDialog(L10n.t("독서 메모 작성", "Write Reading Note"), multiline = true) { saveHighlight(r, 0, it) }
                optDict -> lookupInOfflineDict(r.text)
                optVocab -> {
                    val word = com.aether.reader.features.dict.StarDictEngine.extractLookupWord(r.text).ifBlank { r.text.trim().take(40) }
                    com.aether.reader.features.vocab.VocabularyManager.addOrUpdate(
                        this,
                        com.aether.reader.features.vocab.VocabularyManager.VocabEntry(
                            word = word,
                            definition = "",
                            contextQuote = r.text.trim().take(180),
                            bookTitle = book?.title?.ifBlank { engine.bookTitle } ?: engine.bookTitle
                        )
                    )
                    toast(L10n.t("단어장에 추가되었습니다: $word", "Added to Vocabulary."))
                }
                optGemini -> {
                    val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
                    val isDark = isLcd && (app.prefs.readingTheme == "DARK" || app.prefs.readingTheme == "OLED_BLACK")
                    val bTitle = (book?.title?.ifBlank { null } ?: engine.bookTitle.ifBlank { null } ?: File(path).nameWithoutExtension)
                    val bAuthor = book?.author?.ifBlank { null } ?: engine.bookAuthor
                    val chTitle = engine.chapterTitle(engine.currentLocation().chapterIndex)
                    GeminiDialogHelper.show(
                        activity = this@ReaderActivity,
                        bookTitle = bTitle,
                        bookAuthor = bAuthor,
                        chapterTitle = chTitle,
                        quote = r.text,
                        highlight = null,
                        isLcd = isLcd,
                        isDark = isDark,
                        onSearchInBook = { keyword ->
                            scope.launch {
                                val matches = engine.search(keyword, 50)
                                if (matches.isEmpty()) {
                                    toast(L10n.t("본문 검색 결과가 없습니다: \"$keyword\"", "No matches found: \"$keyword\""))
                                } else {
                                    showSearchResultsDialog(matches, keyword)
                                }
                            }
                        },
                        onSaveMemo = { noteText ->
                            saveHighlight(r, 0, noteText)
                        },
                        onShareQuote = {
                            scope.launch {
                                val coverBmp = decodeCoverSampledOnIo(book?.coverPath)
                                if (!isFinishing && !isDestroyed) {
                                    AndroidShareHelper.showSnsShareDialog(this@ReaderActivity, bTitle, bAuthor, r.text, null, isEink = !isLcd, coverBitmap = coverBmp)
                                }
                            }
                        }
                    )
                }
                optCopy -> {
                    try {
                        val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        val clip = android.content.ClipData.newPlainText("Aether SAGA Selection", r.text)
                        clipboard.setPrimaryClip(clip)
                        toast(L10n.t("클립보드에 복사되었습니다", "Copied to clipboard"))
                    } catch (e: Throwable) {
                        toast(L10n.t("복사 실패: ${e.message}", "Copy failed: ${e.message}"))
                    }
                }
                optFootnote -> {
                    val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
                    val isDark = app.prefs.dark && (strategy.layoutSpec.allowDarkMode || strategy.kind == DisplayKind.LCD_OLED)
                    val body = if (chapterNotes.isNotEmpty()) {
                        chapterNotes.entries.joinToString("\n\n") { "• [${it.key}] ${it.value}" }
                    } else {
                        "선택 문장: ${r.text}"
                    }
                    InlineFootnoteResolver.show(this, L10n.t("각주 / 참고 노트", "Footnotes & Reference Notes"), body, isDark, isLcd = isLcd)
                }
                optShare -> showEmailShareDialog(toEntity(r, 0, ""))
            }
        }
    }

    private fun toEntity(r: TextRange, style: Int, note: String, kind: Int = 0): HighlightEntity {
        val bTitle = book?.title?.ifBlank { null } ?: engine.bookTitle.ifBlank { null } ?: File(path).nameWithoutExtension
        val bAuthor = book?.author ?: engine.bookAuthor
        return HighlightEntity(
            bookPath = path, kind = kind, chapter = r.chapterIndex, startChar = r.startChar, endChar = r.endChar,
            quote = r.text, note = note, style = style, colorTag = app.prefs.colorTag,
            progress = engine.currentLocation().progress, chapterTitle = engine.chapterTitle(r.chapterIndex),
            createdAt = System.currentTimeMillis(),
            bookTitle = bTitle,
            bookAuthor = bAuthor
        )
    }

    private fun saveHighlight(r: TextRange, style: Int, note: String) {
        scope.launch {
            withContext(Dispatchers.IO) { app.db.highlights().insert(toEntity(r, style, note)) }
            highlights = withContext(Dispatchers.IO) { app.db.highlights().forBook(path) }
            showResult(engine.refreshCurrent(), 0)
            toast("하이라이트가 저장되었습니다")
        }
    }

    // ---- actions -------------------------------------------------------------------------

    private fun perform(a: ReaderAction, spatialGesture: Boolean = false) {
        resetIdle()
        when (a) {
            ReaderAction.NEXT -> turn(true, spatialGesture = spatialGesture)
            ReaderAction.PREV -> turn(false, spatialGesture = spatialGesture)
            ReaderAction.FULL_REFRESH -> {
                if (strategy.kind != DisplayKind.LCD_OLED) {
                    pagesSincePurge = 0
                    doFlash(if (strategy.kind == DisplayKind.COLOR_EINK) RefreshMode.FULL_GC16 else RefreshMode.FULL_INVERT)
                }
            }
            ReaderAction.BOOKMARK -> addBookmark()
            ReaderAction.MENU -> toggleOverlay()
            ReaderAction.TOGGLE_DARK -> {
                if (strategy.layoutSpec.allowDarkMode || strategy.kind == DisplayKind.LCD_OLED) {
                    app.prefs.dark = !app.prefs.dark
                    app.prefs.readingTheme = if (app.prefs.dark) "DARK" else "WHITE"
                    configureEngine()
                    relayoutNow()
                } else {
                    toast("흑백 E-Ink 모드에서는 눈의 피로 및 잔상 방지를 위해 종이 테마가 고정됩니다")
                }
            }
            ReaderAction.NONE -> {}
        }
    }

    private fun findCurrentPageBookmark(): HighlightEntity? {
        val loc = engine.currentLocation()
        val range = (engine as? PagingEngineImpl)?.currentPageCharRange()
        return highlights.find { h ->
            h.kind == 1 && h.chapter == loc.chapterIndex &&
                (range == null || (h.startChar >= range.first && h.startChar < range.second))
        }
    }

    private fun updateBookmarkIndicator() {
        if (!::bookmarkRibbonView.isInitialized) return
        val bm = findCurrentPageBookmark()
        val lp = bookmarkRibbonView.layoutParams as? FrameLayout.LayoutParams
        if (lp != null) {
            val wantGravity = if (engine.verticalTextEnabled) (Gravity.TOP or Gravity.START) else (Gravity.TOP or Gravity.END)
            if (lp.gravity != wantGravity) {
                lp.gravity = wantGravity
                lp.leftMargin = if (engine.verticalTextEnabled) dp(14) else 0
                lp.rightMargin = if (engine.verticalTextEnabled) 0 else dp(14)
                bookmarkRibbonView.layoutParams = lp
            }
        }
        bookmarkRibbonView.visibility = if (bm != null) View.VISIBLE else View.GONE
    }

    private fun addBookmark() {
        val existing = findCurrentPageBookmark()
        if (existing != null) {
            scope.launch {
                withContext(Dispatchers.IO) { app.db.highlights().delete(existing.id) }
                highlights = withContext(Dispatchers.IO) { app.db.highlights().forBook(path) }
                toast(L10n.t("북마크가 해제되었습니다", "Bookmark removed"))
                updateBookmarkIndicator()
            }
            return
        }
        val loc = engine.currentLocation()
        val text = engine.currentPageText().trim().replace(Regex("\\s+"), " ").take(100).ifBlank { L10n.t("페이지 북마크", "Page bookmark") }
        val r = TextRange(loc.chapterIndex, loc.charOffset, loc.charOffset + 1, text)
        scope.launch {
            withContext(Dispatchers.IO) { app.db.highlights().insert(toEntity(r, 0, "", kind = 1)) }
            highlights = withContext(Dispatchers.IO) { app.db.highlights().forBook(path) }
            toast(L10n.t("🔖 북마크가 추가되었습니다", "🔖 Bookmark added"))
            updateBookmarkIndicator()
        }
    }

    // ---- Clean Minimalist Interactive Sheets & Dialogs --------------------------------------

    private fun sectionHeader(title: String): TextView = TextView(this).apply {
        text = title
        setPtSize(8f)
        setTextColor(ReaderTheme.EINK_MUTED)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(dp(2), dp(8), dp(2), dp(4))
    }

    private fun settingsCardContainer(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(8), dp(14), dp(8))
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        val bg = if (isLcd) ReaderTheme.EINK_CARD_BG_LIGHT else ReaderTheme.EINK_CARD_BG
        val border = if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_BORDER_CONTRAST
        val strokePx = ReaderTheme.einkStrokePx(this@ReaderActivity, isLcd)
        background = cardDrawable(bg, ReaderTheme.CORNER_CARD_DP, border, strokePx)
    }

    private fun thinDivider(): View {
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        return if (isLcd) {
            View(this).apply {
                setBackgroundColor(ReaderTheme.EINK_BORDER)
                layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
                    topMargin = dp(3)
                    bottomMargin = dp(3)
                }
            }
        } else {
            DottedDividerView(this, dotColor = 0xFF888888.toInt(), strokePx = dp(1)).apply {
                layoutParams = LinearLayout.LayoutParams(-1, dp(3)).apply {
                    topMargin = dp(3)
                    bottomMargin = dp(3)
                }
            }
        }
    }

    private fun showTypographySheet(onBack: (() -> Unit)? = null) {
        val p = app.prefs
        val doc = engine.documentStyle
        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            enableVisibleScrollbar()
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        scroll.addView(box)

        val valueUpdaters = ArrayList<() -> Unit>()
        lateinit var dlg: AlertDialog

        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        val sheetBtnBg = ReaderTheme.einkBtnBg(isLcd)
        val sheetBtnBorder = ReaderTheme.einkBtnBorder(isLcd)
        val sheetStroke = ReaderTheme.einkStrokePx(this, isLcd)

        fun ensureCustomMode() {
            if (p.useDocumentDefaults) p.useDocumentDefaults = false
        }

        // Section 1: 글꼴 및 문서 기준 (Font & Document Style Card)
        box.addView(sectionHeader(L10n.t("글꼴 및 문서 기준", "Font & Document Base")))
        val fontCard = settingsCardContainer()

        // Row 1: 현재 글꼴 + [글꼴 선택] (오른쪽 정렬)
        val fontRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val fontLabelCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val fontTitleTv = TextView(this).apply {
            text = L10n.t("현재 글꼴", "Current Font")
            setPtSize(9f)
            setTextColor(ReaderTheme.EINK_INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val fontSubTv = TextView(this).apply {
            setPtSize(7.5f)
            setTextColor(ReaderTheme.ACCENT_PRIMARY_BLUE)
        }
        val updateFontLabel = {
            fontSubTv.text = when (p.fontPath) {
                "" -> L10n.t("기본 (${doc.fontFamily})", "Default (${doc.fontFamily})")
                "SYSTEM_SERIF" -> L10n.t("시스템 명조 (Serif)", "System Serif")
                "SYSTEM_SANS" -> L10n.t("시스템 고딕 (Sans-Serif)", "System Sans-Serif")
                else -> {
                    val fn = File(p.fontPath).nameWithoutExtension.lowercase()
                    when {
                        fn.contains("carlito") -> "Carlito"
                        fn.contains("arimo") -> "Arimo"
                        fn.contains("literata") -> "Literata"
                        fn.contains("inter") -> "Inter"
                        fn.contains("batang") -> L10n.t("바탕체 (Batang)", "Batang Serif")
                        fn.contains("gounbam") -> L10n.t("카페24 고운밤", "Cafe24 Gounbam")
                        else -> File(p.fontPath).nameWithoutExtension
                    }
                }
            }
        }
        updateFontLabel()
        valueUpdaters += updateFontLabel
        fontLabelCol.addView(fontTitleTv)
        fontLabelCol.addView(fontSubTv)

        val changeFontBtn = pillButton(L10n.t("글꼴 선택", "Select Font"), ReaderTheme.EINK_INK, sheetBtnBg, sheetBtnBorder, sheetStroke) {
            dlg.dismiss()
            pickFont()
        }
        fontRow.addView(fontLabelCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        fontRow.addView(changeFontBtn)
        fontCard.addView(fontRow)
        fontCard.addView(thinDivider())

        // Row 2: 외부 폰트 추가 + [+ 폰트 추가] (오른쪽 정렬)
        val addFontRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val addFontLabel = TextView(this).apply {
            text = L10n.t("사용자 폰트 추가 (.ttf / .otf)", "Add Custom Font (.ttf / .otf)")
            setPtSize(9f)
            setTextColor(ReaderTheme.EINK_INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val addFontBtn = pillButton(L10n.t("+ 폰트 추가", "+ Add Font"), Color.WHITE, ReaderTheme.ACCENT_CHARCOAL) {
            dlg.dismiss()
            openFontPicker()
        }
        addFontRow.addView(addFontLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        addFontRow.addView(addFontBtn)
        fontCard.addView(addFontRow)
        fontCard.addView(thinDivider())

        // Row 3: TXT 문서 인코딩 + [인코딩 선택] (오른쪽 정렬)
        val encRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val encLabel = TextView(this).apply {
            text = L10n.t("TXT 문서 인코딩", "TXT Document Encoding")
            setPtSize(9f)
            setTextColor(ReaderTheme.EINK_INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val encBtn = pillButton(p.txtEncoding, ReaderTheme.EINK_INK, sheetBtnBg, sheetBtnBorder, sheetStroke) {
            dlg.dismiss()
            pickEncoding()
        }
        encRow.addView(encLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        encRow.addView(encBtn)
        fontCard.addView(encRow)
        fontCard.addView(thinDivider())

        // Row 4: 문서 원본 스타일 따르기 + 토글 스위치 (오른쪽 정렬)
        val docModeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val docModeLabel = TextView(this).apply {
            text = L10n.t("문서 원본 스타일 따르기", "Respect Original Book Styles")
            setPtSize(9f)
            setTextColor(ReaderTheme.EINK_INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        lateinit var docModeSwitch: ToggleSwitchView
        docModeSwitch = toggleSwitch(p.useDocumentDefaults) {
            p.useDocumentDefaults = !p.useDocumentDefaults
            valueUpdaters.forEach { it() }
            relayoutNow()
        }
        valueUpdaters += {
            docModeSwitch.isChecked = p.useDocumentDefaults
        }
        docModeRow.addView(docModeLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        docModeRow.addView(docModeSwitch)
        fontCard.addView(docModeRow)

        if (!engine.isImageBased) {
            fontCard.addView(thinDivider())
            val vertRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val vertLabel = TextView(this).apply {
                text = L10n.t("세로쓰기 (縦書き / 縱排)", "Vertical Text (Tategaki)")
                setPtSize(9f)
                setTextColor(ReaderTheme.EINK_INK)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            lateinit var vertSwitch: ToggleSwitchView
            vertSwitch = toggleSwitch(p.isBookVerticalText(path)) {
                val next = !p.isBookVerticalText(path)
                p.setBookVerticalText(path, next)
                vertSwitch.isChecked = next
                relayoutNow()
            }
            valueUpdaters += {
                vertSwitch.isChecked = p.isBookVerticalText(path)
            }
            vertRow.addView(vertLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            vertRow.addView(vertSwitch)
            fontCard.addView(vertRow)
        }
        box.addView(fontCard)

        // Section 2: 조판 수치 상세 조절 (Typography Steppers Card)
        box.addView(sectionHeader(L10n.t("조판 수치 상세 조절", "Typography & Layout Settings")))
        val stepCard = settingsCardContainer()

        fun addStepperRow(
            label: String,
            subLabel: String,
            isLast: Boolean = false,
            valueProvider: () -> String,
            onMinus: () -> Unit,
            onPlus: () -> Unit
        ) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val labelCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val titleTv = TextView(this).apply {
                text = label
                setPtSize(9f)
                setTextColor(ReaderTheme.EINK_INK)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            val subTv = TextView(this).apply {
                text = subLabel
                setPtSize(7.5f)
                setTextColor(ReaderTheme.EINK_MUTED)
            }
            labelCol.addView(titleTv)
            labelCol.addView(subTv)

            val valTv = TextView(this).apply {
                text = valueProvider()
                setPtSize(8.5f)
                setTextColor(ReaderTheme.ACCENT_PRIMARY_BLUE)
                typeface = ReaderTheme.uiFontBold
                gravity = Gravity.CENTER
                minWidth = dp(72)
            }
            val updateVal = { valTv.text = valueProvider() }
            valueUpdaters += updateVal

            val minusBtn = pillButton(" − ", ReaderTheme.EINK_INK, sheetBtnBg, sheetBtnBorder, sheetStroke) {
                onMinus()
                valueUpdaters.forEach { it() }
            }.apply { setPadding(dp(10), dp(5), dp(10), dp(5)) }
            val plusBtn = pillButton(" + ", ReaderTheme.EINK_INK, sheetBtnBg, sheetBtnBorder, sheetStroke) {
                onPlus()
                valueUpdaters.forEach { it() }
            }.apply { setPadding(dp(10), dp(5), dp(10), dp(5)) }
            row.addView(labelCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
            row.addView(minusBtn)
            row.addView(valTv)
            row.addView(plusBtn)
            stepCard.addView(row)
            if (!isLast) stepCard.addView(thinDivider())
        }

        addStepperRow(
            L10n.t("글자 크기", "Font Size"), L10n.t("기본 8pt (4 ~ 36pt)", "Default 8pt (4 ~ 36pt)"), false,
            { "${p.fontSizePt} pt" },
            { if (p.fontSizePt > 4) { p.fontSizePt -= 1; relayoutNow() } },
            { if (p.fontSizePt < 36) { p.fontSizePt += 1; relayoutNow() } }
        )
        addStepperRow(
            L10n.t("줄 간격", "Line Spacing"), L10n.t("기본 2.0배 (1.0 ~ 2.5배)", "Default 2.0x (1.0 ~ 2.5x)"), false,
            { if (p.useDocumentDefaults) L10n.t("원본(${"%.1f".format(doc.lineHeight)})", "Doc (${"%.1f".format(doc.lineHeight)})") else L10n.t("%.1f 배".format(p.lineHeight), "%.1fx".format(p.lineHeight)) },
            { ensureCustomMode(); if (p.lineHeight > 1.05f) { p.lineHeight = ((p.lineHeight * 10).toInt() - 1) / 10f; relayoutNow() } },
            { ensureCustomMode(); if (p.lineHeight < 2.5f) { p.lineHeight = ((p.lineHeight * 10).toInt() + 1) / 10f; relayoutNow() } }
        )
        addStepperRow(
            L10n.t("문단 간격", "Paragraph Spacing"), L10n.t("기본 2dp (0 ~ 28dp)", "Default 2dp (0 ~ 28dp)"), false,
            { if (p.useDocumentDefaults) L10n.t("원본(${doc.paragraphSpacingDp}dp)", "Doc (${doc.paragraphSpacingDp}dp)") else "${p.paraSpacingDp} dp" },
            { ensureCustomMode(); if (p.paraSpacingDp > 0) { p.paraSpacingDp -= 1; relayoutNow() } },
            { ensureCustomMode(); if (p.paraSpacingDp < 28) { p.paraSpacingDp += 1; relayoutNow() } }
        )
        addStepperRow(
            L10n.t("페이지 여백", "Side Margins"), L10n.t("기본 20dp (0 ~ 64dp)", "Default 20dp (0 ~ 64dp)"), false,
            { if (p.useDocumentDefaults) L10n.t("원본(${doc.marginHorizontalDp}dp)", "Doc (${doc.marginHorizontalDp}dp)") else "${p.marginDp} dp" },
            { ensureCustomMode(); if (p.marginDp >= 2) { p.marginDp -= 2; relayoutNow() } },
            { ensureCustomMode(); if (p.marginDp <= 64) { p.marginDp += 2; relayoutNow() } }
        )
        addStepperRow(
            L10n.t("글자 굵기", "Font Weight"), L10n.t("기본 1단계 (0 ~ 10단계)", "Default Level 1 (0 ~ 10)"), true,
            { L10n.t("${p.boldness} 단계", "Level ${p.boldness}") },
            { if (p.boldness > 0) { p.boldness -= 1; relayoutNow() } },
            { if (p.boldness < 10) { p.boldness += 1; relayoutNow() } }
        )
        box.addView(stepCard)

        // Reset Action Button at Bottom
        val resetBtn = pillButton(
            L10n.t("↺ 기본 설정 초기화 (8pt · 2.0배 · 문단 2dp · 여백 20dp)", "↺ Reset to Defaults (8pt · 2.0x · Para 2dp · Margin 20dp)"),
            ReaderTheme.EINK_INK,
            sheetBtnBg,
            sheetBtnBorder,
            sheetStroke
        ) {
            p.resetToDefaultStyle()
            valueUpdaters.forEach { it() }
            relayoutNow()
            toast(L10n.t("기본 뷰어 설정(8pt, 2.0배, 2dp, 20dp, 굵기 1단계)으로 복원되었습니다", "Restored to default viewer settings"))
        }
        box.addView(resetBtn, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        dlg = AlertDialog.Builder(this)
            .setTitle(L10n.t("Aa 글자 스타일 설정", "Aa Typography Settings"))
            .setView(scroll)
            .create()
        dlg.showWithOptimalWidth(this, enforceBalancedMargins = true, onBack = onBack)
    }

    private fun pickEncoding() {
        val options = listOf(
            "AUTO" to "자동 감지 (UTF-8 / CP949 / UTF-16)",
            "UTF-8" to "UTF-8 (표준 유니코드)",
            "x-windows-949" to "한국어 완성형 확장 (CP949 / EUC-KR)",
            "EUC-KR" to "한국어 EUC-KR",
            "Shift_JIS" to "일본어 (Shift-JIS)",
            "GB18030" to "중국어 간체 (GB18030)",
            "Big5" to "중국어 번체 (Big5)"
        )
        listDialog("TXT 문서 인코딩 선택", options.map { it.second }) { idx ->
            app.prefs.txtEncoding = options[idx].first
            relayoutNow(reopenContainer = true)
            toast("인코딩 변경: ${options[idx].second}")
        }
    }

    private fun showSearchDialog() {
        val isPdf = book?.format.equals("PDF", ignoreCase = true) || path.endsWith(".pdf", ignoreCase = true)
        if (engine.isImageBased && !isPdf) {
            toast(L10n.t("이미지/만화 문서는 페이지 슬라이더로 이동할 수 있습니다", "Image/comic books can be navigated via page slider"))
            return
        }
        inputDialog(L10n.t("본문 키워드 검색", "Search Keyword in Book"), "") { q ->
            val query = q.trim()
            if (query.isBlank()) return@inputDialog
            scope.launch {
                loadingText.text = L10n.t("본문에서 \"$query\" 검색 중...", "Searching for \"$query\" in book...")
                loadingCard.visibility = View.VISIBLE
                val matches = engine.search(query, 50)
                if (isFinishing || isDestroyed) return@launch
                loadingCard.visibility = View.GONE
                if (matches.isEmpty()) {
                    toast(L10n.t("검색 결과가 없습니다: \"$query\"", "No matches found: \"$query\""))
                } else {
                    showSearchResultsDialog(matches, query)
                }
            }
        }
    }

    private fun showSearchResultsDialog(matches: List<SearchMatch>, query: String) {
        lateinit var dlg: AlertDialog
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ReaderTheme.EINK_PAPER)
        }

        // Header container (검색 결과 건수 + 우측 X 닫기 버튼)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(18), dp(16), dp(14), dp(12))
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(this).apply {
            text = L10n.t("검색 결과 (${matches.size}건) - \"$query\"", "Search Results (${matches.size}) - \"$query\"")
            setPtSize(10f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(ReaderTheme.EINK_INK)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8)
        })

        val closeBtn = TextView(this).apply {
            text = "✕"
            setPtSize(12f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(ReaderTheme.EINK_INK)
            gravity = Gravity.CENTER
            val sz = dp(34)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            background = GradientDrawable().apply {
                setColor(0x00000000)
                cornerRadius = sz / 2f
            }
            setOnClickListener { dlg.dismiss() }
        }
        header.addView(closeBtn)
        root.addView(header)

        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)

        // 구분선
        val dividerLine = View(this).apply {
            setBackgroundColor(if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_DIVIDER_CONTRAST)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, if (isLcd) dp(1).coerceAtLeast(1) else dp(2))
        }
        root.addView(dividerLine)

        // 검색 결과 리스트뷰
        val listView = ListView(this).apply {
            divider = ColorDrawable(if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_DIVIDER_CONTRAST)
            dividerHeight = if (isLcd) dp(1).coerceAtLeast(1) else dp(2)
            enableVisibleScrollbar()
        }
        val adapter = object : ArrayAdapter<SearchMatch>(this, android.R.layout.simple_list_item_2, matches) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                val m = getItem(position) ?: return v
                val text1 = v.findViewById<TextView>(android.R.id.text1)
                val text2 = v.findViewById<TextView>(android.R.id.text2)
                text1?.apply {
                    text = m.chapterTitle
                    setPtSize(8f)
                    typeface = ReaderTheme.uiFontBold
                    setTextColor(ReaderTheme.EINK_MUTED)
                }
                text2?.apply {
                    text = m.snippet
                    setPtSize(9f)
                    typeface = ReaderTheme.uiFontRegular
                    setTextColor(ReaderTheme.EINK_INK)
                }
                v.setPadding(dp(18), dp(10), dp(18), dp(10))
                return v
            }
        }
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, position, _ ->
            val m = matches[position]
            dlg.dismiss()
            pushHistoryAndJump(BookLocation(m.chapterIndex, m.charOffset, 0f))
        }
        root.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        dlg = AlertDialog.Builder(this)
            .setView(root)
            .create()
        dlg.showWithOptimalWidth(this, enforceBalancedMargins = true)
    }

    private fun showTocAndNotesDialog() {
        val hlCount = highlights.count { it.kind == 0 }
        val bmCount = highlights.count { it.kind == 1 }
        val bTitle = (book?.title?.ifBlank { null } ?: engine.bookTitle.ifBlank { null } ?: File(path).nameWithoutExtension)
        val bAuthor = book?.author?.ifBlank { null } ?: engine.bookAuthor
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        val options = mutableListOf(
            L10n.t("📑 목차 이동 (총 ${engine.chapters.size}개 섹션)", "📑 Table of Contents (${engine.chapters.size} sections)"),
            L10n.t("🖍 하이라이트 및 북마크 ($hlCount / $bmCount)", "🖍 Highlights & Bookmarks ($hlCount / $bmCount)"),
            L10n.t("📦 하이라이트 압축파일(ZIP) 이메일 전송", "📦 Export Highlights (ZIP) via Email"),
            L10n.t("📢 독서 기록 공유 (카드 · 이메일)", "📢 Share Reading Notes (Card · Email)"),
            L10n.t("🎴 하이라이트 플래시카드 복습", "🎴 Flashcard Review")
        )

        listDialog(L10n.t("목차 및 독서 노트", "Contents & Reading Notes"), options) { i ->
            val opt = options[i]
            when {
                opt.startsWith("📑") -> showToc(onBack = { showTocAndNotesDialog() })
                opt.startsWith("🖍") -> browseHighlights(onBack = { showTocAndNotesDialog() })
                opt.startsWith("📦") -> showEmailHighlightsZipDialog(app, bTitle, bAuthor, highlights, onBack = { showTocAndNotesDialog() })
                opt.startsWith("📢") -> showEmailShareDialog(null, onBack = { showTocAndNotesDialog() })
                opt.startsWith("🎴") -> showFlashcardsDialog(onBack = { showTocAndNotesDialog() })
            }
        }
    }

    private fun frontlightAndDisplaySheet(onBack: (() -> Unit)? = null) {
        val p = app.prefs
        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            enableVisibleScrollbar()
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        scroll.addView(box)
        lateinit var dlg: AlertDialog

        val isLcdCapable = (strategy.kind == DisplayKind.LCD_OLED)
        val isLcd = isLcdCapable
        val sheetBtnBg = ReaderTheme.einkBtnBg(isLcd)
        val sheetBtnBorder = ReaderTheme.einkBtnBorder(isLcd)
        val sheetStroke = ReaderTheme.einkStrokePx(this, isLcd)

        if (isLcdCapable) {
            // 1. 조명 및 밝기 조절 (LCD / OLED 전용)
            box.addView(sectionHeader(L10n.t("화면 밝기 조절 (LCD / OLED)", "Brightness Control (LCD / OLED)")))
            val lightCard = settingsCardContainer()

            val seekBars = ArrayList<SeekBar>()
            val valTvs = ArrayList<TextView>()

            // System Default Toggle Row
            val sysRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val sysLabelCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val sysTitle = TextView(this).apply {
                text = L10n.t("⚙️ 시스템 기본 조명/밝기 따르기", "⚙️ Follow System Brightness")
                setPtSize(9f)
                setTextColor(ReaderTheme.EINK_INK)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            val sysDesc = TextView(this).apply {
                text = L10n.t("기기의 시스템 자동 밝기 및 표준 설정을 따름", "Use device automatic brightness setting")
                setPtSize(7.5f)
                setTextColor(ReaderTheme.EINK_MUTED)
            }
            sysLabelCol.addView(sysTitle)
            sysLabelCol.addView(sysDesc)

            lateinit var sysSw: ToggleSwitchView
            fun updateSliderVisuals(manualEnabled: Boolean) {
                seekBars.forEach {
                    it.alpha = if (manualEnabled) 1.0f else 0.45f
                }
                valTvs.forEach {
                    it.alpha = if (manualEnabled) 1.0f else 0.45f
                }
            }

            val toggleSystemBrightness = {
                val newVal = !p.followSystemBrightness
                p.followSystemBrightness = newVal
                sysSw.isChecked = newVal
                if (newVal) {
                    frontlight.setSystemDefault()
                    showHud(L10n.t("시스템 기본 밝기 적용", "System brightness applied"))
                } else {
                    frontlight.setBrightness(p.brightness, userAction = false)
                    frontlight.setWarmth(p.warmth, userAction = false)
                    showHud(L10n.t("앱 사용자 지정 밝기 적용", "Custom brightness applied"))
                }
                updateSliderVisuals(!newVal)
            }

            sysSw = toggleSwitch(p.followSystemBrightness) {
                toggleSystemBrightness()
            }
            sysRow.setOnClickListener { toggleSystemBrightness() }
            sysRow.addView(sysLabelCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            sysRow.addView(sysSw)
            lightCard.addView(sysRow)
            lightCard.addView(thinDivider())

            fun addSliderRow(title: String, initialPct: Int, isLast: Boolean, onChanged: (Int) -> Unit) {
                val header = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val titleTv = TextView(this).apply {
                    text = title
                    setPtSize(9f)
                    setTextColor(ReaderTheme.EINK_INK)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                }
                val valTv = TextView(this).apply {
                    text = "${initialPct}%"
                    setPtSize(9f)
                    setTextColor(ReaderTheme.ACCENT_PRIMARY_BLUE)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                }
                valTvs.add(valTv)
                header.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                header.addView(valTv)
                lightCard.addView(header)

                val seek = SeekBar(this).apply {
                    max = 100
                    progress = initialPct.coerceIn(0, 100)
                    setPadding(dp(4), dp(2), dp(4), dp(2))
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                            valTv.text = "${v}%"
                            if (fromUser) {
                                if (p.followSystemBrightness) {
                                    p.followSystemBrightness = false
                                    sysSw.isChecked = false
                                    updateSliderVisuals(true)
                                }
                                onChanged(v)
                            }
                        }
                        override fun onStartTrackingTouch(s: SeekBar?) {
                            if (p.followSystemBrightness) {
                                p.followSystemBrightness = false
                                sysSw.isChecked = false
                                updateSliderVisuals(true)
                            }
                        }
                        override fun onStopTrackingTouch(s: SeekBar?) {}
                    })
                }
                seekBars.add(seek)
                lightCard.addView(seek)
                if (!isLast) lightCard.addView(thinDivider())
            }

            addSliderRow(L10n.t("💡 화면 밝기 (Brightness)", "💡 Brightness"), (p.brightness * 100).toInt(), false) {
                frontlight.setBrightness((it.coerceAtLeast(1)) / 100f)
            }
            addSliderRow(L10n.t("🕯 색온도 / 난색 조명 (Warmth)", "🕯 Warmth / Blue Light Filter"), (p.warmth * 100).toInt(), true) {
                frontlight.setWarmth(it / 100f)
            }
            updateSliderVisuals(!p.followSystemBrightness)
            box.addView(lightCard)
        } else {
            // 1. E-Ink 하드웨어 조명 안내 및 시스템 설정 연동 (기기 시스템 조명 100% 위임)
            box.addView(sectionHeader(L10n.t("E-Ink 프론트라이트 조명 안내", "E-Ink Frontlight Guide")))
            val einkLightCard = settingsCardContainer()
            val infoRow = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val titleTv = TextView(this).apply {
                text = L10n.t("💡 전자잉크 하드웨어 조명 최적화", "💡 E-Ink Frontlight Optimization")
                setPtSize(9f)
                setTextColor(ReaderTheme.EINK_INK)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            val descTv = TextView(this).apply {
                text = L10n.t("전자종이의 최대 흑백 대비와 선명도를 유지하기 위해 기기 시스템 조명을 100% 따릅니다. 조명 밝기 및 색온도는 기기 상단 퀵패널 또는 시스템 설정에서 조절하실 수 있습니다.", "To maintain maximum contrast and clarity on electronic paper, device system frontlight is followed 100%. Adjust brightness in system quick panel.")
                setPtSize(7.5f)
                setTextColor(ReaderTheme.EINK_MUTED)
                setPadding(0, dp(2), 0, dp(8))
            }
            val openSysBtn = pillButton(L10n.t("⚙ 기기 시스템 조명 설정 열기", "⚙ Open Display Settings"), ReaderTheme.EINK_INK, sheetBtnBg, sheetBtnBorder, sheetStroke) {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_DISPLAY_SETTINGS))
                } catch (_: Throwable) {
                    toast(L10n.t("기기 설정 화면을 열 수 없습니다.", "Cannot open display settings."))
                }
            }
            infoRow.addView(titleTv)
            infoRow.addView(descTv)
            infoRow.addView(openSysBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            einkLightCard.addView(infoRow)
            box.addView(einkLightCard)
        }

        // 2. 화면 방향 및 테마 제어 (우측 정렬 통일)
        box.addView(sectionHeader(if (isLcdCapable) L10n.t("화면 방향 및 테마 제어", "Orientation & Theme") else L10n.t("화면 방향 제어", "Orientation Control")))
        val quickCard = settingsCardContainer()

        // Row 1: 독서 화면 테마 제어 (오직 LCD/OLED 기기에서만 표시, E-Ink는 순수 종이/잉크로 고정 및 은닉)
        if (isLcdCapable) {
            val themeTitle = TextView(this).apply {
                text = L10n.t("🎨 독서 화면 테마 (LCD/OLED 블루라이트 차단 · 야간 모드)", "🎨 Reading Theme (LCD/OLED Night Mode & Eye Care)")
                setPtSize(9f)
                setTextColor(ReaderTheme.EINK_INK)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(0, dp(4), 0, dp(6))
            }
            quickCard.addView(themeTitle)

            val themeRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val themeRow2 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6), 0, dp(6))
            }

            val themeDefs = listOf(
                Triple("WHITE", L10n.t("기본 화이트", "Default White"), themeRow1),
                Triple("SEPIA", L10n.t("눈 보호 웜톤", "Warm Sepia"), themeRow1),
                Triple("DARK", L10n.t("야간 다크", "Night Dark"), themeRow2),
                Triple("OLED_BLACK", L10n.t("OLED 블랙", "OLED Black"), themeRow2)
            )

            val buttonList = mutableListOf<Pair<String, Button>>()
            fun syncButtons() {
                val current = p.readingTheme
                for ((key, btn) in buttonList) {
                    val active = (key == current)
                    val baseLabel = when (key) {
                        "WHITE" -> L10n.t("기본 화이트", "Default White")
                        "SEPIA" -> L10n.t("눈 보호 웜톤", "Warm Sepia")
                        "DARK" -> L10n.t("야간 다크", "Night Dark")
                        "OLED_BLACK" -> L10n.t("OLED 블랙", "OLED Black")
                        else -> ""
                    }
                    val icon = when (key) {
                        "WHITE" -> "📄"
                        "SEPIA" -> "📜"
                        "DARK" -> "🌙"
                        "OLED_BLACK" -> "⚫"
                        else -> ""
                    }
                    btn.text = if (active) "✓ $icon $baseLabel" else "    $icon $baseLabel"
                    btn.setTextColor(if (active) Color.WHITE else ReaderTheme.EINK_INK)
                    btn.background = GradientDrawable().apply {
                        setColor(if (active) ReaderTheme.ACCENT_CHARCOAL else ReaderTheme.EINK_PAPER)
                        setStroke(dp(1), if (active) ReaderTheme.ACCENT_CHARCOAL else ReaderTheme.EINK_BORDER)
                        cornerRadius = dp(6).toFloat()
                    }
                }
            }

            for ((tKey, _, parentRow) in themeDefs) {
                val btn = Button(this).apply {
                    setPtSize(8.5f)
                    isAllCaps = false
                    setOnClickListener {
                        p.readingTheme = tKey
                        p.dark = (tKey == "DARK" || tKey == "OLED_BLACK")
                        configureEngine()
                        relayoutNow()
                        syncButtons()
                    }
                }
                buttonList.add(tKey to btn)
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (parentRow.childCount > 0) leftMargin = dp(6)
                }
                parentRow.addView(btn, lp)
            }
            syncButtons()

            quickCard.addView(themeRow1)
            quickCard.addView(themeRow2)
            quickCard.addView(thinDivider())
        }

        // Row 2: 화면 회전 전환 (오른쪽 정렬)
        val rotRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val rotLabel = TextView(this).apply {
            text = L10n.t("↻ 화면 방향 회전", "↻ Screen Orientation")
            setPtSize(9f)
            setTextColor(ReaderTheme.EINK_INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val rotBtn = pillButton(L10n.t("회전 전환", "Rotate"), ReaderTheme.EINK_INK, sheetBtnBg, sheetBtnBorder, sheetStroke) {
            val l = orientationMgr.toggleOrientation()
            showHud(L10n.t("화면 회전: $l", "Screen Orientation: $l"))
        }
        lateinit var lockBtn: Button
        lockBtn = pillButton(if (orientationMgr.isLocked) L10n.t("잠금 켜짐", "Locked") else L10n.t("잠금 꺼짐", "Unlocked"), ReaderTheme.EINK_INK, sheetBtnBg, sheetBtnBorder, sheetStroke) {
            val locked = orientationMgr.toggleLock()
            lockBtn.text = if (locked) L10n.t("잠금 켜짐", "Locked") else L10n.t("잠금 꺼짐", "Unlocked")
            showHud(orientationMgr.lockLabel())
        }
        rotRow.addView(rotLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        rotRow.addView(rotBtn)
        rotRow.addView(lockBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
        quickCard.addView(rotRow)
        quickCard.addView(thinDivider())

        // Row 3: 디스플레이/페이지 전환 효과 (오른쪽 정렬)
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val modeLabel = TextView(this).apply {
            text = L10n.t("🖥 디스플레이 및 기기 해상도", "🖥 Display & Device Resolution")
            setPtSize(9f)
            setTextColor(ReaderTheme.EINK_INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val modeBtn = pillButton(L10n.t("설정 변경", "Change"), ReaderTheme.EINK_INK, sheetBtnBg, sheetBtnBorder, sheetStroke) {
            dlg.dismiss()
            displayMenu()
        }
        modeRow.addView(modeLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        modeRow.addView(modeBtn)
        quickCard.addView(modeRow)

        box.addView(quickCard)

        val isLcdDisplay = (strategy.kind == DisplayKind.LCD_OLED)

        // 3. E-Ink 새로고침 및 절전 타이머 (LCD/OLED에서는 잔상제거 UI를 완전히 숨기고 절전 설정만 표시)
        box.addView(sectionHeader(if (isLcdDisplay) L10n.t("절전 설정", "Power Saving Settings") else L10n.t("E-Ink 새로고침 및 절전 설정", "E-Ink Refresh & Power Saving")))
        val einkCard = settingsCardContainer()

        fun addSimpleStepRow(label: String, isLast: Boolean, valStr: () -> String, onMinus: () -> Unit, onPlus: () -> Unit) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val tv = TextView(this).apply {
                text = label
                setPtSize(9f)
                setTextColor(ReaderTheme.EINK_INK)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            val vTv = TextView(this).apply {
                text = valStr()
                setPtSize(8.5f)
                setTextColor(ReaderTheme.ACCENT_PRIMARY_BLUE)
                typeface = ReaderTheme.uiFontBold
                gravity = Gravity.CENTER
                minWidth = dp(74)
            }
            val mBtn = pillButton(" − ", ReaderTheme.EINK_INK, sheetBtnBg, sheetBtnBorder, sheetStroke) {
                onMinus(); vTv.text = valStr()
            }.apply { setPadding(dp(10), dp(5), dp(10), dp(5)) }
            val pBtn = pillButton(" + ", ReaderTheme.EINK_INK, sheetBtnBg, sheetBtnBorder, sheetStroke) {
                onPlus(); vTv.text = valStr()
            }.apply { setPadding(dp(10), dp(5), dp(10), dp(5)) }
            r.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
            r.addView(mBtn)
            r.addView(vTv)
            r.addView(pBtn)
            einkCard.addView(r)
            if (!isLast) einkCard.addView(thinDivider())
        }

        if (!isLcdDisplay) {
            addSimpleStepRow(
                L10n.t("잔상 제거(Full Refresh) 주기", "Full Refresh Frequency"), false,
                { L10n.t("${p.refreshEvery} 페이지", "${p.refreshEvery} Pages") },
                { if (p.refreshEvery > 1) p.refreshEvery -= 1 },
                { if (p.refreshEvery < 30) p.refreshEvery += 1 }
            )
        }
        addSimpleStepRow(
            L10n.t("자동 절전 조명 대기 시간", "Auto Sleep Timeout"), true,
            { L10n.t("${p.idleDimMinutes} 분", "${p.idleDimMinutes} Min") },
            { if (p.idleDimMinutes > 1) p.idleDimMinutes -= 1 },
            { if (p.idleDimMinutes < 30) p.idleDimMinutes += 1 }
        )
        box.addView(einkCard)

        dlg = AlertDialog.Builder(this)
            .setTitle(L10n.t("☀ 화면 · 조명 · 회전 설정", "☀ Display · Light · Rotation"))
            .setView(scroll)
            .create()
        dlg.setOnDismissListener {
            frontlight.detachDialogWindow()
        }
        dlg.showWithOptimalWidth(this, enforceBalancedMargins = true, onBack = onBack)
        frontlight.attachDialogWindow(dlg.window)
    }

    private fun showFullMenu() {
        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            enableVisibleScrollbar()
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        scroll.addView(box)
        lateinit var dlg: AlertDialog

        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        val isDark = app.prefs.dark && isLcd
        val btnBg = ReaderTheme.einkBtnBg(isLcd, isDark)
        val btnBorder = ReaderTheme.einkBtnBorder(isLcd, isDark)
        val btnFg = if (isDark) ReaderTheme.DARK_TEXT else ReaderTheme.EINK_INK
        val btnStrokePx = ReaderTheme.einkStrokePx(this, isLcd)

        fun addCategoryGrid(header: String, pairs: List<Pair<String, () -> Unit>>) {
            box.addView(sectionHeader(header))
            val card = settingsCardContainer()
            var i = 0
            while (i < pairs.size) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(3))
                }
                val (label1, act1) = pairs[i]
                val b1 = pillButton(label1, btnFg, btnBg, btnBorder, btnStrokePx) {
                    dlg.dismiss()
                    act1()
                }.apply { gravity = Gravity.CENTER }
                row.addView(b1, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = if (i + 1 < pairs.size) dp(6) else 0
                })
                if (i + 1 < pairs.size) {
                    val (label2, act2) = pairs[i + 1]
                    val b2 = pillButton(label2, btnFg, btnBg, btnBorder, btnStrokePx) {
                        dlg.dismiss()
                        act2()
                    }.apply { gravity = Gravity.CENTER }
                    row.addView(b2, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
                card.addView(row)
                i += 2
            }
            box.addView(card)
        }

        addCategoryGrid(L10n.t("독서 탐색 및 노트", "Navigation & Notes"), listOf(
            L10n.t("📑 목차 이동", "📑 Table of Contents") to { showToc(onBack = { showFullMenu() }) },
            L10n.t("🔍 본문 키워드 검색", "🔍 Search Keyword") to { showSearchDialog() },
            L10n.t("🖍 하이라이트 / 북마크", "🖍 Highlights / Bookmarks") to { exportMenu(onBack = { showFullMenu() }) },
            L10n.t("🎴 플래시카드 복습", "🎴 Flashcard Review") to { showFlashcardsDialog(onBack = { showFullMenu() }) }
        ))

        addCategoryGrid(L10n.t("조판 및 화면 제어", "Typography & Display"), listOf(
            L10n.t("Aa 글자 / 여백 설정", "Aa Typography & Margins") to { showTypographySheet(onBack = { showFullMenu() }) },
            L10n.t("☀ 조명 / 디스플레이", "☀ Brightness & Display") to { frontlightAndDisplaySheet(onBack = { showFullMenu() }) },
            L10n.t("↻ 화면 회전 (가로/세로)", "↻ Rotate Screen") to { val l = orientationMgr.toggleOrientation(); showHud(L10n.t("화면 회전: $l", "Screen Orientation: $l")) },
            L10n.t("🔒 회전 잠금 켜기/끄기", "🔒 Toggle Rotation Lock") to { orientationMgr.toggleLock(); showHud(orientationMgr.lockLabel()) },
            L10n.t("⚡ 독서 보조 도구", "⚡ Reading Tools") to { showAdvancedFeaturesMenu(onBack = { showFullMenu() }) }
        ))

        if (isLcd) {
            val geminiToggleLabel = if (app.prefs.geminiAiEnabled) L10n.t("✨ Gemini AI: ON", "✨ Gemini AI: ON")
                                    else L10n.t("✨ Gemini AI: OFF", "✨ Gemini AI: OFF")
            addCategoryGrid(L10n.t("✨ Gemini AI 독서 어시스턴트", "✨ Gemini AI Assistant"), listOf(
                geminiToggleLabel to {
                    app.prefs.geminiAiEnabled = !app.prefs.geminiAiEnabled
                    toast(if (app.prefs.geminiAiEnabled) L10n.t("✨ Gemini AI 어시스턴트가 켜졌습니다.", "✨ Gemini AI enabled.") else L10n.t("Gemini AI 어시스턴트가 꺼졌습니다.", "Gemini AI disabled."))
                    showFullMenu()
                },
                L10n.t("🔑 Gemini API Key 설정", "🔑 Set Gemini API Key") to {
                    inputDialog(L10n.t("Google Gemini API Key 입력", "Enter Gemini API Key"), initial = app.prefs.geminiApiKey) { newKey ->
                        app.prefs.geminiApiKey = newKey.trim()
                        toast(if (app.prefs.geminiApiKey.isNotBlank()) L10n.t("Gemini API Key가 저장되었습니다. (인앱 대화 활성화)", "Gemini API Key saved. (In-App Active)") else L10n.t("API Key가 비워졌습니다.", "API Key cleared."))
                        showFullMenu()
                    }
                }
            ))
        }

        addCategoryGrid(L10n.t("기기 입력 및 클라우드", "Input & Cloud"), listOf(
            L10n.t("⌨ 물리 버튼 매핑", "⌨ Key Mapping") to { remapKeys(onBack = { showFullMenu() }) },
            L10n.t("🖐 3x3 터치 영역 설정", "🖐 3x3 Touch Zones") to { remapZones(onBack = { showFullMenu() }) },
            L10n.t("☁ WebDAV 동기화", "☁ WebDAV Sync") to { webdavSettings(onBack = { showFullMenu() }) },
            L10n.t("🎨 하이라이트 태그", "🎨 Highlight Tags") to { listDialog(L10n.t("하이라이트 태그 선택", "Select Highlight Tag"), listOf(L10n.t("태그 1 (기본)", "Tag 1 (Default)"), L10n.t("태그 2", "Tag 2"), L10n.t("태그 3", "Tag 3"), L10n.t("태그 4", "Tag 4")), onBack = { showFullMenu() }) { app.prefs.colorTag = it } },
            L10n.t("← 서재로 나가기", "← Exit to Library") to { finish() }
        ))

        dlg = AlertDialog.Builder(this)
            .setTitle(L10n.t("⚙ 전체 리더 설정 및 도구", "⚙ Reader Settings & Tools"))
            .setView(scroll)
            .create()
        dlg.showWithOptimalWidth(this, enforceBalancedMargins = true)
    }

    private fun lookupInOfflineDict(rawText: String) {
        val word = com.aether.reader.features.dict.StarDictEngine.extractLookupWord(rawText)
        val query = word.ifBlank { rawText.trim().take(24) }
        scope.launch {
            val (dictCount, entries) = withContext(Dispatchers.IO) {
                com.aether.reader.features.dict.StarDictEngine.lookup(this@ReaderActivity, query)
            }
            if (isFinishing || isDestroyed) return@launch
            val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
            val isDark = app.prefs.dark && isLcd
            com.aether.reader.features.dict.StarDictEngine.showDialog(
                context = this@ReaderActivity,
                initialQuery = query,
                dictCount = dictCount,
                entries = entries,
                isDark = isDark,
                isLcd = isLcd,
                onRequery = { nextWord -> lookupInOfflineDict(nextWord) },
                onSaveToVocab = { headword, definition ->
                    val bTitle = book?.title?.ifBlank { engine.bookTitle } ?: engine.bookTitle
                    scope.launch(Dispatchers.IO) {
                        com.aether.reader.features.vocab.VocabularyManager.addOrUpdate(
                            this@ReaderActivity,
                            com.aether.reader.features.vocab.VocabularyManager.VocabEntry(
                                word = headword,
                                definition = definition.take(300),
                                contextQuote = rawText.trim().take(180),
                                bookTitle = bTitle
                            )
                        )
                    }
                    toast(L10n.t("단어장에 추가되었습니다: $headword", "Added to Vocabulary."))
                }
            )
        }
    }

    private fun showPdfSettingsDialog() {
        val curMode = app.prefs.getBookPdfLayoutMode(path, app.prefs.pdfLayoutMode)
        val curDir = app.prefs.getBookDirection(path, app.prefs.pdfDirection)
        val curCoverSolo = app.prefs.getBookCoverSingle(path, app.prefs.pdfCoverSingle)
        val curShift = app.prefs.getBookSpreadShift(path)

        val modeLabel = when (curMode) {
            "AUTO_CROP" -> L10n.t("자동 여백 제거 (추천)", "Auto Margin Crop (Recommended)")
            "DOUBLE_PAGE_AUTO" -> L10n.t("2장 양면 자동 (가로·태블릿 2장 / 세로 1장)", "Auto 2-Page (Wide 2p / Portrait 1p)")
            "DOUBLE_PAGE" -> L10n.t("항상 2장 양면 펼쳐보기 (만화/태블릿)", "Always 2-Page Spread (Manga / Tablet)")
            "HALF_SPLIT" -> L10n.t("상/하 2분할 확대 (6인치 E-Ink 추천)", "Half-Page Split (Top/Bottom)")
            "TWO_COLUMN" -> L10n.t("2단 논문 4분할 (좌상→좌하→우상→우하)", "2-Column Academic (4-Quadrant)")
            else -> L10n.t("원본 페이지 맞춤", "Fit Full Page")
        }
        val dirLabel = if (curDir == "RTL") {
            L10n.t("우→좌 (일본 만화 · 우철)", "Right-to-Left (Manga / RTL)")
        } else {
            L10n.t("좌→우 (일반 PDF · 좌철)", "Left-to-Right (Standard / LTR)")
        }
        val pairLabel = if (curShift) {
            L10n.t("짝 1페이지 밀기 적용 중 (+1p)", "Shift +1p Active")
        } else {
            if (curCoverSolo) L10n.t("표지 단독 (2-3p부터 양면)", "Cover Solo (2-3p pairs)")
            else L10n.t("1-2p부터 바로 양면", "Pair from 1-2p")
        }
        val contrastLabel = if (app.prefs.pdfContrastBoost) {
            L10n.t("켜짐 (스캔본 글자 진하게)", "On (Boost Scanned Text)")
        } else {
            L10n.t("꺼짐 (원본 대비)", "Off (Original)")
        }

        listDialog(L10n.t("📄 PDF 뷰어 최적화 설정 (이 책 자동 기억)", "📄 PDF Reader Settings (Per-Book)"), listOf(
            L10n.t("페이지 레이아웃: $modeLabel", "Layout Mode: $modeLabel"),
            L10n.t("읽기·넘김 방향: $dirLabel", "Reading Direction: $dirLabel"),
            L10n.t("⇄ 양면 짝 맞추기 (1p 밀기): $pairLabel", "⇄ Align Spread Pairs (+1p): $pairLabel"),
            L10n.t("E-Ink 스캔 대비 강화: $contrastLabel", "E-Ink Contrast Boost: $contrastLabel")
        )) { i ->
            when (i) {
                0 -> {
                    listDialog(L10n.t("PDF 페이지 레이아웃 선택", "Select PDF Layout Mode"), listOf(
                        L10n.t("자동 여백 제거 (빈 여백 자동 크롭)", "Auto Margin Crop"),
                        L10n.t("2장 양면 자동 (가로·태블릿·폴더블 2장 / 세로 1장)", "Auto 2-Page Spread (Wide 2p / Portrait 1p)"),
                        L10n.t("항상 2장 양면 펼쳐보기 (스캔 만화 PDF)", "Always 2-Page Facing Spread"),
                        L10n.t("상/하 2분할 확대 (작은 화면 최적화)", "Half-Page Split (Top / Bottom)"),
                        L10n.t("2단 논문 4분할 (학술지·교재용)", "2-Column Paper (4-Quadrant)"),
                        L10n.t("원본 페이지 전체 맞춤", "Fit Full Page")
                    )) { m ->
                        val next = when (m) {
                            0 -> "AUTO_CROP"
                            1 -> "DOUBLE_PAGE_AUTO"
                            2 -> "DOUBLE_PAGE"
                            3 -> "HALF_SPLIT"
                            4 -> "TWO_COLUMN"
                            else -> "FIT_PAGE"
                        }
                        app.prefs.pdfLayoutMode = next
                        app.prefs.setBookPdfLayoutMode(path, next)
                        relayoutNow(reopenContainer = true)
                    }
                }
                1 -> {
                    val nextDir = if (curDir == "RTL") "LTR" else "RTL"
                    app.prefs.pdfDirection = nextDir
                    app.prefs.setBookDirection(path, nextDir)
                    toast(L10n.t(
                        "PDF 읽기 방향: ${if (nextDir == "RTL") "우→좌 (우철 만화)" else "좌→우 (일반)"}",
                        "PDF Direction: ${if (nextDir == "RTL") "RTL (Manga)" else "LTR (Standard)"}"
                    ))
                    relayoutNow(reopenContainer = true)
                }
                2 -> {
                    val nextShift = !curShift
                    app.prefs.setBookSpreadShift(path, nextShift)
                    toast(L10n.t(
                        "양면 페이지 짝 맞춤이 변경되었습니다 (${if (nextShift) "+1p 밀기" else "기본"})",
                        "Spread alignment toggled (${if (nextShift) "+1p shifted" else "default"})"
                    ))
                    relayoutNow(reopenContainer = true)
                }
                3 -> {
                    app.prefs.pdfContrastBoost = !app.prefs.pdfContrastBoost
                    toast(L10n.t("PDF E-Ink 대비 강화: ${if (app.prefs.pdfContrastBoost) "켜짐" else "꺼짐"}", "PDF Contrast Boost: ${if (app.prefs.pdfContrastBoost) "On" else "Off"}"))
                    relayoutNow(reopenContainer = false)
                }
            }
        }
    }

    private fun showComicSettingsDialog() {
        val curDir = app.prefs.getBookDirection(path, app.prefs.comicDirection)
        val curDouble = app.prefs.getBookDoublePageMode(path, app.prefs.comicDoublePageMode)
        val curCoverSolo = app.prefs.getBookCoverSingle(path, app.prefs.comicCoverSingle)
        val curShift = app.prefs.getBookSpreadShift(path)

        val doubleLabel = when (curDouble) {
            "DOUBLE" -> L10n.t("항상 2장 양면 보기", "Always 2-Page Spread")
            "SINGLE" -> L10n.t("항상 1장 보기", "Always 1-Page")
            else -> L10n.t("자동 (가로·태블릿·폴더블 2장 / 세로 1장)", "Auto (2-Page Wide / 1-Page Portrait)")
        }
        val dirLabel = if (curDir == "RTL") {
            L10n.t("우→좌 (일본 만화 · 우철)", "Right to Left (RTL / Manga)")
        } else {
            L10n.t("좌→우 (한국·서구 만화 · 좌철)", "Left to Right (LTR / Comics)")
        }
        val pairLabel = if (curShift) {
            L10n.t("짝 1페이지 밀기 적용 중 (+1p)", "Shift +1p Active")
        } else {
            if (curCoverSolo) L10n.t("표지 단독 (2-3p부터 양면)", "Cover Solo (2-3p pairs)")
            else L10n.t("1-2p부터 바로 양면", "Pair from 1-2p")
        }
        val splitLabel = when (app.prefs.comicSplitMode) {
            "AUTO_SPLIT" -> L10n.t("와이드 이미지 자동 2분할 (1장 모드)", "Auto Split Wide Pages (1-Page)")
            "FIT_WIDTH" -> L10n.t("너비 맞춤", "Fit Width")
            else -> L10n.t("화면 맞춤", "Fit Screen")
        }
        val contrastLabel = if (app.prefs.comicContrastBoost) L10n.t("켜짐 (선명화 + 대비 향상)", "On (Sharpen & Contrast)") else L10n.t("꺼짐 (원본 그대로)", "Off (Original)")

        listDialog(L10n.t("🎨 만화책 뷰어 설정 (이 책 자동 기억)", "🎨 Manga / Comic Settings (Per-Book)"), listOf(
            L10n.t("페이지 보기: $doubleLabel", "Page View: $doubleLabel"),
            L10n.t("읽기·넘김 방향: $dirLabel", "Direction: $dirLabel"),
            L10n.t("⇄ 양면 짝 맞추기 (1p 밀기): $pairLabel", "⇄ Align Spread Pairs (+1p): $pairLabel"),
            L10n.t("1장 모드 분할 방식: $splitLabel", "1-Page Split Mode: $splitLabel"),
            L10n.t("E-Ink 선명화 필터 (대비 강화): $contrastLabel", "E-Ink Contrast Boost: $contrastLabel")
        )) { i ->
            when (i) {
                0 -> {
                    listDialog(L10n.t("만화 페이지 보기 방식", "Select Comic Page View"), listOf(
                        L10n.t("자동 (LCD/OLED 가로·태블릿·폴더블 2장 / 세로·E-Ink 1장)", "Auto (2-Page on Wide LCD/OLED, 1-Page on Portrait/E-Ink)"),
                        L10n.t("항상 2장 양면 펼쳐보기", "Always 2-Page Facing Spread"),
                        L10n.t("항상 1장씩 보기", "Always 1-Page")
                    )) { v ->
                        val next = when (v) { 0 -> "AUTO"; 1 -> "DOUBLE"; else -> "SINGLE" }
                        app.prefs.comicDoublePageMode = next
                        app.prefs.setBookDoublePageMode(path, next)
                        relayoutNow(reopenContainer = true)
                    }
                }
                1 -> {
                    listDialog(L10n.t("만화 읽기·배열 방향 선택", "Select Reading Direction"), listOf(
                        L10n.t("우→좌 (일본 만화 · 오른쪽이 먼저)", "Right to Left (RTL · Right page first)"),
                        L10n.t("좌→우 (한국·서구 만화 · 왼쪽이 먼저)", "Left to Right (LTR · Left page first)")
                    )) { d ->
                        val next = if (d == 0) "RTL" else "LTR"
                        app.prefs.comicDirection = next
                        app.prefs.setBookDirection(path, next)
                        toast(L10n.t("읽기 방향: ${if (d == 0) "우→좌 (우철)" else "좌→우 (좌철)"}", "Direction: $next"))
                        relayoutNow(reopenContainer = true)
                    }
                }
                2 -> {
                    val nextShift = !curShift
                    app.prefs.setBookSpreadShift(path, nextShift)
                    toast(L10n.t(
                        "양면 페이지 짝 맞춤이 변경되었습니다 (${if (nextShift) "+1p 밀기" else "표지 단독 기본"})",
                        "Spread alignment toggled (${if (nextShift) "+1p shifted" else "cover solo default"})"
                    ))
                    relayoutNow(reopenContainer = true)
                }
                3 -> {
                    listDialog(L10n.t("1장 모드 와이드 페이지 분할", "1-Page Wide Split Mode"), listOf(
                        L10n.t("스마트 양면 분할 (와이드 페이지 2분할)", "Smart Split (2-Page Spread)"),
                        L10n.t("화면 너비에 맞춤", "Fit to Width"),
                        L10n.t("화면 전체에 맞춤", "Fit to Screen")
                    )) { s ->
                        app.prefs.comicSplitMode = when (s) {
                            0 -> "AUTO_SPLIT"
                            1 -> "FIT_WIDTH"
                            else -> "FIT_HEIGHT"
                        }
                        relayoutNow(reopenContainer = true)
                    }
                }
                4 -> {
                    app.prefs.comicContrastBoost = !app.prefs.comicContrastBoost
                    toast(L10n.t("E-Ink 선명화 대비 필터: ${if (app.prefs.comicContrastBoost) "켜짐" else "꺼짐"}", "E-Ink Contrast Filter: ${if (app.prefs.comicContrastBoost) "On" else "Off"}"))
                    relayoutNow(reopenContainer = false)
                }
            }
        }
    }

    private fun resolveBookMeta(): Map<String, String> {
        val b = book
        val resolvedTitle = (engine.bookTitle.ifBlank { b?.title ?: "" }).ifBlank {
            File(path).nameWithoutExtension
        }
        var author = engine.bookAuthor.ifBlank { b?.author ?: "" }
        var translator = engine.bookTranslator
        var publisher = engine.bookPublisher
        var year = engine.bookPublishYear

        if (author.isBlank() || translator.isBlank() || publisher.isBlank() || year.isBlank()) {
            val sample = try {
                val sb = StringBuilder()
                val count = engine.chapters.size.coerceAtMost(3)
                for (i in 0 until count) {
                    sb.append(engine.chapterText(i)).append("\n")
                    if (sb.length > 2500) break
                }
                sb.take(3000).toString()
            } catch (_: Throwable) { "" }

            if (author.isBlank()) {
                Regex("""(?:지은이|저자|저\s*자|지\s*은\s*이)\s*[:：]\s*([^\r\n,]+)""").find(sample)?.let {
                    author = it.groupValues[1].trim()
                }
            }
            if (translator.isBlank()) {
                Regex("""(?:옮긴이|역자|번역|옮\s*긴\s*이)\s*[:：]\s*([^\r\n,]+)""").find(sample)?.let {
                    translator = it.groupValues[1].trim()
                }
            }
            if (publisher.isBlank()) {
                Regex("""(?:출판사|펴낸곳|도서출판|발행처)\s*[:：]\s*([^\r\n,]+)""").find(sample)?.let {
                    publisher = it.groupValues[1].trim()
                }
            }
            if (year.isBlank()) {
                Regex("""(?:발행|출간|초판|인쇄|발행일)\s*[:：]?\s*(?:[^\r\n]*?)?\b(19\d{2}|20\d{2})\b""").find(sample)?.let {
                    year = it.groupValues[1].trim()
                }
            }
        }

        return mapOf(
            "title" to resolvedTitle,
            "author" to author,
            "translator" to translator,
            "publisher" to publisher,
            "year" to year
        )
    }

    private fun showToc(onBack: (() -> Unit)? = null) {
        val meta = resolveBookMeta()
        val bookTitle = meta["title"] ?: ""
        val author = meta["author"]?.ifBlank { null } ?: "정보 없음"
        val translator = meta["translator"]?.ifBlank { null } ?: "-"
        val publisher = meta["publisher"]?.ifBlank { null } ?: "-"
        val rawYear = meta["year"]?.ifBlank { null }
        val year = rawYear?.let { if (it.endsWith("년")) it else "${it}년" } ?: "-"

        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        lateinit var dlg: AlertDialog

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ReaderTheme.EINK_PAPER)
        }

        // Header container (뒤로가기 버튼 + 우측 X 닫기 버튼, 아래에 책 제목 및 메타 정보)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(14), dp(10))
        }

        if (onBack != null) {
            val navRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            val backBtn = TextView(this).apply {
                text = L10n.t("◀ 뒤로", "◀ Back")
                setPtSize(8.5f)
                setTextColor(ReaderTheme.EINK_INK)
                typeface = ReaderTheme.uiFontBold
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(4), dp(12), dp(4))
                background = GradientDrawable().apply {
                    setColor(if (isLcd) 0x12000000 else ReaderTheme.EINK_CARD_BG)
                    cornerRadius = dp(6).toFloat()
                    setStroke(dp(1), ReaderTheme.EINK_BORDER)
                }
                setOnClickListener {
                    dlg.dismiss()
                    onBack()
                }
            }

            val navSpacer = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            }

            val closeBtn = TextView(this).apply {
                text = "✕"
                setPtSize(12f)
                typeface = ReaderTheme.uiFontBold
                setTextColor(ReaderTheme.EINK_INK)
                gravity = Gravity.CENTER
                val sz = dp(34)
                layoutParams = LinearLayout.LayoutParams(sz, sz)
                background = GradientDrawable().apply {
                    setColor(0x00000000)
                    cornerRadius = sz / 2f
                }
                setOnClickListener { dlg.dismiss() }
            }

            navRow.addView(backBtn)
            navRow.addView(navSpacer)
            navRow.addView(closeBtn)
            header.addView(navRow)
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                if (onBack != null) ViewGroup.LayoutParams.MATCH_PARENT else 0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                if (onBack != null) 0f else 1f
            ).apply {
                if (onBack != null) {
                    topMargin = dp(6)
                } else {
                    rightMargin = dp(8)
                }
            }
        }

        // 1. 책 제목 (굵은 글씨)
        val titleView = TextView(this).apply {
            text = bookTitle
            setPtSize(10.5f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(ReaderTheme.EINK_INK)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        textCol.addView(titleView)

        // 2. 작가와 옮긴이, 출판사, 출시 연도 정보
        val metaView = TextView(this).apply {
            val aLbl = L10n.t("작가", "Author")
            val tLbl = L10n.t("옮긴이", "Translator")
            val pLbl = L10n.t("출판사", "Publisher")
            val yLbl = L10n.t("출시 연도", "Year")
            text = "$aLbl: $author  •  $tLbl: $translator\n$pLbl: $publisher  •  $yLbl: $year"
            setPtSize(7.5f)
            typeface = ReaderTheme.uiFontRegular
            setTextColor(ReaderTheme.EINK_MUTED)
            setLineSpacing(dp(2).toFloat(), 1.15f)
            setPadding(0, dp(4), 0, 0)
        }
        textCol.addView(metaView)

        if (onBack == null) {
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val closeBtn = TextView(this).apply {
                text = "✕"
                setPtSize(12f)
                typeface = ReaderTheme.uiFontBold
                setTextColor(ReaderTheme.EINK_INK)
                gravity = Gravity.CENTER
                val sz = dp(34)
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                    gravity = Gravity.TOP
                }
                background = GradientDrawable().apply {
                    setColor(0x00000000)
                    cornerRadius = sz / 2f
                }
                setOnClickListener { dlg.dismiss() }
            }
            topRow.addView(textCol)
            topRow.addView(closeBtn)
            header.addView(topRow)
        } else {
            header.addView(textCol)
        }
        root.addView(header)

        // 구분선 (e-INK 기기는 양쪽 여백이 있는 직선, LCD는 실선)
        val dividerLine = if (!isLcd) {
            View(this).apply {
                setBackgroundColor(ReaderTheme.EINK_DIVIDER_CONTRAST)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
                    setMargins(dp(18), dp(3), dp(18), dp(3))
                }
            }
        } else {
            View(this).apply {
                setBackgroundColor(ReaderTheme.EINK_BORDER)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
            }
        }
        root.addView(dividerLine)

        // 목차 데이터 준비: 더미 챕터("챕터 N") 구분 제거 및 실제 목차만 필터링
        data class TocEntry(val chapterIndex: Int, val pageNum: Int, val title: String)

        fun isDummyTitle(t: String): Boolean {
            val s = t.trim()
            return s.isBlank() || s.matches(Regex("""^(?:챕터|Chapter|섹션|Section|장|Ch\.?)\s*\d+$""", RegexOption.IGNORE_CASE))
        }

        fun cleanTitle(t: String): String {
            val cleaned = t.trim()
                .replace(Regex("""^(?:챕터|Chapter|섹션|Section|장|Ch\.?)\s*\d+[\s:.\-·~]+""", RegexOption.IGNORE_CASE), "")
                .trim()
            return cleaned.ifBlank { t.trim() }
        }

        val allChapters = engine.chapters
        val hasRealTitles = allChapters.any { !isDummyTitle(it.title) }

        val tocList = allChapters.mapIndexedNotNull { idx, ch ->
            if (hasRealTitles && isDummyTitle(ch.title)) {
                null // 실제 목차가 있는 도서인 경우, 불필요한 자동생성 챕터 구분 항목은 제거
            } else {
                val startPage = engine.chapterStartPage(idx)
                val clean = cleanTitle(ch.title)
                TocEntry(idx, startPage, clean)
            }
        }

        val curLoc = engine.currentLocation()

        val einkDottedDivider = if (!isLcd) {
            object : Drawable() {
                private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFF888888.toInt()
                    strokeWidth = dp(1).toFloat().coerceAtLeast(1f)
                    style = Paint.Style.STROKE
                    pathEffect = DashPathEffect(floatArrayOf(dp(3).toFloat(), dp(3).toFloat()), 0f)
                }
                private val path = Path()

                override fun draw(canvas: Canvas) {
                    val b = bounds
                    val y = b.exactCenterY()
                    val startX = b.left + dp(18).toFloat()
                    val endX = b.right - dp(18).toFloat()
                    if (endX > startX) {
                        path.reset()
                        path.moveTo(startX, y)
                        path.lineTo(endX, y)
                        canvas.drawPath(path, dashPaint)
                    }
                }

                override fun setAlpha(alpha: Int) { dashPaint.alpha = alpha }
                override fun setColorFilter(colorFilter: ColorFilter?) { dashPaint.colorFilter = colorFilter }
                override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
            }
        } else null

        // 목차 ListView (오른쪽에 상시 선명한 스크롤바 표시)
        val listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            enableVisibleScrollbar(isDark = false, widthDp = 7)
            isFastScrollEnabled = true
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                isFastScrollAlwaysVisible = true
            }
            if (!isLcd) {
                setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                divider = einkDottedDivider
                dividerHeight = dp(3)
            } else {
                divider = ColorDrawable(ReaderTheme.EINK_BORDER)
                dividerHeight = dp(1).coerceAtLeast(1)
            }
            setPadding(0, dp(2), 0, dp(4))
            clipToPadding = false
        }

        val adapter = object : ArrayAdapter<TocEntry>(this, 0, tocList) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = getItem(position)!!
                val row: LinearLayout
                val pageTv: TextView
                val titleTv: TextView

                if (convertView is LinearLayout && convertView.childCount == 2) {
                    row = convertView
                    pageTv = row.getChildAt(0) as TextView
                    titleTv = row.getChildAt(1) as TextView
                } else {
                    row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(18), dp(12), dp(18), dp(12))
                    }
                    // 순서 앞 페이지 번호 (약간 작은 숫자, 아주 약간 흐린 색상)
                    pageTv = TextView(context).apply {
                        setPtSize(7.5f)
                        typeface = ReaderTheme.uiFontRegular
                        setTextColor(ReaderTheme.EINK_MUTED)
                        gravity = Gravity.END or Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            rightMargin = dp(14)
                        }
                    }
                    // 목차 제목
                    titleTv = TextView(context).apply {
                        setPtSize(9f)
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    row.addView(pageTv)
                    row.addView(titleTv)
                }

                pageTv.text = "${item.pageNum}"
                titleTv.text = item.title

                val isCurrent = (item.chapterIndex == curLoc.chapterIndex)
                if (isCurrent) {
                    titleTv.typeface = ReaderTheme.uiFontBold
                    titleTv.setTextColor(if (isLcd) ReaderTheme.ACCENT_PRIMARY_BLUE else ReaderTheme.EINK_INK)
                    pageTv.setTextColor(if (isLcd) ReaderTheme.ACCENT_PRIMARY_BLUE else ReaderTheme.EINK_INK)
                } else {
                    titleTv.typeface = ReaderTheme.uiFontMedium
                    titleTv.setTextColor(ReaderTheme.EINK_INK)
                    pageTv.setTextColor(ReaderTheme.EINK_MUTED)
                }

                return row
            }
        }
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, position, _ ->
            val target = tocList.getOrNull(position) ?: return@setOnItemClickListener
            dlg.dismiss()
            pushHistoryAndJump(BookLocation(target.chapterIndex, 0, 0f))
        }

        val activeIndex = tocList.indexOfFirst { it.chapterIndex >= curLoc.chapterIndex }.takeIf { it >= 0 }
            ?: tocList.indexOfLast { it.chapterIndex <= curLoc.chapterIndex }.takeIf { it >= 0 }
        if (activeIndex != null && activeIndex in tocList.indices) {
            listView.setSelection((activeIndex - 1).coerceAtLeast(0))
        }
        root.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        dlg = AlertDialog.Builder(this)
            .setView(root)
            .create()

        dlg.showWithOptimalWidth(this, enforceBalancedMargins = true, onBack = onBack)

        // 기본 다이얼로그 패널 여백 제거
        dlg.window?.findViewById<View>(resources.getIdentifier("topPanel", "id", "android"))?.visibility = View.GONE
        dlg.window?.findViewById<View>(resources.getIdentifier("buttonPanel", "id", "android"))?.visibility = View.GONE
    }

    private fun collectCustomFonts(): List<File> {
        val appFontDir = File(filesDir, "fonts").apply { mkdirs() }
        val sdFontDir = File("/sdcard/Fonts")
        val list = ArrayList<File>()
        appFontDir.listFiles { f -> f.extension.lowercase() in listOf("ttf", "otf") }?.let { list.addAll(it) }
        sdFontDir.listFiles { f -> f.extension.lowercase() in listOf("ttf", "otf") }?.let { list.addAll(it) }
        return list.distinctBy { it.name.lowercase() }.sortedBy { it.name.lowercase() }
    }

    private fun pickFont() {
        val allFonts = collectCustomFonts()
        val currentFont = app.prefs.fontPath

        val presets = listOf(
            Triple("도서 기본 글꼴 (${engine.documentStyle.fontFamily})", "", "DEFAULT"),
            Triple("시스템 명조 (System Serif)", "SYSTEM_SERIF", "SYSTEM_SERIF"),
            Triple("시스템 고딕 (System Sans-serif)", "SYSTEM_SANS", "SYSTEM_SANS")
        )

        val menuItems = ArrayList<Pair<String, () -> Unit>>()

        presets.forEach { (label, path, _) ->
            val isSelected = (currentFont == path || (path.isEmpty() && currentFont.isEmpty()))
            val prefix = if (isSelected) "✓  " else "     "
            menuItems.add("$prefix$label" to {
                app.prefs.fontPath = path
                relayoutNow()
                toast("$label 적용되었습니다.")
            })
        }

        if (allFonts.isNotEmpty()) {
            menuItems.add("── [사용자 추가 글꼴] ──" to {})
            allFonts.forEach { f ->
                val isSelected = (currentFont == f.absolutePath)
                val prefix = if (isSelected) "✓  " else "     "
                menuItems.add("${prefix}사용자 폰트: ${f.nameWithoutExtension}" to {
                    app.prefs.fontPath = f.absolutePath
                    relayoutNow()
                    toast("${f.nameWithoutExtension} 적용되었습니다.")
                })
            }
        }

        menuItems.add("➕ 외부 저장소에서 새 폰트 추가 (.ttf / .otf)" to {
            openFontPicker()
        })

        listDialog("글꼴 설정 (기본 글꼴 · 사용자 폰트)", menuItems.map { it.first }) { i ->
            if (menuItems[i].first.startsWith("──")) return@listDialog
            menuItems[i].second()
        }
    }

    private fun openFontPicker() {
        FolderPickerHelper.show(
            context = this,
            dialogTitle = "폰트 파일 선택 (.ttf/.otf)",
            allowedExtensions = FolderPickerHelper.FONT_EXTENSIONS,
            onFileSelected = { file ->
                scope.launch {
                    val imported = withContext(Dispatchers.IO) {
                        try {
                            val destDir = File(filesDir, "fonts").apply { mkdirs() }
                            val outFile = File(destDir, file.name)
                            file.copyTo(outFile, overwrite = true)
                            Typeface.createFromFile(outFile)
                            outFile
                        } catch (_: Throwable) { null }
                    }
                    if (imported != null) {
                        app.prefs.fontPath = imported.absolutePath
                        relayoutNow()
                        toast("'${imported.nameWithoutExtension}' 폰트가 적용되었습니다.")
                    } else {
                        toast("유효한 .ttf 또는 .otf 폰트 파일을 선택해 주세요.")
                    }
                }
            },
            onSystemPickerFallback = {
                showSystemNavigationBar()
                val intent = android.content.Intent(this@ReaderActivity, DocumentPickerActivity::class.java).apply {
                    putExtra("EXTRA_MODE", "FONT")
                }
                startActivityForResult(intent, 901)
            }
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 901 && resultCode == RESULT_OK && data != null) {
            val uris = ArrayList<android.net.Uri>()
            data.data?.let { uris.add(it) }
            val clip = data.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
            }
            if (uris.isNotEmpty()) {
                scope.launch {
                    var lastFontPath: String? = null
                    var addedCount = 0
                    withContext(Dispatchers.IO) {
                        val destDir = File(filesDir, "fonts").apply { mkdirs() }
                        for (uri in uris) {
                            try {
                                var dispName = "custom_font.ttf"
                                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                                    if (c.moveToFirst()) dispName = c.getString(0) ?: dispName
                                }
                                val ext = dispName.substringAfterLast('.', "").lowercase()
                                if (ext !in listOf("ttf", "otf")) continue
                                val safeFile = File(destDir, dispName.replace(Regex("[^\\p{L}\\p{N}._-]+"), "_"))
                                contentResolver.openInputStream(uri)?.use { inp ->
                                    java.io.FileOutputStream(safeFile).use { out -> inp.copyTo(out) }
                                }
                                if (safeFile.exists() && safeFile.length() > 0L) {
                                    lastFontPath = safeFile.absolutePath
                                    addedCount++
                                }
                            } catch (_: Exception) {}
                        }
                    }
                    if (lastFontPath != null) {
                        app.prefs.fontPath = lastFontPath!!
                        relayoutNow()
                        toast("${addedCount}개의 폰트가 추가 및 적용되었습니다: ${File(lastFontPath!!).name}")
                    } else {
                        toast(".ttf 또는 .otf 형식의 폰트 파일을 선택해주세요")
                    }
                }
            }
        }
    }

    private fun displayMenu() {
        val currentKind = app.prefs.forcedKind
        val isAuto = currentKind.isEmpty()

        data class DisplayModeItem(val id: String, val forcedKind: String, val preset: String, val title: String)
        val modeList = listOf(
            DisplayModeItem("AUTO", "", "AUTO", "자동 감지 (기기 환경에 맞춤 - 권장)"),
            DisplayModeItem("MONO_EINK", DisplayKind.MONO_EINK.name, "MONO_EINK", L10n.t("흑백 E-Ink 모드 강제 적용", "Force Mono E-Ink Mode")),
            DisplayModeItem("COLOR_EINK", DisplayKind.COLOR_EINK.name, "COLOR_EINK", L10n.t("컬러 E-Ink 모드 강제 적용", "Force Color E-Ink Mode")),
            DisplayModeItem("LCD_OLED", DisplayKind.LCD_OLED.name, "GENERIC_TABLET", "일반 LCD / OLED 모드 강제 적용 (컬러)")
        )

        val labels = modeList.map { item ->
            val isSelected = if (item.id == "AUTO") isAuto else (currentKind == item.forcedKind)
            if (isSelected) "✓  ${item.title}" else "     ${item.title}"
        }

        listDialog("디스플레이 해상도 및 화면 모드", labels) { i ->
            val chosen = modeList[i]
            app.prefs.forcedKind = chosen.forcedKind
            app.prefs.displayDevicePreset = chosen.preset
            configureEngine()
            relayoutNow()
            toast("${chosen.title} 적용되었습니다.")
        }
    }

    private fun exportMenu(onBack: (() -> Unit)? = null) {
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        val hlCount = highlights.count { it.kind == 0 }
        val bmCount = highlights.count { it.kind == 1 }
        val bTitle = (book?.title?.ifBlank { null } ?: engine.bookTitle.ifBlank { null } ?: File(path).nameWithoutExtension)
        val bAuthor = book?.author?.ifBlank { null } ?: engine.bookAuthor
        val optBrowse = L10n.t("목록 열람 및 위치 이동", "Browse List & Jump")
        val optZip = L10n.t("📦 하이라이트 압축파일(ZIP) 이메일 전송", "📦 Export Highlights (ZIP) via Email")
        val optShare = L10n.t("📢 독서 기록 공유 (카드 · 이메일)", "📢 Share Reading Notes (Card · Email)")
        val options = mutableListOf(optBrowse, optZip, optShare)

        listDialog(L10n.t("하이라이트 ($hlCount) / 북마크 ($bmCount)", "Highlights ($hlCount) / Bookmarks ($bmCount)"), options, onBack = onBack) { i ->
            val opt = options[i]
            when (opt) {
                optBrowse -> browseHighlights(onBack = { exportMenu(onBack) })
                optZip -> showEmailHighlightsZipDialog(app, bTitle, bAuthor, highlights, onBack = { exportMenu(onBack) })
                optShare -> showEmailShareDialog(null, onBack = { exportMenu(onBack) })
            }
        }
    }

    private fun safeName(s: String) = s.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").take(60)

    /**
     * Unified Email Share Dialog:
     * 1. Displays Book Metadata (Title, Author, Format, Progress) and Book Cover Image preview with attachment toggle.
     * 2. Lets the user enter recipient email address.
     * 3. Lets the user select/deselect from the current quote + saved highlights & bookmarks.
     * 4. Sends book info + attached cover image + selected quotes via email.
     */
    private fun showEmailShareDialog(initialQuote: HighlightEntity? = null, onBack: (() -> Unit)? = null) {
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        val loc = engine.currentLocation()
        val resolvedFormat = (book?.format?.ifBlank { null } ?: (Containers.formatOf(path) ?: BookFormat.TXT).name)
        val resolvedTitle = engine.bookTitle.ifBlank { book?.title ?: "" }.ifBlank { File(path).nameWithoutExtension.ifBlank { L10n.t("Aether SAGA 도서", "Aether SAGA Book") } }
        val resolvedAuthor = engine.bookAuthor.ifBlank { book?.author ?: "" }.ifBlank { L10n.t("저자 미상", "Unknown Author") }
        val b = (book ?: BookEntity(
            path = path,
            title = resolvedTitle,
            author = resolvedAuthor,
            format = resolvedFormat,
            sizeBytes = 0L,
            addedAt = System.currentTimeMillis(),
            chapter = loc.chapterIndex,
            charOffset = loc.charOffset,
            progress = loc.progress
        )).copy(title = resolvedTitle, author = resolvedAuthor, progress = loc.progress)

        showReadingNotesShareDialog(
            app = app,
            book = b,
            highlights = highlights,
            totalChapters = engine.chapters.size,
            rawCoverBytes = engine.coverBytes(),
            isLcd = isLcd,
            initialQuote = initialQuote,
            onBack = onBack
        )
    }

    private fun browseHighlights(onBack: (() -> Unit)? = null) {
        val items = highlights
        if (items.isEmpty()) { toast(L10n.t("저장된 하이라이트나 북마크가 없습니다", "No saved highlights or bookmarks")); return }
        val dm = resources.displayMetrics
        val isLandscape = dm.widthPixels > dm.heightPixels
        val browseH = if (items.size > 4) {
            if (isLandscape) (dm.heightPixels * 0.90f).toInt().coerceAtMost(dp(560))
            else (dm.heightPixels * 0.80f).toInt().coerceAtMost(dp(680))
        } else null
        val bTitle = (book?.title?.ifBlank { null } ?: engine.bookTitle.ifBlank { null } ?: File(path).nameWithoutExtension)
        val bAuthor = book?.author?.ifBlank { null } ?: engine.bookAuthor
        val zipLabel = L10n.t("📦 전체 하이라이트 압축파일(ZIP) 이메일 전송", "📦 Export Highlights (ZIP) via Email")
        val options = listOf(zipLabel) + items.map { (if (it.kind == 1) "🔖 " else "🖍 ") + it.chapterTitle + ": " + it.quote.take(70) }
        listDialog(L10n.t("하이라이트 및 북마크 목록", "Highlights & Bookmarks"), options, customHeight = browseH, onBack = onBack) { i ->
            if (i == 0) {
                showEmailHighlightsZipDialog(app, bTitle, bAuthor, items, onBack = { browseHighlights(onBack) })
                return@listDialog
            }
            val h = items[i - 1]
            val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
            val itemActions = listOf(
                L10n.t("해당 페이지로 이동", "Go to Page"),
                L10n.t("📢 독서 기록 공유 (카드 · 이메일)", "📢 Share Reading Notes (Card · Email)"),
                L10n.t("삭제", "Delete")
            )
            listDialog(h.quote.take(40), itemActions, onBack = { browseHighlights(onBack) }) { a ->
                when (a) {
                    0 -> pushHistoryAndJump(BookLocation(h.chapter, h.startChar, 0f))
                    1 -> showEmailShareDialog(h, onBack = { browseHighlights(onBack) })
                    else -> scope.launch {
                        withContext(Dispatchers.IO) { app.db.highlights().delete(h.id) }
                        highlights = withContext(Dispatchers.IO) { app.db.highlights().forBook(path) }
                        showResult(engine.refreshCurrent(), 0)
                    }
                }
            }
        }
    }

    private fun speakToggle() {
        if (ttsControlPanel?.visibility == View.VISIBLE) {
            if (tts.speaking) {
                pauseTts()
            } else {
                startOrResumeTts()
            }
        } else {
            openTtsControlPanel()
        }
    }

    private fun speakPage(): Boolean = tts.speak(engine.currentPageText().ifBlank { " " })

    private fun extractSentences(text: CharSequence): List<TtsSentence> {
        if (text.isEmpty()) return emptyList()
        val pattern = Pattern.compile("""[^.!?\u2026\n]+(?:[.!?\u2026]+["'”’\)\]]*|\n+|$)""", Pattern.MULTILINE)
        val matcher = pattern.matcher(text)
        val list = ArrayList<TtsSentence>()
        var idx = 0
        while (matcher.find()) {
            val raw = matcher.group()?.trim() ?: continue
            if (raw.isNotEmpty()) {
                var s = matcher.start()
                while (s < text.length && text[s].isWhitespace()) s++
                val e = s + raw.length
                val isDiag = raw.startsWith("\"") || raw.startsWith("“") || raw.startsWith("「") ||
                             raw.startsWith("『") || raw.startsWith("'") || raw.startsWith("‘")
                list.add(TtsSentence(index = idx++, startChar = s, endChar = e, text = raw, isDialogue = isDiag))
            }
        }
        return list
    }

    private fun openTtsControlPanel() {
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        if (!tts.isAudioOutputAvailable()) {
            if (isLcd) {
                toast("TTS 음성 엔진을 시작할 수 없습니다")
            } else {
                toast("블루투스 오디오 또는 이어폰을 연결하면 TTS 낭독이 시작됩니다")
            }
            return
        }

        if (ttsControlPanel == null) {
            buildTtsControlPanel()
        }
        enterReaderMode(ReaderMode.TTS)
        ttsControlPanel?.visibility = View.VISIBLE
        updateTtsVoiceDisplay()

        val loc = engine.currentLocation()
        ttsCurrentChapter = loc.chapterIndex
        val chText = engine.currentChapterText() ?: ""
        ttsSentences = extractSentences(chText)

        if (ttsSentences.isEmpty()) {
            toast("낭독할 텍스트가 없습니다")
            return
        }

        val (pageStart, _) = engine.currentPageCharRange() ?: Pair(0L, 0L)
        ttsSentenceIdx = ttsSentences.indexOfFirst { it.endChar > pageStart }.coerceAtLeast(0)

        if (tts.isBtAudioConnected() || tts.isHeadsetConnected()) {
            toast("🎧 이어폰/블루투스로 TTS 낭독을 시작합니다")
        } else if (isLcd) {
            toast("🔊 스피커로 TTS 낭독을 시작합니다")
        } else {
            toast("TTS 낭독을 시작합니다")
        }

        startOrResumeTts()
    }

    private fun applyTtsKeepScreenOn(enable: Boolean) {
        if (enable) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            view.keepScreenOn = true
            rootFrame.keepScreenOn = true
            ttsControlPanel?.keepScreenOn = true
            handler.removeCallbacks(idleDim)
            if (::frontlight.isInitialized) frontlight.restore()
            try {
                if (ttsWakeLock == null) {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    @Suppress("DEPRECATION")
                    ttsWakeLock = pm?.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "AetherSAGA:TtsKeepScreenOn")
                }
                if (ttsWakeLock?.isHeld == false) {
                    ttsWakeLock?.acquire(2 * 60 * 60 * 1000L) // Safety timeout: 2 hours
                }
            } catch (_: Throwable) {}
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (::view.isInitialized) view.keepScreenOn = false
            if (::rootFrame.isInitialized) rootFrame.keepScreenOn = false
            ttsControlPanel?.keepScreenOn = false
            try {
                if (ttsWakeLock?.isHeld == true) {
                    ttsWakeLock?.release()
                }
            } catch (_: Throwable) {}
            if (::tts.isInitialized && ::frontlight.isInitialized && !isFinishing && !isDestroyed) {
                resetIdle()
            }
        }
    }

    private var ttsPlaybackRequested: Boolean = false

    private fun startOrResumeTts() {
        ttsPlaybackRequested = true
        applyTtsKeepScreenOn(true)
        updateTtsStatusUi(isPlaying = true)
        speakSentenceAtCurrentIndex()
    }

    private fun speakSentenceAtCurrentIndex() {
        if (ttsSentenceIdx !in ttsSentences.indices) {
            if (!app.prefs.ttsCurrentChapterOnly && ttsCurrentChapter + 1 < engine.chapters.size) {
                scope.launch {
                    var found = false
                    while (ttsCurrentChapter + 1 < engine.chapters.size) {
                        if (!ttsPlaybackRequested || ttsControlPanel?.visibility != View.VISIBLE || isFinishing || isDestroyed) return@launch
                        ttsCurrentChapter++
                        val loc = BookLocation(ttsCurrentChapter, 0L, 0f)
                        val res = engine.goTo(loc)
                        val newText = engine.currentChapterText() ?: ""
                        val extracted = extractSentences(newText)
                        if (extracted.isNotEmpty()) {
                            withContext(Dispatchers.Main) {
                                if (!ttsPlaybackRequested || ttsControlPanel?.visibility != View.VISIBLE || isFinishing || isDestroyed) return@withContext
                                showResult(res, 1)
                                ttsSentences = extracted
                                ttsSentenceIdx = 0
                                speakSentenceAtCurrentIndex()
                            }
                            found = true
                            break
                        }
                    }
                    if (!found) {
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) {
                                toast(L10n.t("책의 마지막까지 낭독을 완료했습니다", "Finished reading aloud to the end of the book"))
                                stopTtsSession()
                            }
                        }
                    }
                }
            } else {
                if (app.prefs.ttsCurrentChapterOnly) {
                    toast(L10n.t("현재 챕터 낭독이 완료되어 정지했습니다.", "Finished reading current chapter."))
                } else {
                    toast(L10n.t("책의 마지막까지 낭독을 완료했습니다", "Finished reading aloud to the end of the book"))
                }
                stopTtsSession()
            }
            return
        }

        val sentence = ttsSentences[ttsSentenceIdx]
        updateTtsStatusUi(isPlaying = true)

        val targetPage = engine.pageForCharOffset(sentence.startChar.toLong())
        val curPage = engine.currentPageIndex
        if (targetPage != null && targetPage != curPage) {
            scope.launch {
                val loc = BookLocation(ttsCurrentChapter, sentence.startChar.toLong(), 0f)
                val res = engine.goTo(loc)
                withContext(Dispatchers.Main) {
                    if (!ttsPlaybackRequested || ttsControlPanel?.visibility != View.VISIBLE || isFinishing || isDestroyed) return@withContext
                    showResult(res, if (targetPage > curPage) 1 else -1)
                    applySentenceHighlightAndSpeak(sentence)
                }
            }
        } else {
            applySentenceHighlightAndSpeak(sentence)
        }
    }

    private fun applySentenceHighlightAndSpeak(sentence: TtsSentence) {
        resetIdle()
        view.keepScreenOn = true
        val rects = engine.selectionBounds(
            TextRange(ttsCurrentChapter, sentence.startChar.toLong(), sentence.endChar.toLong(), sentence.text)
        )
        view.ttsHighlightRects = rects
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        if (isLcd && app.prefs.ttsMultiVoiceEnabled && sentence.isDialogue) {
            tts.setDialogueMode(true, app.prefs.ttsDialoguePitch)
        } else {
            tts.setDialogueMode(false, app.prefs.ttsPitch)
        }
        tts.speakSentence(sentence.text, "sentence_${sentence.index}")
    }

    private fun onTtsSentenceFinished() {
        if (!tts.speaking) return
        ttsSentenceIdx++
        speakSentenceAtCurrentIndex()
    }

    private fun pauseTts() {
        ttsPlaybackRequested = false
        tts.pause()
        applyTtsKeepScreenOn(false)
        updateTtsStatusUi(isPlaying = false)
    }

    private fun stopTtsSession() {
        ttsPlaybackRequested = false
        ttsSleepTimer?.cancel()
        tts.stop()
        view.ttsHighlightRects = null
        applyTtsKeepScreenOn(false)
        updateTtsStatusUi(isPlaying = false)
    }

    private fun closeTtsControlPanel() {
        stopTtsSession()
        ttsControlPanel?.visibility = View.GONE
    }

    private fun prevTtsSentence() {
        ttsPlaybackRequested = true
        applyTtsKeepScreenOn(true)
        if (ttsSentenceIdx > 0) {
            ttsSentenceIdx--
            speakSentenceAtCurrentIndex()
        } else if (ttsCurrentChapter > 0) {
            ttsCurrentChapter--
            scope.launch {
                val loc = BookLocation(ttsCurrentChapter, 0L, 0f)
                val res = engine.goTo(loc)
                withContext(Dispatchers.Main) {
                    if (!ttsPlaybackRequested || isFinishing || isDestroyed) return@withContext
                    showResult(res, -1)
                    val newText = engine.currentChapterText() ?: ""
                    ttsSentences = extractSentences(newText)
                    ttsSentenceIdx = (ttsSentences.size - 1).coerceAtLeast(0)
                    if (ttsSentences.isNotEmpty()) {
                        speakSentenceAtCurrentIndex()
                    }
                }
            }
        }
    }

    private fun nextTtsSentence() {
        ttsPlaybackRequested = true
        applyTtsKeepScreenOn(true)
        if (ttsSentenceIdx + 1 < ttsSentences.size) {
            ttsSentenceIdx++
            speakSentenceAtCurrentIndex()
        } else if (ttsCurrentChapter + 1 < engine.chapters.size) {
            ttsCurrentChapter++
            scope.launch {
                val loc = BookLocation(ttsCurrentChapter, 0L, 0f)
                val res = engine.goTo(loc)
                withContext(Dispatchers.Main) {
                    if (!ttsPlaybackRequested || isFinishing || isDestroyed) return@withContext
                    showResult(res, 1)
                    val newText = engine.currentChapterText() ?: ""
                    ttsSentences = extractSentences(newText)
                    ttsSentenceIdx = 0
                    if (ttsSentences.isNotEmpty()) {
                        speakSentenceAtCurrentIndex()
                    }
                }
            }
        }
    }

    private fun setTtsSpeed(rate: Float) {
        tts.setSpeed(rate)
        app.prefs.ttsSpeed = rate
        updateTtsSpeedButtons()
        if (tts.speaking) {
            speakSentenceAtCurrentIndex()
        }
    }

    private fun updateTtsSpeedButtons() {
        val isEink = if (::strategy.isInitialized) strategy.kind != DisplayKind.LCD_OLED else true
        val current = tts.currentSpeed
        for ((spd, btn) in ttsSpeedButtons) {
            val isSelected = Math.abs(spd - current) < 0.05f
            btn.typeface = if (isSelected) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
            if (isSelected) {
                btn.setTextColor(Color.WHITE)
                btn.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(6).toFloat()
                    setColor(if (isEink) ReaderTheme.EINK_INK else 0xFF1F5E9C.toInt())
                }
            } else {
                btn.setTextColor(if (isEink) Color.BLACK else 0xFF334155.toInt())
                btn.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(6).toFloat()
                    setColor(if (isEink) Color.WHITE else 0xFFF8FAFC.toInt())
                    setStroke(dp(1), if (isEink) ReaderTheme.EINK_BORDER_CONTRAST else 0xFFE2E8F0.toInt())
                }
            }
        }
    }

    private fun updateTtsStatusUi(isPlaying: Boolean) {
        val isEink = if (::strategy.isInitialized) strategy.kind != DisplayKind.LCD_OLED else true
        if (isPlaying) {
            ttsStatusTv?.text = L10n.t("🔊 TTS 낭독 중", "🔊 Reading Aloud")
            ttsStatusTv?.setTextColor(if (isEink) Color.BLACK else 0xFF1F5E9C.toInt())
            ttsPlayPauseBtn?.text = L10n.t("❚❚ 일시정지", "❚❚ Pause")
        } else {
            ttsStatusTv?.text = L10n.t("❚❚ 낭독 일시정지", "❚❚ Paused")
            ttsStatusTv?.setTextColor(if (isEink) 0xFF555555.toInt() else 0xFF64748B.toInt())
            ttsPlayPauseBtn?.text = L10n.t("▶ 재생", "▶ Play")
        }
        val total = ttsSentences.size
        val cur = if (total > 0) (ttsSentenceIdx + 1).coerceIn(1, total) else 0
        val pct = if (total > 0) (cur * 100 / total) else 0
        ttsProgressTv?.text = "문장 $cur / $total ($pct%)"
        updateTtsVoiceDisplay()
        mediaSessionHelper?.updatePlaybackState(isPlaying)
    }

    private fun buildTtsControlPanel() {
        val isEink = if (::strategy.isInitialized) strategy.kind != DisplayKind.LCD_OLED else true
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(if (isEink) Color.WHITE else 0xFFFFFFFF.toInt())
                if (isEink) {
                    setStroke(dp(2), ReaderTheme.EINK_BORDER_CONTRAST)
                } else {
                    setStroke(dp(1), 0xFFCBD5E1.toInt())
                }
            }
            if (!isEink) {
                elevation = dp(10).toFloat()
            }
        }

        // Row 1: Header (Status + Progress + ScreenOn + Close)
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }

        val statusBadge = TextView(this).apply {
            text = L10n.t("🔊 TTS 낭독 중", "🔊 Reading Aloud")
            setPtSize(7.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(if (isEink) 0xFFEEEEEE.toInt() else 0xFFEEF2FF.toInt())
                setStroke(dp(1), if (isEink) ReaderTheme.EINK_BORDER_CONTRAST else 0xFFC7D2FE.toInt())
            }
            setTextColor(if (isEink) Color.BLACK else 0xFF1F5E9C.toInt())
        }
        ttsStatusTv = statusBadge

        val progressTv = TextView(this).apply {
            text = "문장 0 / 0"
            setPtSize(7.5f)
            setTextColor(if (isEink) 0xFF555555.toInt() else 0xFF64748B.toInt())
            setPadding(dp(8), 0, dp(8), 0)
        }
        ttsProgressTv = progressTv

        val screenOnBadge = TextView(this).apply {
            text = L10n.t("⚡ 화면 켜짐 유지", "⚡ Keep Screen On")
            setPtSize(7f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(if (isEink) 0xFF444444.toInt() else 0xFF15803D.toInt())
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            setPtSize(9.5f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(if (isEink) Color.BLACK else 0xFF475569.toInt())
            setPadding(dp(10), dp(2), dp(10), dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(if (isEink) 0xFFF5F5F5.toInt() else 0xFFF1F5F9.toInt())
                setStroke(dp(1), if (isEink) ReaderTheme.EINK_BORDER_CONTRAST else 0xFFE2E8F0.toInt())
            }
            setOnClickListener {
                closeTtsControlPanel()
            }
        }

        row1.addView(statusBadge)
        row1.addView(progressTv)
        row1.addView(screenOnBadge)
        row1.addView(spacer)
        row1.addView(closeBtn)
        panel.addView(row1)

        // Divider
        panel.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                bottomMargin = dp(6)
            }
            setBackgroundColor(if (isEink) 0xFFDDDDDD.toInt() else 0xFFF1F5F9.toInt())
        })

        // Row 2: Quick Settings (Current Chapter Only & Voice/Pitch Settings)
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }

        val chapterLimitBtn = TextView(this).apply {
            setPtSize(7.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(7), dp(8), dp(7))
            setOnClickListener {
                val p = app.prefs
                p.ttsCurrentChapterOnly = !p.ttsCurrentChapterOnly
                updateTtsVoiceDisplay()
                toast(if (p.ttsCurrentChapterOnly) {
                    L10n.t("📑 현재 챕터까지만 낭독합니다 (ON • 취침 모드)", "Reading current chapter only (ON)")
                } else {
                    L10n.t("📖 책 끝까지 계속 낭독합니다 (OFF • 전체 독서)", "Reading whole book continuously (OFF)")
                })
            }
        }
        ttsChapterLimitBtn = chapterLimitBtn

        val voiceSettingsBtn = TextView(this).apply {
            setPtSize(7.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(7), dp(8), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(if (isEink) Color.WHITE else 0xFFF8FAFC.toInt())
                setStroke(dp(1), if (isEink) ReaderTheme.EINK_BORDER_CONTRAST else 0xFFCBD5E1.toInt())
            }
            setTextColor(if (isEink) Color.BLACK else 0xFF1E293B.toInt())
            setOnClickListener {
                showTtsVoiceSettingsDialog()
            }
        }
        ttsVoiceSettingsBtn = voiceSettingsBtn

        val sleepTimerBtn = TextView(this).apply {
            val rem = ttsSleepTimer?.remainingMinutes() ?: 0
            text = if (rem > 0) "⏱ ${rem}m" else L10n.t("⏱ 취침", "⏱ Sleep")
            setPtSize(7.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(if (isEink) Color.WHITE else 0xFFF8FAFC.toInt())
                setStroke(dp(1), if (isEink) ReaderTheme.EINK_BORDER_CONTRAST else 0xFFCBD5E1.toInt())
            }
            setTextColor(if (isEink) Color.BLACK else 0xFF1E293B.toInt())
            setOnClickListener { showTtsSleepTimerDialog() }
        }
        ttsSleepTimerBtn = sleepTimerBtn

        row2.addView(chapterLimitBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f).apply { rightMargin = dp(5) })
        row2.addView(voiceSettingsBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f).apply { rightMargin = dp(5) })
        row2.addView(sleepTimerBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f))
        panel.addView(row2)

        // Divider
        panel.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                bottomMargin = dp(6)
            }
            setBackgroundColor(if (isEink) 0xFFDDDDDD.toInt() else 0xFFF1F5F9.toInt())
        })

        // Row 3: Playback & Navigation Controls
        val row3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }

        val prevBtn = TextView(this).apply {
            text = L10n.t("◀◀ 이전 문장", "◀◀ Prev")
            setPtSize(8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(if (isEink) Color.BLACK else 0xFF1E293B.toInt())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(if (isEink) Color.WHITE else 0xFFF8FAFC.toInt())
                setStroke(dp(1), if (isEink) ReaderTheme.EINK_BORDER_CONTRAST else 0xFFCBD5E1.toInt())
            }
            setOnClickListener { prevTtsSentence() }
        }

        val playPauseBtn = TextView(this).apply {
            text = L10n.t("❚❚ 일시정지", "❚❚ Pause")
            setPtSize(9.5f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(if (isEink) ReaderTheme.EINK_INK else 0xFF1F5E9C.toInt())
            }
            setOnClickListener {
                if (tts.speaking) {
                    pauseTts()
                } else {
                    startOrResumeTts()
                }
            }
        }
        ttsPlayPauseBtn = playPauseBtn

        val nextBtn = TextView(this).apply {
            text = L10n.t("다음 문장 ▶▶", "Next ▶▶")
            setPtSize(8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(if (isEink) Color.BLACK else 0xFF1E293B.toInt())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(if (isEink) Color.WHITE else 0xFFF8FAFC.toInt())
                setStroke(dp(1), if (isEink) ReaderTheme.EINK_BORDER_CONTRAST else 0xFFCBD5E1.toInt())
            }
            setOnClickListener { nextTtsSentence() }
        }

        val stopBtn = TextView(this).apply {
            text = L10n.t("⏹ 정지", "⏹ Stop")
            setPtSize(8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(if (isEink) Color.BLACK else 0xFFB91C1C.toInt())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(if (isEink) Color.WHITE else 0xFFFEF2F2.toInt())
                setStroke(dp(1), if (isEink) ReaderTheme.EINK_BORDER_CONTRAST else 0xFFFCA5A5.toInt())
            }
            setOnClickListener { stopTtsSession() }
        }

        row3.addView(prevBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f).apply { rightMargin = dp(6) })
        row3.addView(playPauseBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f).apply { rightMargin = dp(6) })
        row3.addView(nextBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f).apply { rightMargin = dp(6) })
        row3.addView(stopBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f))
        panel.addView(row3)

        // Divider
        panel.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                bottomMargin = dp(8)
            }
            setBackgroundColor(if (isEink) 0xFFDDDDDD.toInt() else 0xFFF1F5F9.toInt())
        })

        // Row 4: Speed Controls
        val row4 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val speedLabel = TextView(this).apply {
            text = L10n.t("낭독 속도", "Speed")
            setPtSize(7.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(if (isEink) 0xFF444444.toInt() else 0xFF64748B.toInt())
            setPadding(0, 0, dp(10), 0)
        }
        row4.addView(speedLabel)

        ttsSpeedButtons.clear()
        val speedValues = listOf(0.5f, 0.8f, 1.0f, 1.2f, 1.5f, 2.0f)
        for (spd in speedValues) {
            val spdBtn = TextView(this).apply {
                text = "${spd}x"
                setPtSize(7.5f)
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(4), dp(4), dp(4))
                setOnClickListener { setTtsSpeed(spd) }
            }
            ttsSpeedButtons.add(Pair(spd, spdBtn))
            row4.addView(spdBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(3)
                rightMargin = dp(3)
            })
        }
        panel.addView(row4)
        updateTtsSpeedButtons()
        updateTtsVoiceDisplay()

        ttsControlPanel = panel
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            leftMargin = dp(14)
            rightMargin = dp(14)
            bottomMargin = dp(14)
        }
        rootFrame.addView(panel, params)
    }


    private var ttsSleepTimer: com.aether.reader.features.tts.TtsSleepTimer? = null
    private var ttsSleepTimerBtn: TextView? = null

    private fun showTtsSleepTimerDialog() {
        val presets = com.aether.reader.features.tts.TtsSleepTimer.PRESET_MINUTES
        val labels = presets.map { m ->
            if (m == 0) L10n.t("끄기 (Off)", "Off") else "${m}m"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(L10n.t("⏱ TTS 취침 타이머", "⏱ Sleep Timer"))
            .setItems(labels) { d, which ->
                d.dismiss()
                val mins = presets[which]
                if (ttsSleepTimer == null) {
                    ttsSleepTimer = com.aether.reader.features.tts.TtsSleepTimer(
                        handler = handler,
                        onTick = { rem ->
                            ttsSleepTimerBtn?.text = if (rem > 0) "⏱ ${rem}m" else L10n.t("⏱ 취침", "⏱ Sleep")
                        },
                        onExpired = {
                            pauseTts()
                            if (!isFinishing && !isDestroyed) {
                                toast(L10n.t("TTS 취침 타이머가 종료되었습니다", "TTS sleep timer finished"))
                            }
                        }
                    )
                }
                if (mins == 0) ttsSleepTimer?.cancel() else ttsSleepTimer?.start(mins)
            }
            .create()
            .showWithOptimalWidth(this)
    }

    private fun updateTtsVoiceDisplay() {
        val p = app.prefs
        val isEink = if (::strategy.isInitialized) strategy.kind != DisplayKind.LCD_OLED else true
        val badge = formatTtsVoiceBadgeText()
        ttsVoiceBadgeTv?.text = badge

        ttsVoiceSettingsBtn?.apply {
            text = L10n.t("🎙️ 음성/음높이 ($badge)", "🎙️ Voice ($badge)")
        }

        ttsChapterLimitBtn?.apply {
            val on = p.ttsCurrentChapterOnly
            text = if (on) {
                L10n.t("📑 현재 챕터만: ON", "📑 Chapter Only: ON")
            } else {
                L10n.t("📑 현재 챕터만: OFF", "📑 Chapter Only: OFF")
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                if (isEink) {
                    setColor(if (on) 0xFFEEEEEE.toInt() else Color.WHITE)
                    setStroke(dp(if (on) 2 else 1), ReaderTheme.EINK_BORDER_CONTRAST)
                } else {
                    setColor(if (on) 0xFFEFF6FF.toInt() else 0xFFF8FAFC.toInt())
                    setStroke(dp(1), if (on) 0xFF3B82F6.toInt() else 0xFFCBD5E1.toInt())
                }
            }
            setTextColor(if (isEink) Color.BLACK else if (on) 0xFF1D4ED8.toInt() else 0xFF475569.toInt())
        }
    }

    private fun formatTtsVoiceBadgeText(): String {
        val p = app.prefs
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        return if (isLcd && p.ttsMultiVoiceEnabled) {
            L10n.t("다중 화자 ${p.ttsNarratorPitch}x/${p.ttsDialoguePitch}x", "Multi ${p.ttsNarratorPitch}x/${p.ttsDialoguePitch}x")
        } else {
            val vName = if (p.ttsVoiceName.isNotBlank()) {
                val shortName = p.ttsVoiceName.split("-").lastOrNull() ?: p.ttsVoiceName
                if (shortName.length > 6) shortName.take(6) else shortName
            } else {
                L10n.t("기본", "Default")
            }
            "$vName • ${String.format(java.util.Locale.US, "%.1f", p.ttsPitch)}x"
        }
    }

    private fun showTtsVoiceSettingsDialog() {
        tts.ensureInitialized {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
                if (isLcd) {
                    showLcdTtsVoiceStudioDialog()
                } else {
                    showEinkTtsVoiceDialog()
                }
            }
        }
    }

    private fun showEinkTtsVoiceDialog() {
        val p = app.prefs
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        // 0. Sample playback preview at top
        items.add(L10n.t("🔊 [샘플 듣기] 현재 설정 목소리 미리듣기", "🔊 [Play Sample] Preview Current Voice"))
        actions.add {
            tts.speakSample(
                L10n.t("안녕하세요. 에테르 사가 독서 낭독 음성입니다.", "Hello, this is Aether SAGA reading voice."),
                p.ttsVoiceName.takeIf { it.isNotBlank() },
                p.ttsPitch
            )
            toast(L10n.t("🔊 현재 설정 목소리로 샘플을 재생합니다.", "🔊 Playing sample voice."))
        }

        // 1. Chapter Limit option
        val chOnlyLabel = if (p.ttsCurrentChapterOnly) {
            L10n.t("✓ [챕터 제한] 현재 챕터까지만 낭독: ON", "✓ [Chapter Limit] Current Chapter Only: ON")
        } else {
            L10n.t("  [챕터 제한] 현재 챕터까지만 낭독: OFF (책 전체)", "  [Chapter Limit] Current Chapter Only: OFF (Whole Book)")
        }
        items.add(chOnlyLabel)
        actions.add {
            p.ttsCurrentChapterOnly = !p.ttsCurrentChapterOnly
            updateTtsVoiceDisplay()
            toast(if (p.ttsCurrentChapterOnly) {
                L10n.t("현재 챕터까지만 낭독합니다 (ON)", "Read current chapter only (ON)")
            } else {
                L10n.t("책 끝까지 계속 낭독합니다 (OFF)", "Read whole book continuously (OFF)")
            })
        }

        // 2. Pitch Presets with speaker preview
        val pitches = listOf(
            0.8f to L10n.t("차분한 저음 (0.8x)", "Calm Low Pitch (0.8x)"),
            1.0f to L10n.t("기본 표준 (1.0x)", "Standard Pitch (1.0x)"),
            1.2f to L10n.t("밝은 고음 (1.2x)", "Bright High Pitch (1.2x)")
        )
        for ((pitchVal, label) in pitches) {
            val isCur = Math.abs(p.ttsPitch - pitchVal) < 0.05f
            items.add((if (isCur) "✓ " else "  ") + "🔊 $label")
            actions.add {
                p.ttsPitch = pitchVal
                tts.setPitch(pitchVal)
                updateTtsVoiceDisplay()
                tts.speakSample(
                    L10n.t("에테르 사가 음높이 테스트입니다.", "Aether SAGA pitch test."),
                    p.ttsVoiceName.takeIf { it.isNotBlank() },
                    pitchVal
                )
                toast(L10n.t("음높이 설정: $label", "Pitch set: $label"))
            }
        }

        // 3. Curated Offline Voices matching active app language (compact 4-8 speakers)
        val activeLang = L10n.language.substringBefore("-")
        val primaryVoices = tts.getCuratedVoices(activeLang, 8)
        for ((vIdx, v) in primaryVoices.withIndex()) {
            val isCur = (v.name == p.ttsVoiceName)
            val friendly = tts.formatFriendlyVoiceLabel(v, vIdx)
            items.add((if (isCur) "✓ " else "  ") + "🔊 $friendly")
            actions.add {
                p.ttsVoiceName = v.name
                tts.setVoiceByName(v.name)
                updateTtsVoiceDisplay()
                tts.speakSample(
                    L10n.t("안녕하세요. $friendly 입니다.", "Hello, this is $friendly."),
                    v.name,
                    p.ttsPitch
                )
                toast(L10n.t("음성 변경: $friendly", "Voice set: $friendly"))
            }
        }
        if (activeLang != "en") {
            val enVoices = tts.getCuratedVoices("en", 8)
            if (enVoices.isNotEmpty()) {
                items.add("  " + L10n.t("🌐 [영어 원서용] 영어 주요 음성 보기 (${enVoices.size}개)", "🌐 [English Books] English Voices (${enVoices.size})"))
                actions.add {
                    showEnglishVoicesPickerDialog(enVoices) { showEinkTtsVoiceDialog() }
                }
            }
        } else {
            val isCur = p.ttsVoiceName.isBlank()
            items.add((if (isCur) "✓ " else "  ") + L10n.t("🔊 [음성] 시스템 기본 음성", "🔊 [Voice] System Default"))
            actions.add {
                p.ttsVoiceName = ""
                tts.setVoiceByName("")
                updateTtsVoiceDisplay()
                tts.speakSample(
                    L10n.t("안녕하세요. 시스템 기본 음성입니다.", "Hello, this is system default voice."),
                    null,
                    p.ttsPitch
                )
                toast(L10n.t("시스템 기본 음성으로 설정되었습니다.", "Set to system default voice."))
            }
        }

        listDialog(L10n.t("🎙️ E-Ink TTS 음성/음높이 설정", "🎙️ E-Ink TTS Voice & Pitch"), items) { idx ->
            if (idx in actions.indices) {
                actions[idx].invoke()
            }
        }
    }

    private fun showLcdTtsVoiceStudioDialog() {
        val p = app.prefs
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        // 0. Sample playback preview at top
        items.add(L10n.t("🔊 [샘플 듣기] 현재 설정 음성/음높이 전체 테스트", "🔊 [Play Sample] Test Current Voice & Pitch"))
        actions.add {
            tts.speakSample(
                L10n.t("안녕하세요. 에테르 사가 보이스 스튜디오 음성입니다.", "Hello, this is Aether SAGA Voice Studio."),
                p.ttsVoiceName.takeIf { it.isNotBlank() },
                p.ttsPitch
            )
            toast(L10n.t("🔊 현재 설정으로 샘플 음성을 재생합니다.", "🔊 Playing sample voice."))
        }

        // 1. Chapter Limit option
        val chOnlyLabel = if (p.ttsCurrentChapterOnly) {
            L10n.t("✓ [챕터 제한] 현재 챕터까지만 낭독: ON", "✓ [Chapter Limit] Current Chapter Only: ON")
        } else {
            L10n.t("  [챕터 제한] 현재 챕터까지만 낭독: OFF (책 전체)", "  [Chapter Limit] Current Chapter Only: OFF (Whole Book)")
        }
        items.add(chOnlyLabel)
        actions.add {
            p.ttsCurrentChapterOnly = !p.ttsCurrentChapterOnly
            updateTtsVoiceDisplay()
            toast(if (p.ttsCurrentChapterOnly) {
                L10n.t("현재 챕터까지만 낭독합니다 (ON)", "Read current chapter only (ON)")
            } else {
                L10n.t("책 끝까지 계속 낭독합니다 (OFF)", "Read whole book continuously (OFF)")
            })
        }

        // 2. Dialogue / Narrator Separation toggle
        val multiLabel = if (p.ttsMultiVoiceEnabled) {
            L10n.t("✓ [다중 화자] 대화문-서술문 분리 낭독: ON", "✓ [Multi-Voice] Dialogue Separation: ON")
        } else {
            L10n.t("  [다중 화자] 대화문-서술문 분리 낭독: OFF", "  [Multi-Voice] Dialogue Separation: OFF")
        }
        items.add(multiLabel)
        actions.add {
            p.ttsMultiVoiceEnabled = !p.ttsMultiVoiceEnabled
            updateTtsVoiceDisplay()
            toast(if (p.ttsMultiVoiceEnabled) {
                L10n.t("대화문-서술문 다중 화자 분리 낭독 활성화됨", "Multi-voice dialogue separation enabled")
            } else {
                L10n.t("다중 화자 분리 낭독 해제됨", "Multi-voice dialogue separation disabled")
            })
        }

        // 3. Reading Persona Presets with sample previews
        items.add(L10n.t("🔊 [페르소나] 소설/문학 (서술 1.0x / 대화 1.25x)", "🔊 [Preset] Novel (Narrator 1.0x / Dialogue 1.25x)"))
        actions.add {
            p.ttsMultiVoiceEnabled = true
            p.ttsPitch = 1.0f
            p.ttsNarratorPitch = 1.0f
            p.ttsDialoguePitch = 1.25f
            tts.setPitch(1.0f)
            updateTtsVoiceDisplay()
            tts.speakSample(
                L10n.t("그가 말했다. '에테르 사가와 함께하는 즐거운 독서 시간입니다.'", "Enjoy your reading time with Aether SAGA."),
                p.ttsVoiceName.takeIf { it.isNotBlank() },
                1.0f
            )
            toast(L10n.t("소설/문학 페르소나 적용됨", "Novel persona applied"))
        }

        items.add(L10n.t("🔊 [페르소나] 뉴스/학습 (단일 1.05x / 속도 1.2x)", "🔊 [Preset] News/Study (1.05x Pitch / 1.2x Speed)"))
        actions.add {
            p.ttsMultiVoiceEnabled = false
            p.ttsPitch = 1.05f
            p.ttsSpeed = 1.2f
            tts.setPitch(1.05f)
            tts.setSpeed(1.2f)
            updateTtsSpeedButtons()
            updateTtsVoiceDisplay()
            tts.speakSample(
                L10n.t("오늘의 주요 독서 브리핑을 전달해 드립니다.", "Delivering today's reading briefing."),
                p.ttsVoiceName.takeIf { it.isNotBlank() },
                1.05f
            )
            toast(L10n.t("뉴스/학습 페르소나 적용됨", "News/study persona applied"))
        }

        items.add(L10n.t("🔊 [페르소나] 취침/수면 (저음 0.85x / 속도 0.8x)", "🔊 [Preset] Bedtime (0.85x Pitch / 0.8x Speed)"))
        actions.add {
            p.ttsMultiVoiceEnabled = false
            p.ttsPitch = 0.85f
            p.ttsSpeed = 0.8f
            tts.setPitch(0.85f)
            tts.setSpeed(0.8f)
            updateTtsSpeedButtons()
            updateTtsVoiceDisplay()
            tts.speakSample(
                L10n.t("오늘 하루도 수고 많으셨습니다. 편안한 밤 되세요.", "Good work today. Have a peaceful night."),
                p.ttsVoiceName.takeIf { it.isNotBlank() },
                0.85f
            )
            toast(L10n.t("취침/수면 페르소나 적용됨", "Bedtime persona applied"))
        }

        // 4. Base / Narrator Pitch with speaker preview
        val basePitches = listOf(
            0.8f to L10n.t("[서술/기본] 차분한 저음 (0.8x)", "[Narrator] Calm Low (0.8x)"),
            1.0f to L10n.t("[서술/기본] 표준 (1.0x)", "[Narrator] Standard (1.0x)"),
            1.2f to L10n.t("[서술/기본] 밝은 고음 (1.2x)", "[Narrator] Bright High (1.2x)")
        )
        for ((pitchVal, label) in basePitches) {
            val isCur = Math.abs(p.ttsPitch - pitchVal) < 0.05f
            items.add((if (isCur) "✓ " else "  ") + "🔊 $label")
            actions.add {
                p.ttsPitch = pitchVal
                p.ttsNarratorPitch = pitchVal
                tts.setPitch(pitchVal)
                updateTtsVoiceDisplay()
                tts.speakSample(
                    L10n.t("서술문 기본 음높이 테스트입니다.", "Narrator pitch test."),
                    p.ttsVoiceName.takeIf { it.isNotBlank() },
                    pitchVal
                )
                toast(L10n.t("기본 음높이 설정: $label", "Pitch set: $label"))
            }
        }

        // 5. Dialogue Pitch with speaker preview
        val diagPitches = listOf(
            0.95f to L10n.t("[대화문] 중후한 톤 (0.95x)", "[Dialogue] Deep (0.95x)"),
            1.15f to L10n.t("[대화문] 자연스러운 톤 (1.15x)", "[Dialogue] Natural (1.15x)"),
            1.3f to L10n.t("[대화문] 생동감 있는 고음 (1.3x)", "[Dialogue] Vivid High (1.3x)")
        )
        for ((pitchVal, label) in diagPitches) {
            val isCur = Math.abs(p.ttsDialoguePitch - pitchVal) < 0.05f
            items.add((if (isCur) "✓ " else "  ") + "🔊 $label")
            actions.add {
                p.ttsDialoguePitch = pitchVal
                updateTtsVoiceDisplay()
                tts.speakSample(
                    L10n.t("대화문 음높이 테스트입니다.", "Dialogue pitch test."),
                    p.ttsVoiceName.takeIf { it.isNotBlank() },
                    pitchVal
                )
                toast(L10n.t("대화문 음높이 설정: $label", "Dialogue pitch set: $label"))
            }
        }

        // 6. Curated Offline Voices matching active app language + Separate English Submenu
        val activeLang = L10n.language.substringBefore("-")
        val primaryVoices = tts.getCuratedVoices(activeLang, 8)
        for ((vIdx, v) in primaryVoices.withIndex()) {
            val isCur = (v.name == p.ttsVoiceName)
            val friendly = tts.formatFriendlyVoiceLabel(v, vIdx)
            items.add((if (isCur) "✓ " else "  ") + "🔊 $friendly")
            actions.add {
                p.ttsVoiceName = v.name
                tts.setVoiceByName(v.name)
                updateTtsVoiceDisplay()
                tts.speakSample(
                    L10n.t("안녕하세요. $friendly 입니다.", "Hello, this is $friendly."),
                    v.name,
                    p.ttsPitch
                )
                toast(L10n.t("음성 변경: $friendly", "Voice set: $friendly"))
            }
        }
        if (activeLang != "en") {
            val enVoices = tts.getCuratedVoices("en", 8)
            if (enVoices.isNotEmpty()) {
                items.add("  " + L10n.t("🌐 [영어 원서용] 영어 주요 음성 보기 (${enVoices.size}개)", "🌐 [English Books] English Voices (${enVoices.size})"))
                actions.add {
                    showEnglishVoicesPickerDialog(enVoices) { showLcdTtsVoiceStudioDialog() }
                }
            }
        }

        listDialog(L10n.t("🎙️ LCD/OLED 보이스 스튜디오", "🎙️ LCD/OLED Voice Studio"), items) { idx ->
            if (idx in actions.indices) {
                actions[idx].invoke()
            }
        }
    }

    private fun showEnglishVoicesPickerDialog(enVoices: List<android.speech.tts.Voice>, onBack: () -> Unit) {
        val p = app.prefs
        val labels = enVoices.mapIndexed { idx, v ->
            val isCur = (v.name == p.ttsVoiceName)
            (if (isCur) "✓ " else "  ") + "🔊 " + tts.formatFriendlyVoiceLabel(v, idx)
        }
        listDialog(L10n.t("🌐 영어 주요 음성 선택 (US / GB)", "🌐 Select English Voice (US / GB)"), labels, onBack = onBack) { idx ->
            val v = enVoices.getOrNull(idx) ?: return@listDialog
            val friendly = tts.formatFriendlyVoiceLabel(v, idx)
            p.ttsVoiceName = v.name
            tts.setVoiceByName(v.name)
            updateTtsVoiceDisplay()
            tts.speakSample("Hello, this is Aether SAGA reading voice.", v.name, p.ttsPitch)
            toast(L10n.t("음성 변경: $friendly", "Voice set: $friendly"))
        }
    }

    private fun remapKeys(onBack: (() -> Unit)? = null) {
        val tv = TextView(this).apply {
            text = "매핑할 물리 버튼(볼륨키, 페이지키, 블루투스 리모컨 버튼 등)을 눌러주세요..."
            setPadding(dp(20), dp(20), dp(20), dp(20))
            setPtSize(9f)
        }
        val dlg = AlertDialog.Builder(this).setTitle("물리 버튼 매핑").setView(tv).setNegativeButton("취소", null).create()
        dlg.setOnKeyListener { d, code, ev ->
            if (ev.action == KeyEvent.ACTION_DOWN && code != KeyEvent.KEYCODE_BACK) {
                d.dismiss()
                val actions = if (strategy.kind == DisplayKind.LCD_OLED) {
                    ReaderAction.values().filter { it != ReaderAction.FULL_REFRESH }
                } else {
                    ReaderAction.values().toList()
                }
                val names = actions.map { it.name }
                listDialog("${KeyEvent.keyCodeToString(code)} - 짧게 누름 동작", names, onBack = onBack) { s ->
                    app.prefs.setKeyAction(code, false, actions[s])
                    listDialog("${KeyEvent.keyCodeToString(code)} - 길게 누름 동작", names, onBack = onBack) { l ->
                        app.prefs.setKeyAction(code, true, actions[l]); toast("버튼 설정이 저장되었습니다")
                    }
                }
                true
            } else false
        }
        dlg.showWithOptimalWidth(this, onBack = onBack)
    }

    private fun remapZones(onBack: (() -> Unit)? = null) {
        val grid = GridLayout(this).apply {
            rowCount = 3
            columnCount = 3
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val actions = if (strategy.kind == DisplayKind.LCD_OLED) {
            ReaderAction.values().filter { it != ReaderAction.FULL_REFRESH }
        } else {
            ReaderAction.values().toList()
        }

        fun actionDisplayLabel(a: ReaderAction): String = when (a) {
            ReaderAction.NONE -> L10n.t("동작 없음\n(NONE)", "None\n(NONE)")
            ReaderAction.NEXT -> L10n.t("다음 페이지\n(NEXT)", "Next Page\n(NEXT)")
            ReaderAction.PREV -> L10n.t("이전 페이지\n(PREV)", "Prev Page\n(PREV)")
            ReaderAction.FULL_REFRESH -> L10n.t("화면 새로고침\n(REFRESH)", "Refresh\n(REFRESH)")
            ReaderAction.BOOKMARK -> L10n.t("북마크\n(BOOKMARK)", "Bookmark\n(BOOKMARK)")
            ReaderAction.MENU -> L10n.t("메뉴 열기\n(MENU)", "Open Menu\n(MENU)")
            ReaderAction.TOGGLE_DARK -> L10n.t("다크 모드\n(DARK)", "Dark Mode\n(DARK)")
        }

        for (r in 0..2) for (c in 0..2) {
            lateinit var b: Button
            b = button(actionDisplayLabel(app.prefs.zoneAction(r, c))) {
                val curAction = app.prefs.zoneAction(r, c)
                val curIdx = actions.indexOf(curAction).let { if (it < 0) 0 else it }
                val n = actions[(curIdx + 1) % actions.size]
                app.prefs.setZoneAction(r, c, n)
                b.text = actionDisplayLabel(n)
            }
            b.setPtSize(7.5f)
            b.gravity = Gravity.CENTER
            grid.addView(b, GridLayout.LayoutParams().apply {
                width = dp(106)
                height = dp(76)
                setMargins(dp(3), dp(3), dp(3), dp(3))
            })
        }

        val container = FrameLayout(this).apply {
            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER
            }
            addView(grid, lp)
            setPadding(dp(8), dp(16), dp(8), dp(16))
        }

        AlertDialog.Builder(this)
            .setTitle(L10n.t("각 영역을 터치하여 동작을 변경하세요", "Tap each zone to change action"))
            .setView(container)
            .setPositiveButton(L10n.t("완료", "Done"), null)
            .create()
            .showWithOptimalWidth(this, onBack = onBack)
    }

    private fun webdavSettings(onBack: (() -> Unit)? = null) {
        val inkCol = ReaderTheme.EINK_INK
        val cardBgCol = ReaderTheme.EINK_CARD_BG
        val borderCol = ReaderTheme.EINK_BORDER
        val mutedCol = ReaderTheme.EINK_MUTED

        val scroll = android.widget.ScrollView(this).apply {
            enableVisibleScrollbar()
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(10))
        }
        scroll.addView(root)

        // Guide Card
        val guideCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(cardBgCol, 8, borderCol)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val guideTitleTv = TextView(this).apply {
            text = L10n.t("💡 WebDAV 원격 동기화 기능 안내", "💡 WebDAV Remote Sync Guide")
            setPtSize(9.5f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(inkCol)
        }
        val guideDescTv = TextView(this).apply {
            text = L10n.t(
                "• 목적: 여러 기기(스마트폰, 태블릿, E-ink 단말기) 간에 마지막 독서 위치 및 하이라이트/메모를 안전하게 자동 동기화합니다.\n\n" +
                "• 개인정보 보호: 외부 상용 클라우드나 타사 서버를 거치지 않고, 사용자가 보유한 개인 NAS(Synology, QNAP 등)나 사설 클라우드(Nextcloud, ownCloud)와 직접 통신하므로 독서 기록이 안전하게 보호됩니다.\n\n" +
                "• 사용 방법: 개인 클라우드의 WebDAV URL, 아이디, 비밀번호를 입력해 두시면 Wi-Fi 등 네트워크 연결 시 자동으로 동기화됩니다.",
                "• Purpose: Automatically sync last read location, highlights and notes across devices.\n\n" +
                "• Privacy: Connects directly to your private NAS or personal cloud (Nextcloud, ownCloud) without third-party servers.\n\n" +
                "• Usage: Enter your WebDAV URL, username, and password to enable seamless Wi-Fi synchronization."
            )
            setPtSize(8f)
            setTextColor(mutedCol)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(4), 0, 0)
        }
        guideCard.addView(guideTitleTv)
        guideCard.addView(guideDescTv)
        root.addView(guideCard)

        // URL Input
        val urlLabel = TextView(this).apply {
            text = L10n.t("WebDAV 폴더 URL", "WebDAV Folder URL")
            setPtSize(8.5f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(inkCol)
            setPadding(0, dp(12), 0, dp(4))
        }
        val urlInput = EditText(this).apply {
            setText(app.prefs.webdavUrl)
            hint = "https://example.com/remote.php/dav/files/user/"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setPtSize(9f)
            setTextColor(inkCol)
            setHintTextColor(mutedCol)
            background = cardDrawable(cardBgCol, 6, borderCol)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isSingleLine = true
        }
        root.addView(urlLabel)
        root.addView(urlInput)

        // User Input
        val userLabel = TextView(this).apply {
            text = L10n.t("사용자 아이디 (User)", "Username (User)")
            setPtSize(8.5f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(inkCol)
            setPadding(0, dp(8), 0, dp(4))
        }
        val userInput = EditText(this).apply {
            setText(app.prefs.webdavUser)
            hint = L10n.t("아이디 입력", "Enter username")
            setPtSize(9f)
            setTextColor(inkCol)
            setHintTextColor(mutedCol)
            background = cardDrawable(cardBgCol, 6, borderCol)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isSingleLine = true
        }
        root.addView(userLabel)
        root.addView(userInput)

        // Password Input
        val passLabel = TextView(this).apply {
            text = L10n.t("비밀번호 (Password)", "Password")
            setPtSize(8.5f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(inkCol)
            setPadding(0, dp(8), 0, dp(4))
        }
        val passInput = EditText(this).apply {
            setText(app.prefs.webdavPass)
            hint = L10n.t("비밀번호 또는 앱 비밀번호", "Password or App Password")
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            setPtSize(9f)
            setTextColor(inkCol)
            setHintTextColor(mutedCol)
            background = cardDrawable(cardBgCol, 6, borderCol)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isSingleLine = true
        }
        root.addView(passLabel)
        root.addView(passInput)

        val builder = AlertDialog.Builder(this)
            .setTitle(L10n.t("☁ WebDAV 원격 동기화 설정", "☁ WebDAV Remote Sync Settings"))
            .setView(scroll)
            .setPositiveButton(L10n.t("저장 및 동기화", "Save & Sync")) { _, _ ->
                val u = urlInput.text.toString().trim()
                val us = userInput.text.toString().trim()
                val pw = passInput.text.toString().trim()
                app.prefs.webdavUrl = u
                app.prefs.webdavUser = us
                app.prefs.webdavPass = pw
                app.sync.flush()
                toast("WebDAV 동기화 설정이 저장되었습니다")
            }
            .setNegativeButton("취소", null)

        if (app.prefs.webdavUrl.isNotBlank()) {
            builder.setNeutralButton("연결 해제") { _, _ ->
                app.prefs.webdavUrl = ""
                app.prefs.webdavUser = ""
                app.prefs.webdavPass = ""
                toast("WebDAV 연결이 해제되었습니다")
            }
        }

        builder.create().showWithOptimalWidth(this, onBack = onBack)
    }

    // ---- cloud position sync -----------------------------------------------------------

    private fun remoteName(): String = "aethersaga_pos_" + md5(path) + ".json"

    private var syncSnackbar: View? = null

    private fun showWebDavSyncSnackbar(device: String, pct: Int, ch: Int, off: Long) {
        syncSnackbar?.let { rootFrame.removeView(it) }
        val isDark = app.prefs.dark
        val cardBg = if (isDark) 0xEE2A2C30.toInt() else 0xF5FFFFFF.toInt()
        val textFg = if (isDark) 0xFFEEEEEE.toInt() else 0xFF1C1C1E.toInt()
        val borderCol = if (isDark) 0xFF44474E.toInt() else 0xFFD1D5DB.toInt()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), borderCol)
            }
            setPadding(dp(16), dp(10), dp(12), dp(10))
            elevation = dp(8).toFloat()

            val msg = TextView(this@ReaderActivity).apply {
                text = "📖 $device ($pct%)"
                setTextColor(textFg)
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
            }
            addView(msg, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val jumpBtn = TextView(this@ReaderActivity).apply {
                text = "이동"
                setTextColor(Color.WHITE)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(ReaderTheme.ACCENT_PRIMARY_BLUE)
                    cornerRadius = dp(14).toFloat()
                }
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    pushHistoryAndJump(BookLocation(ch, off, 0f))
                    syncSnackbar?.let { rootFrame.removeView(it); syncSnackbar = null }
                }
            }
            val lpJump = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(10)
            }
            addView(jumpBtn, lpJump)

            val closeBtn = TextView(this@ReaderActivity).apply {
                text = "✕"
                setTextColor(if (isDark) 0xFF9E9E9E.toInt() else 0xFF757575.toInt())
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(4), dp(4), dp(4))
                setOnClickListener {
                    syncSnackbar?.let { rootFrame.removeView(it); syncSnackbar = null }
                }
            }
            addView(closeBtn)
        }

        syncSnackbar = card
        val params = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(48)
            leftMargin = dp(24)
            rightMargin = dp(24)
        }
        card.alpha = 0f
        card.translationY = -dp(20).toFloat()
        rootFrame.addView(card, params)
        card.animate().alpha(1f).translationY(0f).setDuration(280L).start()

        handler.postDelayed({
            syncSnackbar?.let {
                it.animate().alpha(0f).translationY(-dp(20).toFloat()).setDuration(240L).withEndAction {
                    rootFrame.removeView(it)
                    if (syncSnackbar === it) syncSnackbar = null
                }.start()
            }
        }, 8000L)
    }

    @Volatile private var remotePullCompleted = false

    private fun pullRemotePosition(b: BookEntity?) {
        val c = app.sync.client()
        if (c == null) {
            remotePullCompleted = true
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                val s = c.get(remoteName()) ?: c.get("aetherreader_pos_" + md5(path) + ".json") ?: return@launch
                val j = JSONObject(s)
                // 3-way merge remote highlights without duplicates
                val remoteHls = j.optJSONArray("highlights")
                if (remoteHls != null && remoteHls.length() > 0) {
                    val existing = app.db.highlights().forBook(path)
                    val existingKeys = existing.map { "${it.chapter}:${it.startChar}:${it.endChar}:${it.kind}" }.toHashSet()
                    var mergedCount = 0
                    for (idx in 0 until remoteHls.length()) {
                        val o = remoteHls.optJSONObject(idx) ?: continue
                        val chH = o.optInt("chapter", -1)
                        val sC = o.optLong("startChar", -1L)
                        val eC = o.optLong("endChar", -1L)
                        val kindH = o.optInt("kind", 0)
                        if (chH < 0 || sC < 0L || eC <= sC) continue
                        val key = "$chH:$sC:$eC:$kindH"
                        if (existingKeys.add(key)) {
                            app.db.highlights().insert(
                                HighlightEntity(
                                    bookPath = path,
                                    kind = kindH,
                                    chapter = chH,
                                    startChar = sC,
                                    endChar = eC,
                                    quote = o.optString("quote", ""),
                                    note = o.optString("note", ""),
                                    style = o.optInt("style", 0),
                                    colorTag = o.optInt("colorTag", 0),
                                    progress = o.optDouble("progress", 0.0).toFloat(),
                                    chapterTitle = o.optString("chapterTitle", ""),
                                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                                    bookTitle = book?.title ?: "",
                                    bookAuthor = book?.author ?: ""
                                )
                            )
                            mergedCount++
                        }
                    }
                    if (mergedCount > 0) {
                        val updatedList = app.db.highlights().forBook(path)
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) {
                                highlights = updatedList
                                if (opened) showResult(engine.refreshCurrent(), 0)
                            }
                        }
                    }
                }
                val upd = j.getLong("updatedAt")
                val ch = j.getInt("chapter"); val off = j.getLong("char")
                val local = b?.lastRead ?: 0L
                if (upd > local && (ch != (b?.chapter ?: 0) || abs(off - (b?.charOffset ?: 0L)) > 2000)) {
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
                        val device = j.optString("device", "외부 기기")
                        val pct = (j.getDouble("progress") * 100).toInt()
                        if (isLcd) {
                            showWebDavSyncSnackbar(device, pct, ch, off)
                        } else {
                            AlertDialog.Builder(this@ReaderActivity)
                                .setTitle("📖 독서 위치 동기화 (WebDAV Sync)")
                                .setMessage("다른 기기($device)에서 더 최근에 읽던 위치($pct%)가 있습니다.\n해당 위치로 이어서 읽으시겠습니까?")
                                .setPositiveButton("이동") { _, _ -> pushHistoryAndJump(BookLocation(ch, off, 0f)) }
                                .setNegativeButton("현재 위치 유지", null)
                                .create()
                                .showWithOptimalWidth(this@ReaderActivity)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                remotePullCompleted = true
            }
        }
    }

    private var lastCheckpointTime = 0L
    private var pagesSinceCheckpoint = 0
    private var lastCheckpointChapter = -1

    /**
     * Periodic & event-driven background checkpoint saving.
     * Prevents progress loss in case of battery outage, abrupt OS process death,
     * or prolonged continuous reading sessions without closing the book.
     */
    private fun checkPeriodicAutoSave(loc: BookLocation) {
        pagesSinceCheckpoint++
        val now = System.currentTimeMillis()
        val chapterChanged = (lastCheckpointChapter >= 0 && loc.chapterIndex != lastCheckpointChapter)
        if (pagesSinceCheckpoint >= 10 || (now - lastCheckpointTime >= 45_000L && pagesSinceCheckpoint >= 1) || chapterChanged) {
            lastCheckpointTime = now
            pagesSinceCheckpoint = 0
            lastCheckpointChapter = loc.chapterIndex
            saveProgress()
        }
    }

    private fun saveProgress() {
        if (!opened) return
        val loc = engine.currentLocation()
        val now = System.currentTimeMillis()
        app.appScope.launch {
            app.db.books().updateProgress(path, now, loc.chapterIndex, loc.charOffset, loc.progress)
            if (loc.progress >= 0.98f) {
                val bTitle = book?.title?.ifBlank { null } ?: java.io.File(path).nameWithoutExtension
                val bAuthor = book?.author ?: ""
                app.recordBookCompleted(path, bTitle, bAuthor, now)
            }
        }
        if (app.sync.client() != null && remotePullCompleted) {
            val localHls = highlights.sortedBy { it.createdAt }.takeLast(500)
            val hlArr = org.json.JSONArray()
            for (h in localHls) {
                hlArr.put(
                    JSONObject()
                        .put("chapter", h.chapter)
                        .put("startChar", h.startChar)
                        .put("endChar", h.endChar)
                        .put("quote", h.quote.take(500))
                        .put("note", h.note.take(500))
                        .put("style", h.style)
                        .put("colorTag", h.colorTag)
                        .put("progress", h.progress.toDouble())
                        .put("chapterTitle", h.chapterTitle.take(120))
                        .put("kind", h.kind)
                        .put("createdAt", h.createdAt)
                )
            }
            val j = JSONObject().put("chapter", loc.chapterIndex).put("char", loc.charOffset).put("progress", loc.progress.toDouble())
                .put("updatedAt", now).put("device", Build.MODEL).put("highlights", hlArr)
            app.sync.enqueue(remoteName(), j.toString(), "application/json")
        }
    }

    // ---- misc / lifecycle ------------------------------------------------------------------

    private fun showHud(t: String) {
        hud.text = t; hud.visibility = View.VISIBLE
        handler.removeCallbacks(hideHud); handler.postDelayed(hideHud, 900)
    }
    private val hideHud = Runnable { hud.visibility = View.GONE }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun resetIdle() {
        if (::frontlight.isInitialized) frontlight.restore()
        handler.removeCallbacks(idleDim)
        if (!tts.speaking) {
            handler.postDelayed(idleDim, app.prefs.idleDimMinutes * 60_000L)
        }
    }

    private fun isTtsVolumeMode(): Boolean =
        ttsControlPanel?.visibility == View.VISIBLE || ttsPlaybackRequested || (::tts.isInitialized && tts.speaking)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        resetIdle()
        if (mediaSessionHelper?.handleDirectKeyEvent(event) == true) return true
        // While TTS panel is open or speaking, let volume buttons control audio volume instead of turning pages
        if (isTtsVolumeMode() && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return super.onKeyDown(keyCode, event)
        }
        if (keyCode == KeyEvent.KEYCODE_BACK && overlayContainer.visibility == View.VISIBLE) {
            hideOverlay()
            return true
        }
        return keys.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)
    }
    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        if (isTtsVolumeMode() && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return super.onKeyLongPress(keyCode, event)
        }
        return keys.onKeyLongPress(keyCode) || super.onKeyLongPress(keyCode, event)
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (mediaSessionHelper?.handleDirectKeyEvent(event) == true) return true
        if (isTtsVolumeMode() && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return super.onKeyUp(keyCode, event)
        }
        return keys.onKeyUp(keyCode, event) || super.onKeyUp(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        mediaSessionHelper?.setActive(true)
        if (::orientationMgr.isInitialized) orientationMgr.start()
        if (::view.isInitialized) view.hideSystemBars()
        if (::app.isInitialized) {
            if (app.prefs.pomodoroTimer) {
                handler.removeCallbacks(pomodoroRunnable)
                handler.postDelayed(pomodoroRunnable, 1000L)
            }
            if (app.prefs.autoTurnEnabled && opened) {
                resetAutoPageTurnTimer()
            }
        }
        resetIdle()
    }
    override fun onPause() {
        super.onPause()
        mediaSessionHelper?.setActive(false)
        if (::orientationMgr.isInitialized) orientationMgr.stop()
        handler.removeCallbacks(idleDim)
        stopAutoPageTurn()
        handler.removeCallbacks(pomodoroRunnable)
        if (opened) saveProgress()
        if (::app.isInitialized) {
            app.flushReadingStatsImmediate()
            com.aether.reader.features.sync.GoogleDriveSyncHelper.triggerAutoSaveIfDue(app)
        }
        if (::tts.isInitialized) pauseTts()
        applyTtsKeepScreenOn(false)
        handler.removeCallbacks(idleDim)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (activeSelectionBar != null) {
            clearAllSelection()
            return
        }
        if (activeHighlightDeleteAnchor != null) {
            dismissHighlightDeleteButton()
            return
        }
        super.onBackPressed()
    }

        override fun finish() { super.finish(); overridePendingTransition(0, 0) }

    private fun showAdvancedFeaturesMenu(onBack: (() -> Unit)? = null) {
        val hw = app.hardware
        val p = app.prefs
        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            enableVisibleScrollbar()
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        scroll.addView(box)
        lateinit var dlg: AlertDialog
        val updaters = ArrayList<() -> Unit>()

        fun addToggleRow(
            card: LinearLayout,
            title: String,
            desc: String,
            isLast: Boolean,
            stateProvider: () -> Boolean,
            onToggle: () -> Unit
        ) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val titleTv = TextView(this).apply {
                text = title
                setPtSize(9f)
                setTextColor(ReaderTheme.EINK_INK)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            val descTv = TextView(this).apply {
                text = desc
                setPtSize(7.5f)
                setTextColor(ReaderTheme.EINK_MUTED)
            }
            col.addView(titleTv)
            col.addView(descTv)

            lateinit var sw: ToggleSwitchView
            val refreshSw = {
                sw.isChecked = stateProvider()
            }
            sw = toggleSwitch(stateProvider()) {
                onToggle()
                updaters.forEach { it() }
            }
            updaters += refreshSw

            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            row.addView(sw)
            card.addView(row)
            if (!isLast) card.addView(thinDivider())
        }

        // 0. 언어 설정 (Language Settings)
        box.addView(sectionHeader(L10n.t("언어 설정 (Language)", "Language Settings")))
        val langCard = settingsCardContainer()
        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val langCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val langTitle = TextView(this).apply {
            text = L10n.t("앱 언어 (Language)", "App Language")
            setPtSize(9f)
            setTextColor(ReaderTheme.EINK_INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val curLangDisplay = L10n.currentOption().displayLabel
        val langDesc = TextView(this).apply {
            text = L10n.t("현재 언어: $curLangDisplay", "Current: $curLangDisplay")
            setPtSize(7.5f)
            setTextColor(ReaderTheme.EINK_MUTED)
        }
        langCol.addView(langTitle)
        langCol.addView(langDesc)

        val langBtn = pillButton(curLangDisplay, ReaderTheme.EINK_INK, ReaderTheme.EINK_CARD_BG, ReaderTheme.EINK_BORDER) {
            dlg.dismiss()
            val opts = L10n.SUPPORTED_LANGUAGES
            val languages = opts.map { it.displayLabel }.toTypedArray()
            val currentIdx = opts.indexOfFirst { it.code == L10n.language }.coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle(L10n.t("언어 선택 (Select Language)", "Select Language"))
                .setSingleChoiceItems(languages, currentIdx) { d, which ->
                    d.dismiss()
                    val selectedCode = opts[which].code
                    p.language = selectedCode
                    L10n.setLanguage(this@ReaderActivity, selectedCode, p)
                    recreate()
                }
                .setNegativeButton(L10n.t("취소", "Cancel"), null)
                .create()
                .showWithOptimalWidth(this, onBack = { showAdvancedFeaturesMenu(onBack) })
        }
        langRow.addView(langCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        langRow.addView(langBtn)
        langCard.addView(langRow)
        box.addView(langCard)

        // Gemini AI Reading Assistant Section (Only available on LCD/OLED devices)
        val isLcd = app.isLcdMode(if (::strategy.isInitialized) strategy else null)
        if (isLcd) {
            box.addView(sectionHeader(L10n.t("✨ Gemini AI 독서 어시스턴트", "✨ Gemini AI Reading Assistant")))
            val geminiCard = settingsCardContainer()
            addToggleRow(
                geminiCard,
                L10n.t("Gemini AI 독서 도우미 켜기", "Enable Gemini AI Assistant"),
                L10n.t("문장 탭 및 텍스트 선택 시 AI 심층 해석 & 1:1 토론 메뉴 활성화", "Enable AI in-depth analysis & 1:1 discussion on text selection"),
                false,
                { p.geminiAiEnabled }
            ) {
                p.geminiAiEnabled = !p.geminiAiEnabled
                toast(if (p.geminiAiEnabled) L10n.t("Gemini AI 독서 도우미가 켜졌습니다", "Gemini AI Assistant enabled") else L10n.t("Gemini AI 독서 도우미가 꺼졌습니다", "Gemini AI Assistant disabled"))
            }

            val apiKeyRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val apiCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val apiTitleTv = TextView(this).apply {
                text = L10n.t("🔑 Gemini API Key (인앱 1:1 실시간 대화)", "🔑 Gemini API Key (In-App Chat)")
                setPtSize(9f)
                setTextColor(ReaderTheme.EINK_INK)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            val keyStatus = if (p.geminiApiKey.isNotBlank()) L10n.t("✅ 등록됨 (인앱 1:1 실시간 대화 모드)", "✅ Configured (In-App Chat Mode)") else L10n.t("ℹ️ 미등록 (무료 API 키 등록 시 인앱 활성화)", "ℹ️ Not set (Register free API key to activate)")
            val apiDescTv = TextView(this).apply {
                text = keyStatus
                setPtSize(7.5f)
                setTextColor(if (p.geminiApiKey.isNotBlank()) 0xFF16A34A.toInt() else ReaderTheme.EINK_MUTED)
            }
            apiCol.addView(apiTitleTv)
            apiCol.addView(apiDescTv)

            val setKeyBtn = pillButton(L10n.t("키 설정", "Set Key"), ReaderTheme.EINK_INK, ReaderTheme.EINK_CARD_BG, ReaderTheme.EINK_BORDER) {
                dlg.dismiss()
                inputDialog(L10n.t("Google Gemini API Key 입력", "Enter Gemini API Key"), initial = p.geminiApiKey) { newKey ->
                    p.geminiApiKey = newKey.trim()
                    toast(if (p.geminiApiKey.isNotBlank()) L10n.t("Gemini API Key가 저장되었습니다. (인앱 대화 활성화)", "Gemini API Key saved. (In-App Chat Active)") else L10n.t("API Key가 비워졌습니다.", "API Key cleared."))
                    showAdvancedFeaturesMenu(onBack)
                }
            }
            apiKeyRow.addView(apiCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            apiKeyRow.addView(setKeyBtn)
            geminiCard.addView(apiKeyRow)
            box.addView(geminiCard)
        }

        box.addView(sectionHeader(L10n.t("시선 집중 및 가독성 보조", "Focus & Readability Tools")))
        val focusCard = settingsCardContainer()
        addToggleRow(
            focusCard,
            L10n.t("독서 룰러 (Reading Ruler)", "Reading Ruler"),
            L10n.t("현재 읽는 문장에 시선 가이드 표시 (화면 터치/드래그 시 문장 이동)", "Visual sentence line guide for focus"),
            false,
            { p.readingRuler }
        ) {
            p.readingRuler = !p.readingRuler
            view.readingRulerEnabled = p.readingRuler
            if (p.readingRuler) {
                if (view.rulerY < 0f) view.rulerY = view.height / 2f
                val targetY = view.rulerY.toInt()
                view.rulerSentenceRects = engine.sentenceBoundsAt(view.width / 2, targetY)
            } else {
                view.rulerSentenceRects = null
            }
            view.invalidate()
        }
        addToggleRow(
            focusCard,
            L10n.t("포모도로 집중 타이머", "Pomodoro Focus Timer"),
            L10n.t("25분 독서 집중 세션 타이머를 하단 상태바에 표시", "Display 25-minute reading focus timer"),
            false,
            { p.pomodoroTimer }
        ) {
            p.pomodoroTimer = !p.pomodoroTimer
            if (p.pomodoroTimer) startPomodoroTimer() else stopPomodoroTimer()
        }
        addToggleRow(
            focusCard,
            L10n.t("핸즈프리 자동 책넘김", "Hands-Free Auto Page Turn"),
            L10n.t("설정된 시간마다 자동으로 다음 페이지로 이동 (${p.autoTurnSeconds}초)", "Automatically advance pages every ${p.autoTurnSeconds}s"),
            false,
            { p.autoTurnEnabled }
        ) {
            p.autoTurnEnabled = !p.autoTurnEnabled
            if (p.autoTurnEnabled) startAutoPageTurn() else stopAutoPageTurn()
        }

        val autoIntervalRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val autoIntervalLabel = TextView(this).apply {
            text = L10n.t("↳ 자동 넘김 간격", "↳ Auto Turn Interval")
            setPtSize(8f)
            setTextColor(ReaderTheme.EINK_MUTED)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val autoIntervalVal = TextView(this).apply {
            text = L10n.t("${p.autoTurnSeconds}초", "${p.autoTurnSeconds}s")
            setPtSize(8.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ReaderTheme.EINK_INK)
            setPadding(dp(8), 0, dp(8), 0)
        }
        val btnStrokePx = if (isLcd) dp(1) else dp(2)
        val autoMinusBtn = pillButton(
            L10n.t("-5초", "-5s"),
            ReaderTheme.EINK_INK,
            if (isLcd) ReaderTheme.EINK_PAPER else Color.WHITE,
            if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_DIVIDER_CONTRAST,
            btnStrokePx
        ) {
            p.autoTurnSeconds = (p.autoTurnSeconds - 5).coerceIn(10, 120)
            autoIntervalVal.text = L10n.t("${p.autoTurnSeconds}초", "${p.autoTurnSeconds}s")
            if (p.autoTurnEnabled) resetAutoPageTurnTimer()
        }.apply { setPadding(dp(6), dp(2), dp(6), dp(2)) }
        val autoPlusBtn = pillButton(
            L10n.t("+5초", "+5s"),
            ReaderTheme.EINK_INK,
            if (isLcd) ReaderTheme.EINK_PAPER else Color.WHITE,
            if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_DIVIDER_CONTRAST,
            btnStrokePx
        ) {
            p.autoTurnSeconds = (p.autoTurnSeconds + 5).coerceIn(10, 120)
            autoIntervalVal.text = L10n.t("${p.autoTurnSeconds}초", "${p.autoTurnSeconds}s")
            if (p.autoTurnEnabled) resetAutoPageTurnTimer()
        }.apply { setPadding(dp(6), dp(2), dp(6), dp(2)) }
        autoIntervalRow.addView(autoIntervalLabel)
        autoIntervalRow.addView(autoMinusBtn)
        autoIntervalRow.addView(autoIntervalVal)
        autoIntervalRow.addView(autoPlusBtn)
        focusCard.addView(autoIntervalRow)
        focusCard.addView(thinDivider())

        addToggleRow(
            focusCard,
            L10n.t("첫 단어 강조 (Initial Word Bold)", "Initial Word Drop Cap"),
            L10n.t("챕터 첫 시작 단어를 크고 굵게 강조", "Enlarge and bold chapter initial word"),
            true,
            { p.dropCaps }
        ) {
            p.dropCaps = !p.dropCaps
            relayoutNow()
        }
        box.addView(focusCard)


        // 2. TTS 음성 낭독 보조
        box.addView(sectionHeader(L10n.t("🔊 TTS 음성 낭독", "🔊 TTS Read Aloud")))
        val ttsAssistCard = settingsCardContainer()

        val ttsPlayRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val ttsStartBtn = pillButton(
            if (tts.speaking) L10n.t("❚❚ TTS 낭독 일시정지", "❚❚ Pause TTS") else L10n.t("▶ TTS 낭독 시작 (플로팅 바)", "▶ Start TTS Read Aloud"),
            ReaderTheme.EINK_INK,
            if (isLcd) ReaderTheme.EINK_CARD_BG else Color.WHITE,
            if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_DIVIDER_CONTRAST,
            btnStrokePx
        ) {
            dlg.dismiss()
            speakToggle()
        }
        val ttsVoiceBtn = pillButton(
            L10n.t("🎙️ 음성/음높이 설정", "🎙️ Voice Studio"),
            ReaderTheme.EINK_INK,
            if (isLcd) ReaderTheme.EINK_CARD_BG else Color.WHITE,
            if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_DIVIDER_CONTRAST,
            btnStrokePx
        ) {
            dlg.dismiss()
            showTtsVoiceSettingsDialog()
        }
        ttsPlayRow.addView(ttsStartBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { rightMargin = dp(6) })
        ttsPlayRow.addView(ttsVoiceBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        ttsAssistCard.addView(ttsPlayRow)
        ttsAssistCard.addView(thinDivider())

        addToggleRow(
            ttsAssistCard,
            L10n.t("현재 챕터까지만 낭독", "Stop at End of Current Chapter"),
            L10n.t("현재 챕터 마지막 문장 낭독 후 자동으로 정지합니다 (기본: 책 전체 낭독)", "Stop automatically at the end of the chapter (Default: whole book)"),
            true,
            { p.ttsCurrentChapterOnly }
        ) {
            p.ttsCurrentChapterOnly = !p.ttsCurrentChapterOnly
            toast(if (p.ttsCurrentChapterOnly) {
                L10n.t("현재 챕터까지만 낭독하도록 설정되었습니다.", "Set to read current chapter only.")
            } else {
                L10n.t("책 끝까지 계속 낭독하도록 설정되었습니다.", "Set to continue reading chapters.")
            })
        }
        box.addView(ttsAssistCard)

        box.addView(sectionHeader(L10n.t("학습 및 독서 통계 도구", "Learning & Reading Stats Tools")))
        val extraCard = settingsCardContainer()

        // 1. 하이라이트 플래시카드 복습 (배경 박스 내부 배치)
        val studyBtn = pillButton(
            L10n.t("🎴 저장된 하이라이트 플래시카드 복습 열기", "🎴 Review Highlights with Flashcards"),
            ReaderTheme.EINK_INK,
            if (isLcd) ReaderTheme.EINK_CARD_BG else Color.WHITE,
            if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_DIVIDER_CONTRAST,
            btnStrokePx
        ) {
            dlg.dismiss()
            showFlashcardsDialog(onBack = { showAdvancedFeaturesMenu(onBack) })
        }
        extraCard.addView(studyBtn, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(4)
        })
        extraCard.addView(thinDivider())

        // 3. 독서 통계 대시보드 (배경 박스 내부 배치)
        val statsBtn = pillButton(
            L10n.t("📊 독서 통계 대시보드 (주간/월간/연간 트렌드)", "📊 Reading Stats Dashboard (Trends)"),
            ReaderTheme.EINK_INK,
            if (isLcd) ReaderTheme.EINK_CARD_BG else Color.WHITE,
            if (isLcd) ReaderTheme.EINK_BORDER else ReaderTheme.EINK_DIVIDER_CONTRAST,
            btnStrokePx
        ) {
            dlg.dismiss()
            StatsDashboardDialog.show(this, app, !isLcd, onBack = { showAdvancedFeaturesMenu(onBack) })
        }
        extraCard.addView(statsBtn, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(4)
        })

        box.addView(extraCard)

        dlg = AlertDialog.Builder(this)
            .setTitle(L10n.t("⚡ 독서 보조 도구 설정", "⚡ Reading Tools Settings"))
            .setView(scroll)
            .create()
        dlg.showWithOptimalWidth(this, enforceBalancedMargins = true, onBack = onBack)
    }

    private fun startPomodoroTimer() {
        pomodoroSeconds = 25 * 60
        view.pomodoroText = "⏱ 25m"
        handler.removeCallbacks(pomodoroRunnable)
        handler.postDelayed(pomodoroRunnable, 60_000L)
        toast("⏱ 25분 포모도로 집중 타이머 시작")
    }

    private fun stopPomodoroTimer() {
        handler.removeCallbacks(pomodoroRunnable)
        view.pomodoroText = ""
        toast("포모도로 타이머 종료")
    }

    private val pomodoroRunnable: Runnable = object : Runnable {
        override fun run() {
            pomodoroSeconds -= 60
            if (pomodoroSeconds <= 0) {
                pomodoroSeconds = 25 * 60
                toast("🔔 포모도로 독서 1세션 완료! 5분 휴식을 권장합니다.")
            }
            view.pomodoroText = "⏱ " + (pomodoroSeconds / 60) + "m"
            handler.postDelayed(this, 60_000L)
        }
    }

    private fun showFlashcardsDialog(onBack: (() -> Unit)? = null) {
        val items = highlights.filter { it.kind == 0 }
        if (items.isEmpty()) {
            toast(L10n.t("복습할 하이라이트가 없습니다.", "No highlights to review."))
            return
        }
        var idx = 0
        fun renderCard(qTv: TextView, nTv: TextView, cTv: TextView) {
            val h = items[idx]
            qTv.text = "“" + h.quote + "”"
            nTv.text = if (h.note.isNotBlank()) L10n.t("메모: ", "Note: ") + h.note else L10n.t("등록된 메모 없음", "No note")
            cTv.text = "${idx + 1} / ${items.size}  •  ${h.chapterTitle}"
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        val countTv = TextView(this).apply { gravity = Gravity.RIGHT; setPtSize(7.5f); setTextColor(Color.GRAY) }
        val quoteTv = TextView(this).apply {
            setPtSize(9f)
            typeface = Typeface.SERIF
            setPadding(0, dp(8), 0, dp(8))
            gravity = Gravity.CENTER_VERTICAL
        }
        val noteTv = TextView(this).apply { setPtSize(8.5f); setTextColor(ReaderTheme.ACCENT_PRIMARY_BLUE); setPadding(0, 0, 0, dp(10)) }
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        box.addView(countTv)
        box.addView(quoteTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        box.addView(noteTv)
        box.addView(btnRow)

        val dm = resources.displayMetrics
        val isLandscape = dm.widthPixels > dm.heightPixels
        val cardH = if (isLandscape) (dm.heightPixels * 0.78f).toInt().coerceAtMost(dp(380))
                    else (dm.heightPixels * 0.55f).toInt().coerceIn(dp(280), dp(420))

        val dlg = AlertDialog.Builder(this).setTitle(L10n.t("🎴 하이라이트 플래시카드", "🎴 Highlight Flashcards")).setView(box).create()
        val prevB = button(L10n.t("◀ 이전", "◀ Previous")) { if (idx > 0) { idx--; renderCard(quoteTv, noteTv, countTv) } }
        val nextB = button(L10n.t("다음 ▶", "Next ▶")) { if (idx < items.size - 1) { idx++; renderCard(quoteTv, noteTv, countTv) } }
        btnRow.addView(prevB, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(View(this), LinearLayout.LayoutParams(dp(12), 1))
        btnRow.addView(nextB, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        dlg.showWithOptimalWidth(this, customHeight = cardH, onBack = onBack)
        renderCard(quoteTv, noteTv, countTv)
    }

    private fun pushHistoryAndJump(target: BookLocation) {
        navHistory.push(engine.currentLocation())
        scope.launch {
            showResult(engine.goTo(target), 0)
            showJumpBackBar(navHistory.pop() ?: return@launch)
        }
    }

    private fun showJumpBackBar(returnLoc: BookLocation) {
        jumpSnackbar?.let { rootFrame.removeView(it) }
        val btn = pillButton("↩ 이전 위치로 복귀 (${(returnLoc.progress * 100).toInt()}%)", Color.WHITE, 0xEE111111.toInt(), Color.WHITE) {
            scope.launch {
                showResult(engine.goTo(returnLoc), 0)
                jumpSnackbar?.let { rootFrame.removeView(it) }
                jumpSnackbar = null
            }
        }
        jumpSnackbar = btn
        val params = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(42)
        }
        rootFrame.addView(btn, params)
        handler.postDelayed({
            if (jumpSnackbar === btn) {
                try { rootFrame.removeView(btn) } catch (_: Throwable) {}
                jumpSnackbar = null
            }
        }, 6000L)
    }

    override fun onDestroy() {
        opened = false
        if (noisyReceiverRegistered) {
            try { unregisterReceiver(noisyAudioReceiver) } catch (_: Throwable) {}
            noisyReceiverRegistered = false
        }
        ttsSleepTimer?.cancel()
        ttsSleepTimer = null
        mediaSessionHelper?.release()
        mediaSessionHelper = null
        applyTtsKeepScreenOn(false)
        stopAutoPageTurn()
        handler.removeCallbacksAndMessages(null)
        if (::app.isInitialized) app.flushReadingStatsImmediate()
        if (::tts.isInitialized) tts.shutdown()
        scope.cancel()
        if (::view.isInitialized) view.clearPage()
        engine.setListener(null)
        engine.close()
        super.onDestroy()
    }
}
