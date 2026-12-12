package com.example.iptvbox

import android.app.ActivityManager
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.WindowManager
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import javax.net.ssl.SSLException
import kotlin.math.min

class Ch(val name: String, val group: String?, val url: String)

class Src(val name: String, val url: String)

class Entry(val label: String, val kind: Int, val idx: Int = -1, val group: String? = null, val ch: Ch? = null)

class MainActivity : AppCompatActivity() {

    companion object {
        // Link file txt trên Google Drive. Mỗi dòng trong file là link của MỘT NGUỒN (một danh sách nhiều kênh,
        // thường là file m3u rút gọn qua bit.ly, gg.gg...). Bấm vào nguồn thì app mới tải danh sách kênh của nó.
        // Muốn đổi link mà không build lại: tạo file source.txt trong Android/data/com.example.iptvbox/files/
        // và ghi link mới vào dòng đầu tiên.
        const val LIST_URL = "https://drive.google.com/file/d/16lo5B7kaqmre5z4kh-sfWVRoi-r0xlmj/view?usp=sharing"
        const val UA = "Mozilla/5.0 (Linux; Android 6.0.1) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/100.0.0.0 Safari/537.36"
        const val KIND_UP = 0
        const val KIND_SRC = 1
        const val KIND_GROUP = 2
        const val KIND_CH = 3
        const val KIND_REFRESH = 4
        const val KIND_INFO = 5
        val FF_MIMES = setOf(
            MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC,
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_TRUEHD,
            MimeTypes.AUDIO_MPEG_L2
        )
        const val OSD_MS = 6000L
        const val MAX_RETRY = 5
        const val MAX_BYTES = 12_000_000
        const val DIRECT_STREAM = "#EXT-X-TARGETDURATION:direct"   // dấu hiệu nội bộ: link là luồng phát
    }

    private val aspectNames = arrayOf("Tỉ lệ gốc", "Full cả 2 lề", "Kéo giãn lề ngang", "Kéo giãn lề dọc")

    // Chất lượng video: Tự động (ExoPlayer chọn theo băng thông, như trước) hoặc ép một mức (bỏ giới hạn theo kích thước màn hình).
    // Chọn tay: lấy luồng cao nhất không vượt mức đã chọn; không có luồng nào thấp hơn thì lấy luồng thấp nhất.
    // Chỉ có tác dụng với link có nhiều luồng chất lượng (HLS master playlist); link chỉ có 1 luồng thì không có gì để chọn.
    private val qualities = arrayOf("auto", "best", "1080", "720", "480", "360")
    private val qualityNames = arrayOf("Tự động", "Cao nhất", "1080p", "720p", "480p", "360p")

    private lateinit var prefs: SharedPreferences
    private lateinit var root: FrameLayout
    private lateinit var leftPanel: LinearLayout
    private lateinit var rightPanel: View
    private lateinit var divider: View
    private lateinit var videoHost: FrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var placeholder: View
    private lateinit var controls: LinearLayout
    private lateinit var titleV: TextView
    private lateinit var artistV: TextView
    private lateinit var statusV: TextView
    private lateinit var aspectLabel: TextView
    private lateinit var audioLabel: TextView
    private lateinit var btnAudio: ImageButton
    private lateinit var btnQuality: ImageButton
    private lateinit var qualityLabel: TextView
    private lateinit var pathV: TextView
    private lateinit var hud: TextView
    private lateinit var btnPlay: ImageButton
    private lateinit var rv: RecyclerView
    private lateinit var player: ExoPlayer

    private val adapter = Adapter()
    // Một nhóm luồng dùng chung (thay vì tạo Thread mới mỗi lần) và bắt lỗi để không làm app đóng đột ngột
    private val io = Executors.newCachedThreadPool()
    private val sslReady = CountDownLatch(1)      // bộ chứng chỉ cho Android cũ đã nạp xong chưa
    private fun awaitSsl() {
        try { sslReady.await(8, TimeUnit.SECONDS) } catch (e: InterruptedException) {}
    }
    private fun bg(task: () -> Unit) {
        try {
            io.execute { try { task() } catch (e: Throwable) { dlog("bg: " + e) } }
        } catch (e: Exception) {
        }
    }
    private val ui = Handler(Looper.getMainLooper())

    // ---- Dữ liệu: danh sách nguồn -> kênh của từng nguồn ----
    private var srcs: List<Src> = emptyList()
    private val chanMap = ConcurrentHashMap<String, List<Ch>>()     // link nguồn -> các kênh đã tải
    private val textHash = ConcurrentHashMap<String, Int>()         // link nguồn -> mã băm nội dung đã lưu (để biết có thay đổi không)
    private val fetchedThisRun = HashSet<String>()        // nguồn đã cập nhật từ mạng trong lần chạy này
    private var viewSrc = -1                              // -1 = màn hình danh sách nguồn
    private var viewGroup: String? = null
    private var srcMsg = ""                               // thông báo của nguồn đang mở (đang tải / lỗi)
    private var listMsg = ""                              // thông báo của danh sách nguồn
    private val webTried = HashSet<String>()              // nguồn đã thử mở bằng trình duyệt ẩn trong lần chạy này
    private var web: WebView? = null
    private var webToken = 0
    private val errTL = ThreadLocal<String>()
    private val headTL = ThreadLocal<String>()
    private var lastErr: String
        get() = errTL.get() ?: ""
        set(v) { errTL.set(v) }
    private var lastHead: String
        get() = headTL.get() ?: ""
        set(v) { headTL.set(v) }
    @Volatile private var streamUa = UA                 // User-Agent dùng khi phát kênh hiện tại

    // ---- Phát ----
    private var playSrc = -1
    private var playIdx = -1
    private var playUrl: String? = null
    private var playSrcUrl: String? = null
    private var active = false                // đang xem (hoặc đang kết nối) một kênh; false = đã dừng
    private var ready = false
    private var resumeOnStart = false
    private var aspectMode = 0
    private var passthrough = false
    private var fullscreen = false
    private var osdVisible = false
    private var ffmpegOn = false
    private var vw = 0f
    private var vh = 0f
    private var quality = "auto"
    private var curW = 0                      // độ phân giải video đang phát (hiện ở nhãn chất lượng)
    private var curH = 0
    private var retryCount = 0
    private var playErr = ""      // lỗi phát gần nhất (hiện lên màn hình để biết vì sao không lên hình)
    private var trackNote = ""    // ghi chú khi máy không giải mã được video/âm thanh của kênh
    private var playToken = 0
    private var numBuf = ""
    private var isTv = false
    private lateinit var content: LinearLayout
    private lateinit var gestures: GestureDetector
    private var touchOnControls = false

    private val hideHudR = Runnable { hud.visibility = View.GONE }
    private val hideOsdR = Runnable { hideOsd() }
    private val retryR = Runnable { if (playIdx >= 0) playChannel(playSrc, playIdx, true) }
    private val numCommitR = Runnable {
        val n = numBuf.toIntOrNull()
        numBuf = ""
        if (n != null) {
            val si = if (playSrc >= 0) playSrc else viewSrc
            if (n in 1..chans(si).size) playChannel(si, n - 1) else showHud("Không có kênh $n")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Nạp chứng chỉ (chỉ Android 7.1 trở xuống) ở luồng nền để mở app nhanh; các lệnh gọi mạng sẽ chờ nó xong
        val app = applicationContext
        bg {
            try {
                SslFix.install(app)
                if (SslFix.info.isNotEmpty()) dlog(SslFix.info + " | " + devInfo())
            } finally { sslReady.countDown() }
        }
        isTv = packageManager.hasSystemFeature("android.software.leanback") ||
            packageManager.hasSystemFeature("android.hardware.type.television")
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("iptvbox", MODE_PRIVATE)
        root = findViewById(R.id.root)
        content = findViewById(R.id.content)
        leftPanel = findViewById(R.id.leftPanel)
        rightPanel = findViewById(R.id.rightPanel)
        divider = findViewById(R.id.divider)
        videoHost = findViewById(R.id.videoHost)
        surface = findViewById(R.id.surface)
        placeholder = findViewById(R.id.placeholder)
        controls = findViewById(R.id.controls)
        titleV = findViewById(R.id.title)
        artistV = findViewById(R.id.artist)
        statusV = findViewById(R.id.status)
        aspectLabel = findViewById(R.id.aspectLabel)
        audioLabel = findViewById(R.id.audioLabel)
        btnAudio = findViewById(R.id.btnAudio)
        btnQuality = findViewById(R.id.btnQuality)
        qualityLabel = findViewById(R.id.qualityLabel)
        pathV = findViewById(R.id.path)
        hud = findViewById(R.id.hud)
        btnPlay = findViewById(R.id.btnPlay)
        rv = findViewById(R.id.rv)

        aspectMode = prefs.getInt("aspect", 0)
        passthrough = prefs.getBoolean("audio_passthrough", false)
        quality = prefs.getString("quality", "auto") ?: "auto"
        if (quality !in qualities) quality = "auto"

        // Lần trước bộ giải mã FFmpeg làm app đóng đột ngột thì tắt nó đi (âm thầm)
        val cp = getSharedPreferences("crash", MODE_PRIVATE)
        if (cp.getBoolean("ffmpeg", false)) {
            cp.edit().clear().commit()
            prefs.edit().putBoolean("ffmpeg_blocked", true).commit()
        }

        buildPlayer(false)

        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter
        rv.setHasFixedSize(true)
        (rv.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        applyLayoutMode()
        videoHost.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyAspect() }

        // Nút Back / cử chỉ quay lại (hoạt động cả trên Android 13+)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    fullscreen -> exitFullscreen()
                    viewGroup != null || viewSrc >= 0 -> goUp()
                    else -> finish()
                }
            }
        })

        // Cảm ứng khi xem toàn màn hình: chạm = hiện/ẩn bảng điều khiển, vuốt lên/xuống = đổi kênh
        gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (osdVisible) hideOsd() else showOsd(false)
                return true
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null) return false
                val dy = e2.y - e1.y
                val dx = e2.x - e1.x
                if (Math.abs(dy) > Math.abs(dx) * 1.5f && Math.abs(dy) > dp(80)) {
                    step(if (dy < 0) 1 else -1)
                    return true
                }
                return false
            }
        })
        videoHost.setOnClickListener { if (playIdx >= 0) enterFullscreen() }

        btnPlay.setOnClickListener { togglePlay(); if (fullscreen) scheduleOsdHide() }
        findViewById<ImageButton>(R.id.btnNext).setOnClickListener { step(1); if (fullscreen) scheduleOsdHide() }
        findViewById<ImageButton>(R.id.btnPrev).setOnClickListener { step(-1); if (fullscreen) scheduleOsdHide() }
        findViewById<ImageButton>(R.id.btnAspect).setOnClickListener {
            aspectMode = (aspectMode + 1) % aspectNames.size
            prefs.edit().putInt("aspect", aspectMode).apply()
            updateAspectUi()
            applyAspect()
            showHud(aspectNames[aspectMode])
            if (fullscreen) scheduleOsdHide()
        }
        btnAudio.setOnClickListener {
            passthrough = !passthrough
            prefs.edit().putBoolean("audio_passthrough", passthrough).apply()
            updateAudioUi()
            reloadCurrent()
            showHud(if (passthrough) "Âm thanh: Truyền thẳng" else "Âm thanh: Giải mã")
            if (fullscreen) scheduleOsdHide()
        }
        // Đổi chất lượng ngay khi đang phát (không phải kết nối lại kênh). Lựa chọn được nhớ cho mọi kênh, mọi lần mở app.
        btnQuality.setOnClickListener {
            quality = qualities[(qualities.indexOf(quality) + 1) % qualities.size]
            prefs.edit().putString("quality", quality).apply()
            applyQualityParams()
            applyQualityOverride(player.currentTracks, true)
            updateQualityUi()
            showHud("Chất lượng: " + qualityNames[qualities.indexOf(quality)])
            if (fullscreen) scheduleOsdHide()
        }
        updateAspectUi()
        updateAudioUi()
        updateQualityUi()
        statusV.text = "Chọn nguồn / kênh ở danh sách"

        // Hiện ngay danh sách nguồn đã lưu lần trước (nếu có), rồi cập nhật từ mạng ở nền
        val cached = readFile(mainCacheFile())
        if (cached != null) {
            srcs = parseSources(cached)
            listMsg = ""
            render(true)
        } else {
            listMsg = "Đang tải danh sách nguồn..."
            render(true)
        }
        refreshList(cached, false)
    }

    // ---------- Vòng đời ----------

    override fun onStart() {
        super.onStart()
        if (resumeOnStart && playIdx >= 0) {
            resumeOnStart = false
            playChannel(playSrc, playIdx, true)
        }
    }

    override fun onStop() {
        // Không phát nền: thoát ra ngoài thì ngắt luồng, quay lại sẽ tự kết nối lại
        resumeOnStart = playIdx >= 0 && active
        if (playIdx >= 0) stopStream("Đã dừng")
        getSharedPreferences("crash", MODE_PRIVATE).edit().remove("ffmpeg").apply()
        super.onStop()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        cancelWeb()
        ++playToken
        player.release()
        io.shutdown()
        super.onDestroy()
    }

    // ---------- Bộ phát ----------

    // Mặc định dùng bộ giải mã của máy. FFmpeg chỉ bật khi kênh có âm thanh mà máy không giải mã được.
    private fun buildPlayer(withFfmpeg: Boolean) {
        val base = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setEnableDecoderFallback(true)
        val rf: RenderersFactory = if (!withFfmpeg) base else RenderersFactory { handler, videoL, audioL, textOut, metaOut ->
            val list = base.createRenderers(handler, videoL, audioL, textOut, metaOut).toMutableList()
            val ff = FfmpegAudioRenderer(handler, audioL, DefaultAudioSink.Builder(this).build())
            val idx = list.indexOfFirst { it.trackType == C.TRACK_TYPE_AUDIO }
            list.add(if (idx >= 0) idx else list.size, ff)
            list.toTypedArray()
        }
        val http = DataSource.Factory {
            DefaultHttpDataSource.Factory()
                .setUserAgent(streamUa)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(15000)
                .createDataSource()
        }
        // Máy ít RAM (box cũ): đệm ít hơn để đỡ giật, đỡ bị hệ thống đóng app
        val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val lowRam = am.isLowRamDevice || am.memoryClass <= 64
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(if (lowRam) 8000 else 15000, if (lowRam) 15000 else 30000, 1500, 3000)
            .build()
        player = ExoPlayer.Builder(this, rf)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .setLoadControl(load)
            .build()
        ffmpegOn = withFfmpeg
        // Nhường/lấy tiêu điểm âm thanh đúng cách (có cuộc gọi, app nhạc khác...) và tự dừng khi rút tai nghe
        player.setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        player.setHandleAudioBecomingNoisy(true)
        player.setVideoSurfaceView(surface)
        player.addListener(playerListener)
        applyQualityParams()   // bộ phát được dựng lại nhiều lần (đổi âm thanh, FFmpeg...): luôn áp lại chất lượng đã chọn
    }

    // Đặt lại tham số chọn luồng video theo chế độ chất lượng (xóa lựa chọn luồng cũ)
    private fun applyQualityParams() {
        try {
            val b = player.trackSelectionParameters.buildUpon()
            b.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            b.setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
            if (quality == "auto") b.setViewportSizeToPhysicalDisplaySize(this, true)   // như mặc định cũ
            else b.setViewportSize(Int.MAX_VALUE, Int.MAX_VALUE, true)                  // chọn tay: bỏ giới hạn theo màn hình
            player.trackSelectionParameters = b.build()
        } catch (e: Throwable) {}
    }

    // Chế độ chọn tay: ép dùng đúng một luồng video (cao nhất không vượt mức chọn). Gọi lại nhiều lần vẫn an toàn.
    private fun applyQualityOverride(tracks: Tracks, force: Boolean) {
        if (quality == "auto") return
        try {
            val target = if (quality == "best") Int.MAX_VALUE else quality.toInt()
            for (g in tracks.groups) {
                if (g.type != C.TRACK_TYPE_VIDEO || g.length < 2) continue
                var anySupported = false
                for (i in 0 until g.length) if (g.isTrackSupported(i)) anySupported = true
                var best = -1
                var bestKey = -1
                var lowest = -1
                var lowKey = Int.MAX_VALUE
                for (i in 0 until g.length) {
                    if (anySupported && !g.isTrackSupported(i)) continue
                    val f = g.getTrackFormat(i)
                    // Link không ghi độ phân giải thì ước lượng theo băng thông
                    val key = if (f.height > 0) f.height else if (f.bitrate > 0) f.bitrate / 3500 else 0
                    if (key < lowKey) { lowKey = key; lowest = i }
                    if (key <= target && (best < 0 || key > bestKey ||
                            (key == bestKey && f.bitrate > g.getTrackFormat(best).bitrate))) {
                        best = i
                        bestKey = key
                    }
                }
                val chosen = if (best >= 0) best else lowest
                if (chosen < 0) return
                if (!force && g.isTrackSelected(chosen)) {
                    var n = 0
                    for (i in 0 until g.length) if (g.isTrackSelected(i)) n++
                    if (n == 1) return   // đã đúng luồng này rồi, không đặt lại (tránh lặp vô hạn)
                }
                val b = player.trackSelectionParameters.buildUpon()
                b.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                b.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, chosen))
                player.trackSelectionParameters = b.build()
                return
            }
        } catch (e: Throwable) {}
    }

    private fun updateQualityUi() {
        val n = qualityNames[qualities.indexOf(quality).coerceAtLeast(0)]
        qualityLabel.text = "Chất lượng: " + n + (if (curW > 0 && curH > 0) "  (đang phát ${curW}x$curH)" else "")
        btnQuality.setColorFilter(if (quality == "auto") Color.WHITE else 0xFF80DEEA.toInt())
    }

    private fun reloadWithFfmpeg() {
        if (ffmpegOn || playIdx < 0 || prefs.getBoolean("ffmpeg_blocked", false)) return
        // Android 4.4: thư viện FFmpeg (dựng cho Android 5+) không nạp được thì bỏ qua, không dựng lại bộ phát
        if (Build.VERSION.SDK_INT < 21 || !FfmpegLibrary.isAvailable()) return
        getSharedPreferences("crash", MODE_PRIVATE).edit().putBoolean("ffmpeg", true).commit()
        player.release()
        ready = false
        buildPlayer(true)
        playChannel(playSrc, playIdx, true)
    }

    // Đổi chế độ âm thanh: dựng lại bộ phát và nối lại kênh đang xem
    private fun reloadCurrent() {
        val was = playIdx >= 0 && active
        ++playToken
        player.release()
        ready = false
        buildPlayer(false)
        getSharedPreferences("crash", MODE_PRIVATE).edit().remove("ffmpeg").commit()
        if (was) playChannel(playSrc, playIdx, true) else updatePlayIcon()
    }

    private fun updateAudioUi() {
        audioLabel.text = if (passthrough) "Âm thanh: Truyền thẳng (loa thùng, ampli)" else "Âm thanh: Giải mã (hợp với TV)"
        btnAudio.setColorFilter(if (passthrough) 0xFF80DEEA.toInt() else Color.WHITE)
    }

    private fun devInfo() = Build.MANUFACTURER + " " + Build.MODEL + " | Android " + Build.VERSION.RELEASE +
        " (API " + Build.VERSION.SDK_INT + ") | " + Build.CPU_ABI + "/" + Build.CPU_ABI2 +
        " | ffmpeg=" + (if (Build.VERSION.SDK_INT >= 21) FfmpegLibrary.isAvailable() else "n/a")

    private fun mimeOf(tracks: Tracks, type: Int): String {
        for (g in tracks.groups) if (g.type == type && g.length > 0) return g.getTrackFormat(0).sampleMimeType ?: "?"
        return "?"
    }

    // Kênh có video/âm thanh mà máy không giải mã được: báo rõ thay vì im lặng (màn hình đen / mất tiếng)
    private fun noteUnsupported(tracks: Tracks) {
        val parts = ArrayList<String>()
        if (tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO))
            parts.add("máy không giải mã được VIDEO " + mimeOf(tracks, C.TRACK_TYPE_VIDEO))
        if (tracks.containsType(C.TRACK_TYPE_AUDIO) && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO))
            parts.add("máy không giải mã được ÂM THANH " + mimeOf(tracks, C.TRACK_TYPE_AUDIO))
        trackNote = parts.joinToString("; ")
        if (trackNote.isNotEmpty()) {
            dlog("codec khong ho tro: " + playUrl + " | " + trackNote + " | " + devInfo())
            if (ready) statusV.text = "Trực tiếp - $trackNote"
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    ready = true
                    retryCount = 0
                    playErr = ""
                    statusV.text = "Trực tiếp" + (if (trackNote.isNotEmpty()) " - $trackNote" else "")
                }
                Player.STATE_BUFFERING -> statusV.text = if (ready) "Đang tải..." else "Đang kết nối..."
                Player.STATE_ENDED -> scheduleRetry()
                else -> {}
            }
            updatePlayIcon()
        }

        override fun onTracksChanged(tracks: Tracks) {
            applyQualityOverride(tracks, false)
            noteUnsupported(tracks)
            var needFf = false
            for (g in tracks.groups) {
                if (g.type != C.TRACK_TYPE_AUDIO) continue
                for (i in 0 until g.length) {
                    val m = g.getTrackFormat(i).sampleMimeType
                    if (g.isTrackSelected(i) && m != null && m in FF_MIMES) needFf = true
                }
            }
            val unsupported = tracks.containsType(C.TRACK_TYPE_AUDIO) && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO)
            // Chuyển sang bộ giải mã bổ sung một cách âm thầm
            if (((needFf && !passthrough) || unsupported) && !ffmpegOn && !prefs.getBoolean("ffmpeg_blocked", false)) {
                ui.post { reloadWithFfmpeg() }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePlayIcon()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // Bị app khác chiếm âm thanh / rút tai nghe: coi như người xem bấm dừng để giao diện không hiện sai trạng thái
            if (!playWhenReady && active && (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)) {
                stopStream("Đã dừng")
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            vw = videoSize.width * videoSize.pixelWidthHeightRatio
            vh = videoSize.height.toFloat()
            curW = videoSize.width
            curH = videoSize.height
            updateQualityUi()
            applyAspect()
        }

        override fun onPlayerError(error: PlaybackException) {
            ready = false
            val cause = error.cause?.message ?: error.message ?: ""
            playErr = error.errorCodeName.removePrefix("ERROR_CODE_") + (if (cause.isNotEmpty()) ": " + cause.take(70) else "")
            dlog("loi phat: " + playUrl + " | " + playErr + " | " + devInfo())
            scheduleRetry()
        }
    }

    // ---------- Phím điều khiển ----------

    private fun enterDigit(d: Int) {
        if (numBuf.length >= 4) numBuf = ""
        numBuf += d
        showHud("Kênh: $numBuf", 2000L)
        ui.removeCallbacks(numCommitR)
        ui.postDelayed(numCommitR, 1500L)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        if (fullscreen && e.action == KeyEvent.ACTION_DOWN) {
            val digit = when (code) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> code - KeyEvent.KEYCODE_0
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> code - KeyEvent.KEYCODE_NUMPAD_0
                else -> -1
            }
            if (digit >= 0) {
                if (e.repeatCount == 0) enterDigit(digit)
                return true
            }
        }
        if (fullscreen && !osdVisible) {
            val mine = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
                code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT ||
                code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
            if (!mine) return super.dispatchKeyEvent(e)
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> step(1)       // lên = kênh kế tiếp
                    KeyEvent.KEYCODE_DPAD_DOWN -> step(-1)    // xuống = kênh trước
                    else -> showOsd()                         // OK / trái / phải = hiện bảng điều khiển
                }
            }
            return true
        }
        if (fullscreen && osdVisible && e.action == KeyEvent.ACTION_DOWN) scheduleOsdHide()
        return super.dispatchKeyEvent(e)
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY -> togglePlay()
            KeyEvent.KEYCODE_MEDIA_PAUSE -> if (active) togglePlay()
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> step(1)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> step(-1)
            else -> return super.onKeyDown(code, e)
        }
        return true
    }

    // ---------- Toàn màn hình ----------

    private fun portrait() = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun enterFullscreen() {
        if (fullscreen) return
        fullscreen = true
        osdVisible = false
        rightPanel.visibility = View.GONE
        divider.visibility = View.GONE
        leftPanel.setPadding(0, 0, 0, 0)
        leftPanel.removeView(controls)
        controls.setBackgroundColor(0xCC000000.toInt())
        controls.setPadding(dp(48), dp(8), dp(48), dp(12))
        controls.visibility = View.GONE
        root.addView(controls, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        videoHost.isClickable = false
        videoHost.isFocusable = false
        currentFocus?.clearFocus()
        if (!isTv) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE   // điện thoại: tự xoay ngang
        applyImmersive(true)
        applyLayoutMode()
    }

    private fun exitFullscreen() {
        if (!fullscreen) return
        hideOsd()
        fullscreen = false
        root.removeView(controls)
        controls.setBackgroundColor(Color.TRANSPARENT)
        controls.setPadding(0, 0, 0, 0)
        controls.visibility = View.VISIBLE
        leftPanel.addView(controls, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        leftPanel.setPadding(dp(24), dp(24), dp(24), dp(24))
        rightPanel.visibility = View.VISIBLE
        divider.visibility = View.VISIBLE
        videoHost.isClickable = true
        videoHost.isFocusable = true
        applyImmersive(false)
        if (!isTv) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER              // trả lại theo cài đặt xoay của máy
        applyLayoutMode()
        // Kênh vẫn phát tiếp ở khung nhỏ. Đưa danh sách về đúng nguồn/nhóm của kênh đang xem, tiêu điểm vào kênh đó.
        if (playIdx >= 0 && playSrc in srcs.indices) {
            viewSrc = playSrc
            viewGroup = chans(playSrc).getOrNull(playIdx)?.group
        }
        render(true)
    }

    private fun showOsd(focus: Boolean = true) {
        if (!fullscreen) return
        osdVisible = true
        controls.visibility = View.VISIBLE
        if (focus) btnPlay.requestFocus()
        scheduleOsdHide()
    }

    // Ẩn/hiện thanh trạng thái + thanh điều hướng, và cho video tràn cả vùng tai thỏ khi xem toàn màn hình
    private fun applyImmersive(on: Boolean) {
        try {
            val c = WindowCompat.getInsetsController(window, window.decorView)
            if (on) {
                c?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c?.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                c?.show(WindowInsetsCompat.Type.systemBars())
            }
            if (Build.VERSION.SDK_INT >= 28) {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode = if (on) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                window.attributes = lp
            }
        } catch (e: Throwable) {
        }
    }

    // Màn hình dọc (điện thoại): video ở trên, danh sách ở dưới. Màn hình ngang / TV: hai cột như cũ.
    private fun applyLayoutMode() {
        val port = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val vertical = port && !fullscreen
        content.orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        val mp = ViewGroup.LayoutParams.MATCH_PARENT
        val lpL = leftPanel.layoutParams as LinearLayout.LayoutParams
        val lpR = rightPanel.layoutParams as LinearLayout.LayoutParams
        val lpD = divider.layoutParams as LinearLayout.LayoutParams
        val lpV = videoHost.layoutParams as LinearLayout.LayoutParams
        if (vertical) {
            lpL.width = mp; lpL.height = ViewGroup.LayoutParams.WRAP_CONTENT; lpL.weight = 0f
            lpR.width = mp; lpR.height = 0; lpR.weight = 1f
            lpD.width = mp; lpD.height = dp(1)
            lpV.width = mp; lpV.height = resources.displayMetrics.widthPixels * 9 / 16; lpV.weight = 0f
            leftPanel.setPadding(0, 0, 0, dp(8))
        } else {
            lpL.width = 0; lpL.height = mp; lpL.weight = 1f
            lpR.width = 0; lpR.height = mp; lpR.weight = 1f
            lpD.width = dp(1); lpD.height = mp
            lpV.width = mp; lpV.height = 0; lpV.weight = 1f
            val pad = if (fullscreen) 0 else dp(24)
            leftPanel.setPadding(pad, pad, pad, pad)
        }
        if (!fullscreen) controls.setPadding(if (vertical) dp(12) else 0, 0, if (vertical) dp(12) else 0, 0)
        // Màn hình dọc hẹp: ẩn 3 dòng chữ mô tả (đã có thông báo nhanh khi bấm nút)
        val labelVis = if (vertical) View.GONE else View.VISIBLE
        aspectLabel.visibility = labelVis
        audioLabel.visibility = labelVis
        qualityLabel.visibility = labelVis
        leftPanel.layoutParams = lpL
        rightPanel.layoutParams = lpR
        divider.layoutParams = lpD
        videoHost.layoutParams = lpV
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayoutMode()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && fullscreen) applyImmersive(true)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!fullscreen) return super.dispatchTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            val r = android.graphics.Rect()
            touchOnControls = osdVisible && controls.getGlobalVisibleRect(r) && r.contains(ev.rawX.toInt(), ev.rawY.toInt())
            if (touchOnControls) scheduleOsdHide()
        }
        if (touchOnControls) return super.dispatchTouchEvent(ev)     // chạm vào nút của bảng điều khiển
        gestures.onTouchEvent(ev)
        return true
    }

    private fun hideOsd() {
        osdVisible = false
        ui.removeCallbacks(hideOsdR)
        controls.visibility = View.GONE
    }

    private fun scheduleOsdHide() {
        ui.removeCallbacks(hideOsdR)
        ui.postDelayed(hideOsdR, OSD_MS)
    }

    private fun showHud(text: String, ms: Long = 1500L) {
        hud.text = text
        hud.visibility = View.VISIBLE
        ui.removeCallbacks(hideHudR)
        ui.postDelayed(hideHudR, ms)
    }

    // ---------- Tỉ lệ hiển thị ----------

    private fun applyAspect() {
        val w = videoHost.width
        val h = videoHost.height
        if (w <= 0 || h <= 0) return
        var tw = w
        var th = h
        if (vw > 0f && vh > 0f) {
            val s = min(w / vw, h / vh)
            val w0 = (vw * s).toInt()
            val h0 = (vh * s).toInt()
            when (aspectMode) {
                0 -> { tw = w0; th = h0 }
                1 -> { tw = w; th = h }
                2 -> { tw = w; th = h0 }
                else -> { tw = w0; th = h }
            }
        }
        val lp = surface.layoutParams as FrameLayout.LayoutParams
        if (lp.width != tw || lp.height != th) {
            lp.width = tw
            lp.height = th
            lp.gravity = Gravity.CENTER
            surface.layoutParams = lp
        }
    }

    private fun updateAspectUi() {
        aspectLabel.text = "Tỉ lệ hiển thị: " + aspectNames[aspectMode]
    }

    // ---------- Mạng: tải văn bản (đi theo chuyển hướng của link rút gọn) ----------

    private fun readFile(f: File): String? = try {
        if (f.isFile) f.readText(Charsets.UTF_8) else null
    } catch (e: Exception) { null }

    private fun writeFile(f: File, s: String) {
        try { f.writeText(s, Charsets.UTF_8) } catch (e: Exception) {}
    }

    private fun mainCacheFile() = File(filesDir, "sources.txt")

    private fun srcCacheFile(url: String) = File(filesDir, "src_" + Integer.toHexString(url.hashCode()) + ".txt")

    private fun isHtml(t: String): Boolean {
        val head = t.take(800).trimStart().take(600).lowercase()
        return head.startsWith("<!doctype") || head.startsWith("<html") || head.contains("<html") || head.contains("<head>")
    }

    // Một số link rút gọn không chuyển hướng bằng HTTP mà bằng trang HTML nhỏ (meta refresh / JavaScript)
    private fun htmlRedirect(html: String, base: String): String? {
        val pats = listOf(
            Regex("""<meta[^>]+http-equiv\s*=\s*["']?refresh["']?[^>]*content\s*=\s*["'][^"']*url\s*=\s*([^"'>\s]+)""", RegexOption.IGNORE_CASE),
            Regex("""location\.replace\(\s*["']([^"']+)["']"""),
            Regex("""location(?:\.href)?\s*=\s*["']([^"']+)["']""")
        )
        for (p in pats) {
            val m = p.find(html) ?: continue
            try {
                val u = URL(URL(base), m.groupValues[1].trim()).toString()
                if (u != base && (u.startsWith("http://") || u.startsWith("https://"))) return u
            } catch (e: Exception) {
            }
        }
        return null
    }

    // Phân biệt nguyên nhân lỗi SSL để người dùng biết cần làm gì (trước đây mọi lỗi đều báo "chứng chỉ")
    private fun sslReason(e: Throwable): String {
        var m = ""
        var t: Throwable? = e
        var n = 0
        while (t != null && n++ < 6) { m += " " + t.toString(); t = t.cause }
        m = m.lowercase()
        val now = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", java.util.Locale.US).format(java.util.Date())
        return when {
            System.currentTimeMillis() < 1735689600000L || m.contains("not yet valid") || m.contains("notbefore") ||
                m.contains("expired") || m.contains("notafter") || m.contains("timestamp") || m.contains("current time") ->
                "lỗi chứng chỉ: đồng hồ box có thể sai (máy đang là $now) - hãy chỉnh ngày giờ"
            m.contains("trust anchor") || m.contains("certpath") || m.contains("certificate") ->
                "lỗi chứng chỉ: máy không tin cậy chứng chỉ của máy chủ"
            m.contains("handshake") || m.contains("protocol") || m.contains("alert") || m.contains("ssl") ->
                "lỗi kết nối bảo mật TLS (máy quá cũ hoặc bị chặn)"
            else -> "lỗi chứng chỉ bảo mật"
        }
    }

    // Chi tiết ngắn gọn để hiện lên màn hình: tên miền + nguyên nhân gốc (giúp biết nguồn nào, vì sao lỗi)
    private fun sslDetail(u: String, e: Throwable, bc: Boolean): String {
        var t: Throwable = e
        var n = 0
        while (t.cause != null && n++ < 6) t = t.cause!!
        val host = try { URL(u).host } catch (x: Exception) { "?" }
        return (if (bc) " [BC]" else "") + " | " + host + " | " + t.toString().take(90)
    }

    private fun errText(e: Exception): String = when (e) {
        is SSLException -> sslReason(e)
        is UnknownHostException -> "không tìm thấy máy chủ / mất mạng"
        is SocketTimeoutException -> "quá thời gian chờ"
        else -> e.javaClass.simpleName
    }

    // Ghi nhật ký chẩn đoán vào Android/data/com.example.iptvbox/files/debug.txt (để gửi cho người hỗ trợ khi nguồn lỗi)
    private fun dlog(msg: String) {
        try {
            val dir = getExternalFilesDir(null) ?: return
            io.execute {
                try {
                    val f = File(dir, "debug.txt")
                    if (f.length() > 200_000) f.delete()
                    f.appendText(msg.replace('\n', ' ') + "\n", Charsets.UTF_8)
                } catch (e: Exception) {
                }
            }
        } catch (e: Exception) {
        }
    }

    // Một số máy chủ chặn (403/400/429) hoặc đưa trình duyệt về trang chủ: thử lần lượt vài kiểu User-Agent
    private fun httpGetText(start: String): String? {
        val uas = listOf(UA, "VLC/3.0.18 LibVLC/3.0.18", "curl/7.88.1")
        var firstR: String? = null
        var firstErr = ""
        var firstHead = ""
        for ((i, ua) in uas.withIndex()) {
            val r = httpGetOnce(start, ua)
            if (i == 0) { firstR = r; firstErr = lastErr; firstHead = lastHead }
            if (r != null && !isHtml(r)) return r
            val retry = if (r == null) (lastErr == "HTTP 403" || lastErr == "HTTP 400" || lastErr == "HTTP 429")
                else (lastErr == "trang web trung gian" || lastErr.startsWith("link rút gọn"))
            if (!retry) { if (i == 0) return r; break }
        }
        lastErr = firstErr
        lastHead = firstHead
        return firstR
    }

    private fun httpGetOnce(start: String, ua: String, bc: Boolean = false): String? {
        awaitSsl()
        lastErr = ""
        lastHead = ""
        var u = start
        for (hop in 0 until 10) {
            var c: HttpURLConnection? = null
            try {
                val cc = URL(u).openConnection() as HttpURLConnection
                c = cc
                // Bộ TLS dự phòng (chỉ dùng khi TLS của máy đã thất bại ở lần thử đầu)
                if (bc && cc is javax.net.ssl.HttpsURLConnection) SslFix.bcFactory()?.let { cc.sslSocketFactory = it }
                c.instanceFollowRedirects = false
                c.connectTimeout = 15000
                c.readTimeout = 20000
                c.setRequestProperty("User-Agent", ua)
                c.setRequestProperty("Accept", "*/*")
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location")
                    if (loc == null) { lastErr = "chuyển hướng lỗi (HTTP $code)"; return null }
                    u = URL(URL(u), loc).toString()
                    continue
                }
                if (code != 200) { lastErr = "HTTP $code"; return null }
                val ctype = (c.contentType ?: "").lowercase()
                val upath = u.lowercase().substringBefore('?')
                // File danh sách M3U hay được trả với kiểu audio/x-mpegurl: KHÔNG được coi là luồng phát
                val isListType = ctype.contains("mpegurl") || ctype.contains("m3u") || ctype.startsWith("text/")
                if (!isListType && (ctype.startsWith("video/") || ctype.contains("mp2t") ||
                    (ctype.contains("octet-stream") && (upath.endsWith(".ts") || upath.endsWith(".mp4") || upath.endsWith(".flv") || upath.endsWith(".mkv"))))
                ) return DIRECT_STREAM   // luồng video trực tiếp: đừng tải cả luồng về như văn bản
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                c.inputStream.use { ins ->
                    while (out.size() < MAX_BYTES) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        // Dữ liệu nhị phân (có byte 0 ngay đầu) thì là luồng video, không phải danh sách văn bản
                        if (out.size() == 0 && !isListType) {
                            var bin = false
                            for (k in 0 until minOf(n, 512)) if (buf[k] == 0.toByte()) { bin = true; break }
                            if (bin) return DIRECT_STREAM
                        }
                        out.write(buf, 0, n)
                    }
                }
                val text = String(out.toByteArray(), Charsets.UTF_8).replace("\uFEFF", "")
                if (isHtml(text)) {
                    val next = htmlRedirect(text, u)
                    if (next != null && hop < 9) { u = next; continue }
                    lastErr = "trang web trung gian"
                    try {
                        val fin = URL(u)
                        val fp = fin.path ?: ""
                        val op = URL(start).path ?: ""
                        if ((fp == "" || fp == "/") && op.length > 1) lastErr = "link rút gọn đã bị xoá (chuyển về trang chủ)"
                        else if (Regex("^ww\\d+\\.").containsMatchIn(fin.host ?: "")) lastErr = "tên miền hết hạn (trang đỗ tên miền)"
                    } catch (x: Exception) {
                    }
                    lastHead = u + " :: " + text.trim().take(300)
                }
                return text
            } catch (e: Exception) {
                lastErr = errText(e)
                if (e is SSLException) {
                    lastHead = (e.toString() + " | cause=" + e.cause).take(300)
                    dlog("SSL" + (if (bc) " [BC]" else "") + " " + u + " | " + e + " | cause=" + e.cause + " | gio may=" + java.util.Date() + " | " + devInfo())
                    // TLS của máy lỗi: thử lại 1 lần bằng bộ TLS dự phòng
                    if (!bc && SslFix.bcFactory() != null) {
                        dlog("thu lai bang TLS du phong (BC): " + start + " | " + SslFix.info)
                        return httpGetOnce(start, ua, true)
                    }
                    lastErr = errText(e) + sslDetail(u, e, bc)
                }
                return null
            } finally {
                try { c?.disconnect() } catch (e: Exception) {}
            }
        }
        return null
    }

    // ---------- Danh sách nguồn (file txt trên Drive) ----------

    private fun listSource(): String {
        try {
            val f = getExternalFilesDir(null)?.let { File(it, "source.txt") }
            if (f != null && f.isFile) {
                val l = f.readLines().firstOrNull { it.isNotBlank() }?.replace("\uFEFF", "")?.trim()
                if (!l.isNullOrEmpty()) return l
            }
        } catch (e: Exception) {
        }
        return LIST_URL
    }

    // Link chia sẻ Google Drive -> link tải trực tiếp. Link khác (GitHub raw...) dùng nguyên.
    private fun sourceCandidates(s: String): List<String> {
        if (s.contains("docs.google.com/document/d/")) {
            val id = Regex("""/document/d/([A-Za-z0-9_-]+)""").find(s)?.groupValues?.get(1)
            if (id != null) return listOf("https://docs.google.com/document/d/$id/export?format=txt")
        }
        if (s.contains("google.com")) {
            val m = Regex("""/file/d/([A-Za-z0-9_-]+)""").find(s) ?: Regex("""[?&]id=([A-Za-z0-9_-]+)""").find(s)
            if (m != null) {
                val id = m.groupValues[1]
                return listOf(
                    "https://drive.google.com/uc?export=download&id=$id",
                    "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t"
                )
            }
        }
        return listOf(s)
    }

    private fun fetchMainList(): String? {
        for (u in sourceCandidates(listSource())) {
            val t = httpGetText(u)
            if (t == null) { dlog("danh sach chinh: " + u + " | " + lastErr + " | " + lastHead); continue }
            if (t.isBlank() || isHtml(t)) { dlog("danh sach chinh: " + u + " | tra ve HTML/rong | " + lastHead); continue }
            return t
        }
        return null
    }

    // Tải ở nền. Có thay đổi thì lưu lại và cập nhật; không tải được thì giữ danh sách cũ.
    private fun refreshList(old: String?, manual: Boolean) {
        if (manual) {
            listMsg = "Đang cập nhật..."
            updatePath()
        }
        bg {
            val text = fetchMainList()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                var changed = false
                listMsg = ""
                if (text == null) {
                    if (srcs.isEmpty()) listMsg = "Không tải được danh sách nguồn"
                    else if (manual) listMsg = "Không tải được, dùng danh sách đã lưu"
                } else if (text != old) {
                    writeFile(mainCacheFile(), text)
                    applySources(parseSources(text))
                    changed = true
                } else if (manual) {
                    listMsg = "Đã là bản mới nhất"
                }
                if (!fullscreen) {
                    if (changed || srcs.isEmpty()) render(manual) else updatePath()
                }
                if (listMsg.isNotEmpty() && srcs.isNotEmpty()) {
                    ui.postDelayed({ listMsg = ""; if (!fullscreen) updatePath() }, 4000L)
                }
            }
        }
    }

    private fun applySources(list: List<Src>) {
        val viewUrl = srcs.getOrNull(viewSrc)?.url
        srcs = list
        viewSrc = if (viewUrl == null) -1 else list.indexOfFirst { it.url == viewUrl }
        if (viewSrc < 0) viewGroup = null
        playSrc = if (playSrcUrl == null) -1 else list.indexOfFirst { it.url == playSrcUrl }
    }

    private fun deriveName(url: String): String {
        return try {
            val u = Uri.parse(url)
            val segs = (u.path ?: "").split('/').filter { it.isNotEmpty() && !it.equals("raw", true) }
            segs.lastOrNull() ?: (u.host ?: url)
        } catch (e: Exception) { url }
    }

    // Mỗi dòng là một nguồn: "link" hoặc "Tên|link" (hoặc "Tên,link"...). Dòng bắt đầu bằng # là ghi chú.
    private fun parseSources(text: String): List<Src> {
        val out = ArrayList<Src>()
        val seen = HashSet<String>()
        for (raw in text.lines()) {
            val line = raw.replace("\uFEFF", "").trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            val i1 = line.indexOf("http://", ignoreCase = true)
            val i2 = line.indexOf("https://", ignoreCase = true)
            val idx = listOf(i1, i2).filter { it >= 0 }.minOrNull() ?: continue
            val url = line.substring(idx).trim().substringBefore(' ').substringBefore('|')
            if (url.isEmpty() || !seen.add(url)) continue
            var name = line.substring(0, idx).trim().trimEnd('|', ',', ';', '=', '\t', ' ').trim()
            if (name.isEmpty()) name = deriveName(url)
            out.add(Src(name, url))
        }
        return out
    }

    // ---------- Danh sách kênh của một nguồn ----------

    private fun chans(si: Int): List<Ch> {
        val s = srcs.getOrNull(si) ?: return emptyList()
        return chanMap[s.url] ?: emptyList()
    }

    // Luồng phát thật (m3u8 media/master), khác với file danh sách kênh (cũng bắt đầu bằng #EXTM3U)
    private fun isStreamPlaylist(t: String) = t.contains("#EXT-X-TARGETDURATION") || t.contains("#EXT-X-STREAM-INF")

    private fun openSource(si: Int, manual: Boolean) {
        val s = srcs.getOrNull(si) ?: return
        viewSrc = si
        viewGroup = null
        srcMsg = if (chanMap.containsKey(s.url)) "" else "Đang tải..."
        render(true)
        if (!manual && fetchedThisRun.contains(s.url) && chanMap.containsKey(s.url)) return
        loadSource(si, manual)
    }

    // Nạp bản đã lưu (nếu có) rồi tải bản mới nhất từ mạng, ở nền
    private fun loadSource(si: Int, manual: Boolean) {
        val s = srcs.getOrNull(si) ?: return
        if (manual) {
            srcMsg = "Đang cập nhật..."
            updatePath()
        }
        bg {
            if (!chanMap.containsKey(s.url)) {
                val cached = readFile(srcCacheFile(s.url))
                if (cached != null) {
                    val list = parseChannels(cached)
                    if (list.isNotEmpty()) {
                        runOnUiThread {
                            if (!chanMap.containsKey(s.url)) {
                                chanMap[s.url] = list
                                textHash[s.url] = cached.hashCode()
                                if (viewSrc == si) { srcMsg = ""; if (!fullscreen) render(true) }
                            }
                        }
                    }
                }
            }
            var text: String? = null
            var err = ""
            var head = ""
            for ((k, cu) in sourceCandidates(s.url).withIndex()) {
                val t = httpGetText(cu)
                if (k == 0) { text = t; err = lastErr; head = lastHead }
                if (t != null && t.isNotBlank() && !isHtml(t)) { text = t; err = ""; head = ""; break }
            }
            val text2 = text
            val err2 = err
            val head2 = head
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                val bad = text2 == null || text2.isBlank() || isHtml(text2)
                // Chỉ mở trình duyệt ẩn khi có hy vọng: trang trung gian thật hoặc bị chặn tạm (403/429/503)
                val worth = err2.isEmpty() || err2 == "trang web trung gian" || err2 == "HTTP 403" || err2 == "HTTP 429" || err2 == "HTTP 503"
                if (bad && worth && (webTried.add(s.url) || manual)) {
                    // Trang trung gian (JavaScript, nút "Tiếp tục"...): mở bằng trình duyệt ẩn để đi tới trang gốc
                    if (!chanMap.containsKey(s.url)) {
                        srcMsg = "Đang mở trang trung gian..."
                        if (viewSrc == si && !fullscreen) render(false)
                    }
                    webFetch(s.url) { t2 ->
                        if (t2 == null) dlog(s.url + " | " + err2 + " | trình duyệt ẩn: không lấy được | " + head2)
                        else dlog(s.url + " | " + err2 + " | trình duyệt ẩn: OK (" + t2.length + " ký tự)")
                        handleSourceText(s, t2 ?: text2, manual, err2)
                    }
                } else {
                    if (bad) dlog(s.url + " | " + err2 + " | không thử trình duyệt ẩn | " + head2)
                    handleSourceText(s, text2, manual, err2)
                }
            }
        }
    }

    // Phân tích file danh sách (có thể rất lớn) ở luồng nền, xong mới quay về luồng chính cập nhật giao diện
    private fun handleSourceText(s: Src, text: String?, manual: Boolean, err: String) {
        if (isFinishing) return
        bg {
            val bad = text == null || text.isBlank() || isHtml(text)
            var stream = false
            var unchanged = false
            var parsed: List<Ch>? = null
            var hash = 0
            if (!bad && text != null) {
                stream = isStreamPlaylist(text)
                if (!stream) {
                    hash = text.hashCode()
                    if (textHash[s.url] == hash && chanMap.containsKey(s.url)) {
                        unchanged = true
                    } else {
                        val list = parseChannels(text)
                        parsed = list
                        if (list.isNotEmpty()) writeFile(srcCacheFile(s.url), text)
                        else dlog(s.url + " | không có kênh đọc được | " + text.trim().take(200))
                    }
                }
            }
            runOnUiThread { applySourceResult(s, manual, err, bad, stream, unchanged, parsed, hash) }
        }
    }

    private fun applySourceResult(s: Src, manual: Boolean, err: String, bad: Boolean, stream: Boolean,
                                  unchanged: Boolean, parsed: List<Ch>?, hash: Int) {
        if (isFinishing) return
        val si = srcs.indexOfFirst { it.url == s.url }
        if (si < 0) return
        if (bad) {
            val why = if (err.isNotEmpty()) " ($err)" else ""
            srcMsg = if (!chanMap.containsKey(s.url)) "Không tải được nguồn này$why"
                else if (manual) "Không tải được, dùng bản đã lưu$why" else ""
        } else if (stream) {
            // Link này là một luồng phát (không phải danh sách): coi như 1 kênh và phát luôn
            chanMap[s.url] = listOf(Ch(s.name, null, s.url))
            srcMsg = ""
            fetchedThisRun.add(s.url)
            if (viewSrc == si && !active) playChannel(si, 0, false, true)
        } else {
            fetchedThisRun.add(s.url)
            if (unchanged) {
                if (manual) srcMsg = "Đã là bản mới nhất"
            } else if (parsed != null) {
                if (parsed.isEmpty()) {
                    if (!chanMap.containsKey(s.url)) srcMsg = "Nguồn này không có kênh nào đọc được"
                } else {
                    textHash[s.url] = hash
                    chanMap[s.url] = parsed
                    srcMsg = ""
                    // Danh sách của nguồn đang phát có thể đổi thứ tự: dò lại vị trí kênh đang xem
                    if (playSrc == si && playUrl != null) {
                        val k = parsed.indexOfFirst { it.url == playUrl }
                        if (k >= 0) playIdx = k
                    }
                }
            }
        }
        if (viewSrc == si && !fullscreen) {
            val keep = srcMsg
            render(manual || chanMap[s.url] == null)
            if (keep.isNotEmpty() && chanMap.containsKey(s.url)) {
                ui.postDelayed({ if (srcMsg == keep) { srcMsg = ""; if (!fullscreen) updatePath() } }, 4000L)
            }
        }
    }

    // ---------- Trình duyệt ẩn: đi qua trang trung gian tới trang gốc ----------

    private val extractJs = "(function(){try{var t='';var p=document.querySelector('pre');if(p)t=p.innerText;" +
        "if(!t&&document.body)t=document.body.innerText;" +
        "if(t&&(t.indexOf('#EXTM3U')>=0||t.indexOf('#EXTINF')>=0||/https?:\\/\\/\\S+\\.m3u8/i.test(t)))return t;}catch(e){}return '';})()"

    private val clickJs = "(function(){var re=/(continue|tiếp tục|get link|lấy link|go to link|skip|truy cập|click here|bấm vào đây|nhấn vào đây|open link|download|tải xuống|verify|human)/i;" +
        "var els=document.querySelectorAll('a,button,input[type=submit],input[type=button],div[role=button]');" +
        "for(var i=0;i<els.length;i++){var e=els[i];var t=(e.innerText||e.value||'').trim();" +
        "if(t.length>0&&t.length<40&&re.test(t)&&e.offsetParent!==null){e.click();return 1;}}return 0;})()"

    private fun decodeJs(v: String?): String? {
        if (v == null || v == "null") return null
        return try {
            val o = org.json.JSONTokener(v).nextValue()
            if (o is String) o else null
        } catch (e: Exception) { null }
    }

    private fun cancelWeb() {
        ++webToken
        val w = web ?: return
        web = null
        try { w.stopLoading(); w.loadUrl("about:blank"); w.destroy() } catch (e: Exception) {}
    }

    // Mở trang trong WebView ẩn, đợi trang tự chuyển hướng / thử bấm nút "Tiếp tục", lấy nội dung danh sách kênh.
    // Tối đa ~35 giây. Không vượt được captcha.
    private fun webFetch(pageUrl: String, done: (String?) -> Unit) {
        cancelWeb()
        val my = webToken
        var finished = false
        fun finish(t: String?) {
            if (finished || my != webToken) return
            finished = true
            cancelWeb()
            done(t)
        }
        try {
            val w = WebView(this)
            web = w
            val st = w.settings
            st.javaScriptEnabled = true
            st.domStorageEnabled = true
            st.userAgentString = UA
            st.loadsImagesAutomatically = false
            st.allowFileAccess = false
            st.allowContentAccess = false
            // Trang trả file (m3u/txt) dưới dạng tải xuống: lấy link tải rồi đọc bằng kết nối thường
            w.setDownloadListener { url, _, _, _, _ ->
                bg {
                    val t = httpGetText(url)
                    ui.post { if (t != null && !isHtml(t) && t.isNotBlank()) finish(t) }
                }
            }
            w.webViewClient = WebViewClient()
            w.loadUrl(pageUrl)
            val probe = object : Runnable {
                var n = 0
                override fun run() {
                    if (finished || my != webToken) return
                    val cur = web ?: return
                    n++
                    cur.evaluateJavascript(extractJs) { v ->
                        val t = decodeJs(v)
                        if (!t.isNullOrEmpty()) {
                            finish(t)
                        } else if (!finished && my == webToken) {
                            if (n % 2 == 0) cur.evaluateJavascript(clickJs, null)
                            if (n < 14) ui.postDelayed(this, 2500L) else finish(null)
                        }
                    }
                }
            }
            ui.postDelayed(probe, 2500L)
        } catch (e: Throwable) {
            finish(null)
        }
    }

    // Phân tích file danh sách kênh: M3U chuẩn, hoặc từng dòng "Tên|link" / "Tên,link" / chỉ link
    private fun parseChannels(text: String): List<Ch> {
        val out = ArrayList<Ch>()
        var curGroup: String? = null
        var pendName: String? = null
        var pendGroup: String? = null
        val groupRe = Regex("group-title=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
        for (raw in text.lines()) {
            val line = raw.replace("\uFEFF", "").trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                val comma = line.lastIndexOf(',')
                pendName = if (comma >= 0) line.substring(comma + 1).trim().ifEmpty { null } else null
                pendGroup = groupRe.find(line)?.groupValues?.get(1)?.trim()?.ifEmpty { null }
                continue
            }
            if (line.startsWith("#EXTGRP:", ignoreCase = true)) {
                pendGroup = line.substring(8).trim().ifEmpty { null }
                continue
            }
            if (line.startsWith("##")) {                       // "## Tên nhóm": các kênh bên dưới thuộc nhóm này
                curGroup = line.trimStart('#').trim().ifEmpty { null }
                continue
            }
            if (line.startsWith("#") || line.startsWith("//")) continue
            if (line.startsWith("[") && line.endsWith("]")) {   // "[Tên nhóm]"
                curGroup = line.substring(1, line.length - 1).trim().ifEmpty { null }
                continue
            }
            val i1 = line.indexOf("http://", ignoreCase = true)
            val i2 = line.indexOf("https://", ignoreCase = true)
            val idx = listOf(i1, i2).filter { it >= 0 }.minOrNull() ?: -1
            var url: String
            var name = ""
            if (idx >= 0) {
                url = line.substring(idx).trim()
                name = line.substring(0, idx).trim().trimEnd('|', ',', ';', '=', '\t', ' ').trim()
            } else continue
            // Link có dạng "link|User-Agent=..." thì chỉ lấy phần link
            val bar = url.indexOf('|')
            if (bar > 0) url = url.substring(0, bar).trim()
            if (name.isEmpty()) name = pendName ?: ("Kênh " + (out.size + 1))
            out.add(Ch(name, pendGroup ?: curGroup, url))
            pendName = null
            pendGroup = null
        }
        return out
    }

    // ---------- Hiển thị danh sách ----------

    private fun buildItems(): List<Entry> {
        val out = ArrayList<Entry>()
        if (viewSrc < 0) {
            out.add(Entry("Cập nhật danh sách nguồn", KIND_REFRESH))
            srcs.forEachIndexed { i, s -> out.add(Entry(s.name, KIND_SRC, i)) }
            if (srcs.isEmpty() && listMsg.isNotEmpty()) out.add(Entry(listMsg, KIND_INFO))
            return out
        }
        val list = chans(viewSrc)
        val g = viewGroup
        out.add(Entry(".. (lên thư mục cha)", KIND_UP))
        if (g == null) {
            out.add(Entry("Cập nhật nguồn này", KIND_REFRESH))
            list.mapNotNull { it.group }.distinct().forEach { out.add(Entry(it, KIND_GROUP, group = it)) }
            list.forEachIndexed { i, c -> if (c.group == null) out.add(Entry("", KIND_CH, i, ch = c)) }
        } else {
            list.forEachIndexed { i, c -> if (c.group == g) out.add(Entry("", KIND_CH, i, ch = c)) }
        }
        if (list.isEmpty() && srcMsg.isNotEmpty()) out.add(Entry(srcMsg, KIND_INFO))
        return out
    }

    private fun updatePath() {
        val sName = srcs.getOrNull(viewSrc)?.name
        val msg = if (viewSrc < 0) listMsg else srcMsg
        val base = when {
            viewSrc < 0 -> if (srcs.isEmpty()) "Nguồn kênh" else "Nguồn kênh (${srcs.size})"
            viewGroup != null -> "$sName / $viewGroup"
            chans(viewSrc).isNotEmpty() -> "$sName (${chans(viewSrc).size} kênh)"
            else -> sName ?: ""
        }
        pathV.text = if (msg.isNotEmpty() && (viewSrc < 0 && srcs.isNotEmpty() || viewSrc >= 0 && chans(viewSrc).isNotEmpty())) "$base - $msg" else base
    }

    // pick: chọn mục sẽ được đưa tiêu điểm vào (mặc định: kênh đang phát, nếu không có thì mục đầu tiên dùng được)
    private fun render(focus: Boolean = false, pick: ((Entry) -> Boolean)? = null) {
        val items = buildItems()
        adapter.items = items
        adapter.notifyDataSetChanged()
        updatePath()
        var idx = -1
        if (pick != null) idx = items.indexOfFirst(pick)
        if (idx < 0 && playIdx >= 0 && viewSrc == playSrc) idx = items.indexOfFirst { it.kind == KIND_CH && it.idx == playIdx }
        if (idx < 0) idx = items.indexOfFirst { it.kind == KIND_SRC || it.kind == KIND_GROUP || it.kind == KIND_CH }
        if (idx < 0) idx = if (items.size > 1) 1 else 0
        (rv.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(idx, 0)
        if (focus) {
            rv.postDelayed({
                if (!fullscreen) rv.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus()
            }, 100)
        }
    }

    private fun goUp() {
        if (viewGroup != null) {
            val g = viewGroup
            viewGroup = null
            render(true) { it.kind == KIND_GROUP && it.group == g }
        } else if (viewSrc >= 0) {
            val s = viewSrc
            viewSrc = -1
            render(true) { it.kind == KIND_SRC && it.idx == s }
        }
    }

    private fun onEntry(e: Entry) {
        when (e.kind) {
            KIND_UP -> goUp()
            KIND_SRC -> openSource(e.idx, false)
            KIND_GROUP -> { viewGroup = e.group; render(true) }
            KIND_REFRESH -> if (viewSrc < 0) refreshList(readFile(mainCacheFile()), true) else loadSource(viewSrc, true)
            KIND_CH -> {
                if (viewSrc == playSrc && e.idx == playIdx && active) enterFullscreen()
                else playChannel(viewSrc, e.idx, false, true)
            }
            else -> {}
        }
    }

    // ---------- Phát kênh ----------

    private class Resolved(val url: String, val hls: Boolean, val ua: String, val good: Boolean = true)

    private val streamUas = listOf(UA, "VLC/3.0.18 LibVLC/3.0.18", "okhttp/4.9.3")
    private val goodUa = ConcurrentHashMap<String, String>()     // link -> kiểu User-Agent đã phát được

    // Link .m3u8 / .ts... đưa thẳng cho bộ phát, bỏ bước dò (đỡ 1 lần kết nối, chuyển kênh nhanh hơn).
    // Nếu lỗi thì lần thử lại sẽ dò đầy đủ nhiều kiểu User-Agent.
    private fun quickResolve(url: String): Resolved? {
        val path = url.lowercase().substringBefore('?').substringBefore('#')
        val ua = goodUa[url] ?: UA
        return when {
            path.endsWith(".m3u8") -> Resolved(url, true, ua)
            path.endsWith(".ts") || path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".flv") -> Resolved(url, false, ua)
            else -> null
        }
    }

    // Thử lần lượt vài kiểu User-Agent: một số máy chủ đưa trình duyệt về trang chủ, chỉ trả luồng cho trình phát
    private fun resolveUrl(start: String): Resolved {
        var first: Resolved? = null
        for (ua in streamUas) {
            val r = resolveOnce(start, ua)
            if (first == null) first = r
            if (r.good) return r
        }
        return first!!
    }

    // Đi theo các lần chuyển hướng để lấy link thật và biết có phải m3u8 không
    private fun resolveOnce(start: String, ua: String): Resolved {
        awaitSsl()
        var u = start
        for (hop in 0 until 8) {
            var c: HttpURLConnection? = null
            try {
                c = URL(u).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = false
                c.connectTimeout = 10000
                c.readTimeout = 10000
                c.setRequestProperty("User-Agent", ua)
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location") ?: break
                    u = URL(URL(u), loc).toString()
                    continue
                }
                val byName = u.lowercase().substringBefore('?').endsWith(".m3u8")
                if (code != 200) return Resolved(u, byName, ua, false)
                val ct = (c.contentType ?: "").lowercase()
                val buf = ByteArray(2048)
                val n = try { c.inputStream.read(buf) } catch (e: Exception) { -1 }
                val head = if (n > 0) String(buf, 0, n, Charsets.ISO_8859_1) else ""
                if (isHtml(head)) return Resolved(u, byName, ua, false)    // bị đưa về trang web
                val hls = byName || ct.contains("mpegurl") || head.contains("#EXTM3U")
                return Resolved(u, hls, ua, true)
            } catch (e: Exception) {
                // Lỗi mạng: thử kiểu UA khác cũng không khá hơn, để bộ phát tự thử
                return Resolved(u, u.lowercase().contains(".m3u8"), ua, true)
            } finally {
                try { c?.disconnect() } catch (e: Exception) {}
            }
        }
        return Resolved(u, u.lowercase().contains(".m3u8"), ua, false)
    }

    private fun playChannel(si: Int, i: Int, auto: Boolean = false, goFull: Boolean = false) {
        val c = chans(si).getOrNull(i) ?: return
        playSrc = si
        playIdx = i
        playUrl = c.url
        playSrcUrl = srcs[si].url
        ui.removeCallbacks(retryR)
        if (!auto) { retryCount = 0; playErr = "" }
        trackNote = ""
        if (goFull && !fullscreen && (isTv || !portrait())) enterFullscreen()
        ready = false
        vw = 0f
        vh = 0f
        curW = 0
        curH = 0
        updateQualityUi()
        placeholder.visibility = View.GONE
        titleV.text = c.name
        artistV.text = srcs[si].name + (if (c.group != null) " / " + c.group else "")
        statusV.text = if (auto && retryCount > 0) "Mất kết nối, thử lại ($retryCount/$MAX_RETRY)..." + errTail() else "Đang kết nối..."
        active = true
        if (ffmpegOn && passthrough) {
            // Chế độ truyền thẳng: quay về bộ phát thường để AC3/DTS... được gửi thẳng ra loa/ampli
            player.release()
            buildPlayer(false)
            getSharedPreferences("crash", MODE_PRIVATE).edit().remove("ffmpeg").commit()
        }
        player.stop()
        val token = ++playToken
        updatePlayIcon()
        if (!auto) {
            adapter.notifyDataSetChanged()
            if (fullscreen) showHud("${i + 1}. ${c.name}", 2500L)
        }
        bg {
            awaitSsl()
            val r = (if (retryCount == 0) quickResolve(c.url) else null) ?: resolveUrl(c.url)
            if (r.good) goodUa[c.url] = r.ua
            runOnUiThread { if (token == playToken) startStream(r) }
        }
    }

    private fun startStream(r: Resolved) {
        try {
            streamUa = r.ua
            val b = MediaItem.Builder().setUri(Uri.parse(r.url))
            if (r.hls) b.setMimeType(MimeTypes.APPLICATION_M3U8)
            player.setMediaItem(b.build())
            player.prepare()
            player.play()
        } catch (e: Throwable) {
            scheduleRetry()
        }
        updatePlayIcon()
    }

    private fun errTail() = if (playErr.isEmpty()) "" else " [$playErr]"

    // Mất mạng / luồng bị ngắt: tự kết nối lại tối đa 5 lần, cách nhau 4 giây
    private fun scheduleRetry() {
        if (playIdx < 0) return
        if (retryCount >= MAX_RETRY) {
            active = false
            statusV.text = "Không phát được kênh này" + errTail() + " - bấm Play để thử lại, hoặc đổi kênh"
            ++playToken
            player.stop()
            ready = false
            updatePlayIcon()
            return
        }
        retryCount++
        statusV.text = "Mất kết nối, thử lại ($retryCount/$MAX_RETRY)..." + errTail()
        ui.removeCallbacks(retryR)
        ui.postDelayed(retryR, 4000L)
    }

    private fun stopStream(msg: String) {
        ++playToken
        ui.removeCallbacks(retryR)
        retryCount = 0
        active = false
        ready = false
        try { player.stop() } catch (e: Exception) {}
        statusV.text = msg
        updatePlayIcon()
    }

    // Chuyển kênh trong phạm vi nguồn của kênh đang xem
    private fun step(dir: Int) {
        val si = if (playSrc >= 0) playSrc else viewSrc
        val list = chans(si)
        if (list.isEmpty()) return
        val n = if (playIdx < 0 || playSrc != si) 0 else (playIdx + dir + list.size) % list.size
        playChannel(si, n)
    }

    private fun togglePlay() {
        if (playIdx < 0) {
            toast("Chọn một kênh ở danh sách bên phải")
            return
        }
        // Truyền hình trực tiếp: "tạm dừng" = ngắt luồng, bấm lại = kết nối lại (xem đúng thời điểm hiện tại)
        if (active) {
            stopStream("Đã dừng")
            if (fullscreen) showHud("Đã dừng")
        } else {
            playChannel(playSrc, playIdx, false)
        }
    }

    private fun updatePlayIcon() {
        btnPlay.setImageResource(if (active) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---------- Adapter ----------

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val text: TextView = v as TextView
        var kind = -1
        var bold = false
    }

    inner class Adapter : RecyclerView.Adapter<VH>() {
        var items: List<Entry> = emptyList()

        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val vh = VH(LayoutInflater.from(p.context).inflate(R.layout.item_entry, p, false))
            vh.itemView.setOnClickListener {
                val pos = vh.bindingAdapterPosition
                if (pos >= 0 && pos < items.size) onEntry(items[pos])
            }
            return vh
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val e = items[pos]
            val ch = e.ch
            h.text.text = if (ch != null) "${e.idx + 1}. ${ch.name}" else e.label
            if (h.kind != e.kind) {
                h.kind = e.kind
                val icon = when (e.kind) {
                    KIND_CH, KIND_INFO -> R.drawable.ic_tv
                    KIND_REFRESH -> R.drawable.ic_refresh
                    else -> R.drawable.ic_folder
                }
                h.text.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            }
            // Chữ trắng cả danh sách; kênh/nguồn đang xem phân biệt bằng chữ đậm
            val playing = (e.kind == KIND_CH && viewSrc == playSrc && e.idx == playIdx) ||
                (e.kind == KIND_SRC && e.idx == playSrc && playIdx >= 0)
            if (h.bold != playing) {
                h.bold = playing
                h.text.setTypeface(null, if (playing) Typeface.BOLD else Typeface.NORMAL)
            }
        }
    }
}
