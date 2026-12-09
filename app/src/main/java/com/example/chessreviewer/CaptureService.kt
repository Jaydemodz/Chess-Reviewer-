package com.example.chessreviewer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class CaptureService : Service() {

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var engine: StockfishEngine
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val tracker = Tracker()

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vdisplay: VirtualDisplay? = null
    private var screenW = 0
    private var screenH = 0
    private var started = false

    // reads screens that FLAG_SECURE turns black for the ordinary capture path
    private lateinit var secure: SecureCapture
    private var secureMode = false

    // the root/Shizuku grab runs on its own thread: it can take seconds, and the analysis loop
    // must not freeze behind it (a slow Shizuku screenshot is what made the panel look stuck)
    private val secureLock = Any()
    private var secureBusy = false
    private var secureFrame: Bitmap? = null
    private var secureRequestedAt = 0L
    private var secureWarned = false

    // when the last fresh frame arrived; a long gap means the capture path is lagging
    private var lastFreshAt = 0L
    private var lastStaleWarn = 0L

    // settings shared between the UI thread and the analysis loop
    @Volatile private var boardRect: IntArray? = null   // left, top, size (screen pixels)
    @Volatile private var templates: Templates? = null
    @Volatile private var whiteAtBottom = true
    @Volatile private var learnRequested = false
    @Volatile private var resetRequested = false
    @Volatile private var turnFlipRequested = false
    @Volatile private var saveRequested = false
    @Volatile private var freshAfter = 0L

    // Stockfish strength presets the Elo button cycles through (null = full strength);
    // the low steps sit under UCI_Elo's floor and are played through Skill Level instead
    private val eloSteps = listOf<Int?>(null, 2500, 2000, 1600, 1320, 1100, 900, 700)
    private var eloIdx = 0

    // used only by the analysis loop
    private var lastFrame: Bitmap? = null
    private var frameFresh = false
    private var observed: CharArray? = null
    private var reprocess = false
    private var stablePos: CharArray? = null
    private var stableKey: String? = null
    private var pendingKey: String? = null
    private var pendingCount = 0

    // overlay views
    private var panel: View? = null
    private var panelLp: WindowManager.LayoutParams? = null
    private var statusView: TextView? = null
    private var frameView: View? = null
    private var arrowView: ArrowOverlay? = null

    // best-move arrow, shared between the capture loop and the main thread
    @Volatile private var arrowsOn = true
    @Volatile private var arrowHasMove = false
    @Volatile private var arrowVisible = false
    @Volatile private var arrowFrom = -1
    @Volatile private var arrowTo = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("chess", MODE_PRIVATE)
        engine = StockfishEngine(this)
        secure = SecureCapture(this, cacheDir)
        whiteAtBottom = prefs.getBoolean("whiteBottom", true)
        arrowsOn = prefs.getBoolean("arrows", true)
        prefs.getString("tpl", null)?.let { templates = Templates.parse(it) }
        prefs.getString("rect", null)?.let { s ->
            val p = s.split(",").mapNotNull { it.toIntOrNull() }
            if (p.size == 3) boardRect = intArrayOf(p[0], p[1], p[2])
        }
        // resume the strength the user last picked; the engine applies it on its first start
        eloIdx = eloSteps.indexOfFirst { it == EngineSettings.elo(this) }.coerceAtLeast(0)
        engine.setElo(EngineSettings.elo(this))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (started) return START_NOT_STICKY
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        started = true
        setupCapture(code, data)
        buildPanel()
        scope.launch {
            while (isActive) {
                try {
                    tick()
                } catch (e: Exception) {
                    setStatus("Error: " + e.message)
                }
                delay(450)
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val ch = NotificationChannel("capture", "Chess Reviewer", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        val n = Notification.Builder(this, "capture")
            .setContentTitle("Chess Reviewer is running")
            .setContentText("Watching the screen for your chess board")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    @Suppress("DEPRECATION")
    private fun setupCapture(code: Int, data: Intent) {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(code, data)
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopSelf() }
            }
        }, handler)
        val dm = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        val r = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        reader = r
        vdisplay = proj.createVirtualDisplay(
            "chess-capture", screenW, screenH, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler
        )
    }

    // ------------------------------------------------------------------ analysis loop

    private var lastDetect = 0L
    private var lastLearnTry = 0L
    private var failCount = 0

    private fun detectBoard(frame: Bitmap): BoardFinder.Found? {
        val w = minOf(screenW, frame.width)
        val h = minOf(screenH, frame.height)
        val all = IntArray(w * h)
        frame.getPixels(all, 0, w, 0, 0, w, h)
        return BoardFinder.find(all, w, h)
    }

    private fun setRect(f: BoardFinder.Found): IntArray {
        val rect = intArrayOf(f.left, f.top, f.size)
        boardRect = rect
        prefs.edit().putString("rect", "${f.left},${f.top},${f.size}").apply()
        handler.post {
            if (arrowsOn) ensureArrowOverlay()
            if (arrowHasMove) arrowView?.setOrientation(whiteAtBottom)
        }
        return rect
    }

    /** full-resolution pixels of the board area */
    private fun cropBoard(frame: Bitmap, rect: IntArray): IntArray? {
        val s = rect[2]
        if (s < Vision.B / 2) return null
        if (rect[0] < 0 || rect[1] < 0 || rect[0] + s > frame.width || rect[1] + s > frame.height) return null
        val px = IntArray(s * s)
        frame.getPixels(px, 0, s, rect[0], rect[1], s, s)
        return px
    }

    /** 32 pieces, all on ranks 1, 2, 7, 8 */
    private fun startLike(p: CharArray): Boolean {
        var n = 0
        for (i in 0 until 64) if (p[i] != '.') n++
        if (n != 32) return false
        for (i in 16 until 48) if (p[i] != '.') return false
        return true
    }

    /** debug: write what the app sees to Pictures/ChessReviewer so the user can share it */
    private fun saveFrame(frame: Bitmap) {
        // On a protected screen the captured frame is black; save the root view instead so the
        // picture is actually useful.
        var src = frame
        var borrowed = false
        if (looksBlocked(src)) {
            // a finished secure frame may already be waiting; otherwise take one now, past
            // the retry backoff, because the user just asked for it
            var shot = takeSecureShot(1200)
            if (shot == null) shot = secure.grab(screenW, screenH, force = true)
            if (shot != null && !looksBlocked(shot)) {
                src = shot
                borrowed = true
            } else {
                shot?.recycle()
            }
        }
        try {
            val v = ContentValues()
            v.put(MediaStore.Images.Media.DISPLAY_NAME, "chess_debug_" + System.currentTimeMillis() + ".png")
            v.put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= 29) v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ChessReviewer")
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
            if (uri == null) { setStatus("Couldn't save the picture."); return }
            val w = minOf(screenW, src.width)
            val h = minOf(screenH, src.height)
            val crop = Bitmap.createBitmap(src, 0, 0, w, h)
            contentResolver.openOutputStream(uri)?.use { out -> crop.compress(Bitmap.CompressFormat.PNG, 100, out) }
            crop.recycle()
            setStatus("Saved a picture of what I see to Pictures/ChessReviewer (open Photos / Gallery). Send it to me.")
        } catch (e: Exception) {
            setStatus("Couldn't save the picture: " + e.message)
        } finally {
            if (borrowed) src.recycle()
        }
    }

    /** secure screens show up as (almost) pure black in a screen capture */
    private fun looksBlocked(frame: Bitmap): Boolean {
        val w = minOf(screenW, frame.width)
        val h = minOf(screenH, frame.height)
        if (w < 48 || h < 96) return false
        var dark = 0
        var n = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p = frame.getPixel(x, y)
                if (((p shr 16) and 255) + ((p shr 8) and 255) + (p and 255) < 12) dark++
                n++
                x += w / 24
            }
            y += h / 48
        }
        return n > 0 && dark * 100 / n >= 85
    }

    /** one bitmap to analyse, and whether it is new pixels */
    private class Frame(val bitmap: Bitmap, val fresh: Boolean)

    /** an ImageReader frame as an ARGB bitmap */
    private fun imageToBitmap(img: Image): Bitmap? {
        return try {
            val plane = img.planes[0]
            val rowPadding = plane.rowStride - plane.pixelStride * img.width
            val bmp = Bitmap.createBitmap(
                img.width + rowPadding / plane.pixelStride, img.height, Bitmap.Config.ARGB_8888
            )
            bmp.copyPixelsFromBuffer(plane.buffer)
            bmp
        } catch (e: Exception) {
            null
        }
    }

    /** whatever MediaProjection last handed us, as a bitmap, or null when nothing arrived */
    private fun takeProjectionFrame(): Bitmap? {
        val img = try { reader?.acquireLatestImage() } catch (e: Exception) { null } ?: return null
        try {
            return imageToBitmap(img)
        } finally {
            try { img.close() } catch (e: Exception) { }
        }
    }

    /**
     * A frame taken with the best-move arrow faded out. A screen capture photographs every
     * overlay, so a visible arrow would be read as extra pieces on the board.
     */
    private fun frameWithoutArrow(): Bitmap? {
        if (!arrowHasMove || !arrowVisible) return null
        val hideAt = hideArrowForCapture()
        if (hideAt == 0L) return null
        try {
            val deadline = hideAt + 160
            while (SystemClock.uptimeMillis() < deadline) {
                val img = try { reader?.acquireLatestImage() } catch (e: Exception) { null }
                if (img == null) {
                    Thread.sleep(5)
                    continue
                }
                try {
                    val now = SystemClock.uptimeMillis()
                    // the display needs a frame or two to compose without the arrow
                    if (img.timestamp / 1_000_000L >= hideAt + 34 || now >= hideAt + 90) {
                        return imageToBitmap(img)
                    }
                } finally {
                    try { img.close() } catch (e: Exception) { }
                }
                Thread.sleep(4)
            }
            return null
        } finally {
            restoreArrowAfterCapture()
        }
    }

    /**
     * Picks the pixels to analyse.
     *
     * MediaProjection returns solid black for a window that sets FLAG_SECURE, so a black
     * frame is thrown away and the same screen is re-read through root `screencap`, or through
     * Shizuku when the phone is not rooted. If the screen becomes capturable again the normal
     * path takes over on the next frame.
     */
    private fun resolveFrame(): Frame? {
        // when the arrow is up, only a frame captured after it faded out may be read
        val proj = if (arrowHasMove && arrowVisible) frameWithoutArrow() else takeProjectionFrame()
        if (proj != null) {
            if (!looksBlocked(proj)) {
                if (secureMode) {
                    secureMode = false
                    setStatus("Screen capture is working again.")
                }
                return Frame(proj, true)
            }
            proj.recycle()
        }

        // the screen came back black or empty: ask root/Shizuku for a frame, off this thread
        requestSecureShot()
        val shot = takeSecureShot()
        if (shot != null) {
            secureMode = true
            return Frame(shot, true)
        }
        if (secure.mode == SecureCapture.Mode.UNKNOWN) {
            setStatus("This screen blocks capture. Checking root, then Shizuku, so I can read it anyway…")
        } else if (SystemClock.uptimeMillis() - secureRequestedAt > 3000 && !secureWarned) {
            secureWarned = true
            blockedHint()
        }
        val last = lastFrame
        if (last != null) return Frame(last, false)
        return null
    }

    /**
     * Starts a root/Shizuku screenshot on its own thread. The analysis loop never waits for it:
     * a slow grab (Shizuku often needs a couple of seconds) simply leaves the last readable
     * frame on screen and the next finished grab is picked up by [takeSecureShot].
     */
    private fun requestSecureShot() {
        if (!secure.canGrab()) return
        synchronized(secureLock) {
            if (secureBusy) return
            secureBusy = true
            secureRequestedAt = SystemClock.uptimeMillis()
        }
        Thread {
            val hideAt = hideArrowForCapture()
            var shot: Bitmap? = null
            try {
                if (hideAt == 0L && arrowHasMove && arrowVisible) return@Thread
                if (hideAt != 0L) Thread.sleep(60)
                shot = secure.grab(screenW, screenH)
                if (shot != null && looksBlocked(shot)) {
                    shot.recycle()
                    shot = null
                }
                if (shot != null) {
                    synchronized(secureLock) {
                        secureFrame?.recycle()
                        secureFrame = shot
                        secureWarned = false
                    }
                    shot = null   // the buffer now belongs to secureFrame
                }
            } catch (e: Exception) {
                // secure.lastError keeps the reason; a later frame tries again
            } finally {
                if (hideAt != 0L) restoreArrowAfterCapture()
                synchronized(secureLock) { secureBusy = false }
            }
        }.apply { isDaemon = true }.start()
    }

    /** A finished root/Shizuku frame, waiting up to [waitMs] for one that is in flight. */
    private fun takeSecureShot(waitMs: Long = 0L): Bitmap? {
        var waited = 0L
        while (true) {
            synchronized(secureLock) {
                val b = secureFrame
                if (b != null) {
                    secureFrame = null
                    return b
                }
            }
            if (waited >= waitMs) return null
            Thread.sleep(50)
            waited += 50
        }
    }

    private fun blockedHint() {
        clearArrow()
        val detail = secure.lastError.take(90)
        setStatus(
            when (secure.mode) {
                SecureCapture.Mode.ROOT ->
                    "This screen blocks capture and even root saw only black (DRM video does that). Open a screen that allows capture, or type the position into the app."
                SecureCapture.Mode.SHIZUKU ->
                    "This screen blocks capture and even Shizuku saw only black (DRM video does that). Open a screen that allows capture, or type the position into the app."
                SecureCapture.Mode.NONE ->
                    "This screen blocks screen capture (FLAG_SECURE) and neither root nor Shizuku could read it" +
                        (if (detail.isBlank()) "" else " (" + detail + ")") +
                        ". Start Shizuku, grant this app access, and reopen Chess Reviewer so it can reach Shizuku; " +
                        "or type the position into the Chess Reviewer app instead."
                else ->
                    "This screen blocks capture. Looking for root, then Shizuku, so I can read it anyway…"
            }
        )
    }

    private fun tick() {
        // the switch on the main screen can change while the overlay is running
        val wantArrows = prefs.getBoolean("arrows", true)
        if (wantArrows != arrowsOn) {
            arrowsOn = wantArrows
            if (!wantArrows) {
                arrowHasMove = false
                arrowVisible = false
                handler.post { removeArrowOverlay() }
            } else {
                handler.post { ensureArrowOverlay() }
                // draw the move for the position already on screen instead of waiting for the next one
                if (stablePos != null) runEngine()
            }
        }

        if (resetRequested) {
            resetRequested = false
            observed = null; stablePos = null; stableKey = null
            pendingKey = null; pendingCount = 0
            tracker.reset()
            clearArrow()
            reprocess = true
        }

        val picked = resolveFrame() ?: return
        if (picked.bitmap !== lastFrame) {
            lastFrame?.recycle()
            lastFrame = picked.bitmap
        }
        // Save works even while the capture path is lagging and only a stale frame is in hand.
        // It is also the "try again" button: one tap re-arms detection, so a lost board or a
        // failed read is retried on the next frame instead of waiting for the timer.
        if (saveRequested) {
            saveRequested = false
            saveFrame(picked.bitmap)
            failCount = 0
            pendingKey = null
            pendingCount = 0
            lastDetect = 0L
            reprocess = true
            freshAfter = 0L
            return
        }
        val nowTick = SystemClock.uptimeMillis()
        if (nowTick <= freshAfter) { frameFresh = false; return }
        if (picked.fresh) {
            frameFresh = true
            lastFreshAt = nowTick
        }
        if (!frameFresh) {
            if (lastFreshAt != 0L && nowTick - lastFreshAt > 2500 && nowTick - lastStaleWarn > 4000) {
                lastStaleWarn = nowTick
                setStatus("Waiting for a fresh screenshot. Screen capture is running slowly; I'll read the board again as soon as one arrives.")
            }
            return
        }

        val frame = picked.bitmap
        val newFrame = picked.fresh

        if (learnRequested) {
            learnRequested = false
            val found = detectBoard(frame)
            if (found == null) {
                setStatus("I can't find a chess board on the screen. Open the game so the whole board is visible (and drag this panel off the board), then tap Learn again.")
                return
            }
            val rect = setRect(found)
            val bpx = cropBoard(frame, rect)
            if (bpx == null) {
                setStatus("The board is partly off-screen. Scroll so it is fully visible and tap Learn again.")
                return
            }
            val res = Vision.learn(Vision.downscale(bpx, rect[2]))
            val learned = res.templates
            if (learned == null) {
                setStatus(res.error ?: "Couldn't recognise the starting position.")
            } else {
                templates = learned
                whiteAtBottom = res.whiteBottom
                prefs.edit().putString("tpl", learned.serialize()).putBoolean("whiteBottom", res.whiteBottom).apply()
                resetRequested = true
                setStatus("Learned! White is at the " + (if (res.whiteBottom) "bottom" else "top") + ". Now play.")
            }
            return
        }

        val tpl = templates
        if (tpl == null) {
            if (newFrame) setStatus("Open a game with the pieces in the START position, then tap Learn.")
            return
        }

        // make sure we know where the board is (re-detects by itself if it moved)
        var rect = boardRect
        var px: IntArray? = null
        if (rect != null) px = cropBoard(frame, rect)
        var ok = false
        if (rect != null && px != null) {
            ok = !newFrame || BoardFinder.score(px, rect[2], rect[2], 0, 0, rect[2], 4, 0.12f) >= 0.5f
        }
        if (!ok) {
            val now = SystemClock.uptimeMillis()
            // a lost or failed board is re-detected quickly; a healthy one only now and then
            val interval = if (stablePos == null || failCount > 0) 1200L else 3000L
            if (now - lastDetect > interval) {
                lastDetect = now
                val found = detectBoard(frame)
                if (found != null) {
                    rect = setRect(found)
                    px = cropBoard(frame, rect)
                    reprocess = true
                }
            }
        }
        if (rect == null || px == null) {
            if (newFrame) setStatus("Looking for the chess board on screen… (tap Save once to retry at once)")
            return
        }

        if (newFrame || reprocess) {
            reprocess = false
            val small = Vision.downscale(px, rect[2])
            val obs = Vision.readPosition(small, tpl, whiteAtBottom, stablePos)
            val tNow = SystemClock.uptimeMillis()
            if ((obs == null || (Chess.placement(obs) != Chess.START && startLike(obs))) && tNow - lastLearnTry > 1500) {
                // maybe a new piece set / board theme: if the start position is on screen, learn it automatically
                lastLearnTry = tNow
                val res = Vision.learn(small)
                val learned = res.templates
                if (learned != null) {
                    templates = learned
                    whiteAtBottom = res.whiteBottom
                    prefs.edit().putString("tpl", learned.serialize()).putBoolean("whiteBottom", res.whiteBottom).apply()
                    resetRequested = true
                    setStatus("Recognised the start position and learned this board automatically.")
                    return
                }
            }
            if (obs != null && Chess.placement(obs) != Chess.START && startLike(obs)) {
                // maybe we're playing the other colour now: if reading it flipped gives the start position, flip
                val alt = Vision.readPosition(small, tpl, !whiteAtBottom, stablePos)
                if (alt != null && Chess.placement(alt) == Chess.START) {
                    whiteAtBottom = !whiteAtBottom
                    prefs.edit().putBoolean("whiteBottom", whiteAtBottom).apply()
                    resetRequested = true
                    return
                }
            }
            observed = obs
            if (obs == null) failCount++ else failCount = 0
            if (obs == null && (stableKey == null || failCount >= 4)) {
                clearArrow()
                setStatus("Can't read the board (" + Vision.lastProblem + "). Tap Save once: I'll retry at once and save a picture you can send me. If the pieces or board colours look different from before, go back to the start of a game and I'll relearn them.")
            }
        }

        if (turnFlipRequested) {
            turnFlipRequested = false
            tracker.blackToMove = !tracker.blackToMove
            clearArrow()
            if (stablePos != null) runEngine()
        }

        val obs = observed ?: return
        val key = Chess.placement(obs)
        if (key == stableKey) {
            pendingKey = null
            pendingCount = 0
            return
        }
        if (key == pendingKey) {
            pendingCount++
        } else {
            pendingKey = key
            pendingCount = 1
        }
        if (pendingCount >= 2) {
            stableKey = key
            stablePos = obs
            pendingKey = null
            pendingCount = 0
            tracker.update(obs, whiteAtBottom)
            clearArrow() // the old arrow belongs to the old position
            runEngine()
        }
    }

    /** Cycle Stockfish between full strength and a few friendlier Elo targets. */
    private fun cycleElo() {
        eloIdx = (eloIdx + 1) % eloSteps.size
        val v = eloSteps[eloIdx]
        // off the UI thread: setElo shares the engine's lock with a running analysis
        Thread { engine.setElo(v) }.start()
        setStatus("Stockfish strength: " + EngineSettings.label(v) + ". Tap Elo again to change it.")
        if (stablePos != null) Thread { runEngine() }.start()
    }

    private fun runEngine() {
        val pos = stablePos ?: return
        if (!engine.available()) {
            clearArrow()
            setStatus("Stockfish isn't inside this APK (libstockfish.so missing). Check the 'Download Stockfish' step of the build.")
            return
        }
        setStatus("Thinking…")
        val r = engine.analyze(tracker.fen(pos))
        if (r == null) {
            clearArrow()
            setStatus("The engine didn't answer. The position may be misread; try the Turn button.")
            return
        }
        showArrow(r.best)
        setStatus(describe(r, pos))
    }

    private fun describe(r: EngineResult, pos: CharArray): String {
        val black = tracker.blackToMove
        val side = if (black) "Black" else "White"
        val b = r.best
        if (b.length < 4 || b == "(none)") return "$side to move: no legal moves (game over?)"
        val from = (b[1] - '1') * 8 + (b[0] - 'a')
        val to = (b[3] - '1') * 8 + (b[2] - 'a')
        if (from !in 0..63 || to !in 0..63) return "$side to move\nBest: $b"
        val names = mapOf('p' to "Pawn", 'n' to "Knight", 'b' to "Bishop", 'r' to "Rook", 'q' to "Queen", 'k' to "King")
        val piece = pos[from].lowercaseChar()
        var move =
            if (piece == 'k' && abs(to % 8 - from % 8) == 2) {
                if (to % 8 > from % 8) "Castle kingside" else "Castle queenside"
            } else {
                (names[piece] ?: "Piece") + " " + b.substring(0, 2) + " → " + b.substring(2, 4)
            }
        if (pos[to] != '.') move += " (capture)"
        if (b.length > 4) move += " =" + b[4].uppercaseChar()

        val mate = r.mate
        val cp = r.cp
        val ev = if (mate != null) {
            val m = if (black) -mate else mate
            if (m > 0) "White mates in $m" else "Black mates in ${-m}"
        } else if (cp != null) {
            val v = (if (black) -cp else cp) / 100.0
            String.format(Locale.US, "%+.2f", v)
        } else "?"
        return "$side to move\nBest: $move  ($b)\nEval (White): $ev"
    }

    // ------------------------------------------------------------------ best-move arrow

    /**
     * The arrow is its own see-through window, so it can sit over the board without taking
     * touches. It is created under the control panel: if the board was only found after the
     * panel was added, the panel is put back on top so its buttons stay reachable.
     */
    private fun ensureArrowOverlay() {
        if (!arrowsOn) return
        val r = boardRect ?: return
        val existing = arrowView
        if (existing == null) {
            val v = ArrowOverlay(this)
            val lp = overlayParams(r[2], r[2])
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            lp.x = r[0]
            lp.y = r[1]
            lp.alpha = 1f
            try {
                wm.addView(v, lp)
                arrowView = v
            } catch (e: Exception) {
                return
            }
            arrowVisible = true
            if (arrowHasMove) v.setMove(arrowFrom, arrowTo, whiteAtBottom)
            val p = panel
            val plp = panelLp
            if (p != null && plp != null) {
                try {
                    wm.removeView(p)
                    wm.addView(p, plp)
                } catch (e: Exception) { }
            }
        } else {
            val lp = existing.layoutParams as? WindowManager.LayoutParams ?: return
            if (lp.width != r[2] || lp.height != r[2] || lp.x != r[0] || lp.y != r[1]) {
                lp.width = r[2]
                lp.height = r[2]
                lp.x = r[0]
                lp.y = r[1]
                try { wm.updateViewLayout(existing, lp) } catch (e: Exception) { }
            }
            if (arrowHasMove) existing.setOrientation(whiteAtBottom)
        }
    }

    private fun removeArrowOverlay() {
        val v = arrowView ?: return
        arrowView = null
        try { wm.removeView(v) } catch (e: Exception) { }
    }

    /** Draws the engine's move as an arrow; anything that is not a square pair clears it. */
    private fun showArrow(uci: String) {
        if (uci.length < 4 ||
            uci[0] !in 'a'..'h' || uci[1] !in '1'..'8' ||
            uci[2] !in 'a'..'h' || uci[3] !in '1'..'8'
        ) {
            clearArrow()
            return
        }
        val from = (uci[1] - '1') * 8 + (uci[0] - 'a')
        val to = (uci[3] - '1') * 8 + (uci[2] - 'a')
        if (from == to) {
            clearArrow()
            return
        }
        if (!arrowsOn) {
            clearArrow()
            return
        }
        arrowFrom = from
        arrowTo = to
        arrowHasMove = true
        handler.post {
            arrowView?.setMove(from, to, whiteAtBottom)
            setArrowWindowVisible(true)
        }
    }

    private fun clearArrow() {
        if (!arrowHasMove && arrowFrom == -1 && arrowTo == -1) return
        arrowFrom = -1
        arrowTo = -1
        arrowHasMove = false
        handler.post {
            arrowView?.clear()
            setArrowWindowVisible(true) // nothing to hide; an empty arrow draws nothing
        }
    }

    /** Alpha 0 on the window, so the next screenshot is the game with no arrow on it. */
    private fun hideArrowForCapture(): Long {
        if (arrowView == null || !arrowHasMove || !arrowVisible) return 0L
        val applied = CountDownLatch(1)
        handler.post {
            setArrowWindowVisible(false)
            applied.countDown()
        }
        try {
            applied.await(50, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        // the main thread did not get to it (busy?): do not take a frame that still has the arrow
        if (arrowVisible) return 0L
        return SystemClock.uptimeMillis()
    }

    private fun restoreArrowAfterCapture() {
        handler.post { if (arrowHasMove) setArrowWindowVisible(true) }
    }

    /** Must run on the main thread. */
    private fun setArrowWindowVisible(on: Boolean) {
        arrowVisible = on
        val v = arrowView ?: return
        val lp = v.layoutParams as? WindowManager.LayoutParams ?: return
        val alpha = if (on) 1f else 0f
        if (lp.alpha == alpha) return
        lp.alpha = alpha
        try { wm.updateViewLayout(v, lp) } catch (e: Exception) { }
    }

    // ------------------------------------------------------------------ overlay UI

    private fun setStatus(text: String) {
        handler.post { statusView?.text = text }
    }

    private fun overlayParams(w: Int, h: Int): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        return lp
    }

    private fun makeDraggable(v: View, lp: WindowManager.LayoutParams) {
        var sx = 0f
        var sy = 0f
        var ox = 0
        var oy = 0
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = ox + (e.rawX - sx).toInt()
                    lp.y = oy + (e.rawY - sy).toInt()
                    wm.updateViewLayout(v, lp)
                }
            }
            true
        }
    }

    private fun buildPanel() {
        val d = resources.displayMetrics.density
        val pad = (8 * d).toInt()
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(0xE6111111.toInt())
        root.setPadding(pad, pad, pad, pad)

        val status = TextView(this)
        status.setTextColor(Color.WHITE)
        status.textSize = 14f
        status.text = "Open your chess game so the whole board is visible. At the START position tap Learn. " +
            "That's it, the board is found automatically" +
            (if (arrowsOn) " and a green arrow points to the best move." else ".")
        statusView = status
        root.addView(status)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        fun addButton(label: String, action: () -> Unit) {
            val b = Button(this)
            b.text = label
            b.textSize = 11f
            b.isAllCaps = false
            b.setPadding(2, 0, 2, 0)
            b.setOnClickListener { action() }
            row.addView(b, LinearLayout.LayoutParams(0, (42 * d).toInt(), 1f))
        }
        addButton("Learn") { learnRequested = true; clearArrow(); setStatus("Learning…") }
        addButton("Flip") {
            whiteAtBottom = !whiteAtBottom
            prefs.edit().putBoolean("whiteBottom", whiteAtBottom).apply()
            clearArrow()
            resetRequested = true
            setStatus("Board flipped: White is now at the " + (if (whiteAtBottom) "bottom." else "top."))
        }
        addButton("Turn") { turnFlipRequested = true }
        addButton("Elo") { cycleElo() }
        addButton("Save") {
            saveRequested = true
            secure.forceNextGrab()
            setStatus("Saving a picture and retrying the board read…")
        }
        addButton("Stop") { stopSelf() }
        root.addView(row)

        if (EngineSettings.elo(this) != null) {
            setStatus("Stockfish strength: " + EngineSettings.label(EngineSettings.elo(this)))
        }

        val w = (screenW * 0.94f).toInt()
        val lp = overlayParams(w, WindowManager.LayoutParams.WRAP_CONTENT)
        lp.x = (screenW - w) / 2
        lp.y = (screenH - 250 * d).toInt()
        panelLp = lp
        // add the arrow first: a window added later sits on top, and the buttons must stay on top
        if (arrowsOn) ensureArrowOverlay()
        makeDraggable(root, lp)
        wm.addView(root, lp)
        panel = root

        if (templates != null) {
            setStatus("Piece set already learned. Open a game and play; the board is found automatically.")
        }
    }

    private fun toggleFrame() {
        val fv = frameView
        if (fv != null) {
            val loc = IntArray(2)
            fv.getLocationOnScreen(loc)
            val size = fv.width
            boardRect = intArrayOf(loc[0], loc[1], size)
            prefs.edit().putString("rect", "${loc[0]},${loc[1]},$size").apply()
            try { wm.removeView(fv) } catch (e: Exception) { }
            frameView = null
            frameFresh = false
            freshAfter = SystemClock.uptimeMillis() + 500
            resetRequested = true
            setStatus(
                if (templates == null) "Board locked. Put the pieces in the START position and tap Learn."
                else "Board locked. Analysis is automatic now."
            )
        } else {
            showFrame()
        }
    }

    private fun showFrame() {
        val d = resources.displayMetrics.density
        val r = boardRect
        val size = if (r != null) r[2] else (screenW * 0.92f).toInt()
        val lp = overlayParams(size, size)
        lp.x = if (r != null) r[0] else (screenW - size) / 2
        lp.y = if (r != null) r[1] else screenH / 4

        val paint = Paint()
        paint.color = Color.argb(210, 0, 255, 100)
        paint.strokeWidth = 3f
        paint.style = Paint.Style.STROKE

        val root = object : FrameLayout(this) {
            override fun onDraw(canvas: Canvas) {
                val w = width.toFloat()
                val h = height.toFloat()
                for (i in 0..8) {
                    canvas.drawLine(w * i / 8f, 0f, w * i / 8f, h, paint)
                    canvas.drawLine(0f, h * i / 8f, w, h * i / 8f, paint)
                }
            }
        }
        root.setWillNotDraw(false)
        makeDraggable(root, lp)

        val handle = View(this)
        handle.setBackgroundColor(0xCC00CC66.toInt())
        val hs = (48 * d).toInt()
        root.addView(handle, FrameLayout.LayoutParams(hs, hs, Gravity.BOTTOM or Gravity.END))
        var hx = 0f
        var hy = 0f
        var startSize = 0
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { hx = e.rawX; hy = e.rawY; startSize = lp.width }
                MotionEvent.ACTION_MOVE -> {
                    val grow = maxOf(e.rawX - hx, e.rawY - hy).toInt()
                    val ns = (startSize + grow).coerceIn((160 * d).toInt(), screenW)
                    lp.width = ns
                    lp.height = ns
                    wm.updateViewLayout(root, lp)
                }
            }
            true
        }

        wm.addView(root, lp)
        frameView = root
        setStatus("Drag the grid so it matches the 8x8 board exactly (corner square = resize). Tap Frame again to lock.")
    }

    override fun onDestroy() {
        scope.cancel()
        try { frameView?.let { wm.removeView(it) } } catch (e: Exception) { }
        try { arrowView?.let { wm.removeView(it) } } catch (e: Exception) { }
        arrowView = null
        try { panel?.let { wm.removeView(it) } } catch (e: Exception) { }
        try { vdisplay?.release() } catch (e: Exception) { }
        try { projection?.stop() } catch (e: Exception) { }
        try { reader?.close() } catch (e: Exception) { }
        engine.stop()
        lastFrame?.recycle()
        synchronized(secureLock) {
            secureFrame?.recycle()
            secureFrame = null
        }
        super.onDestroy()
    }
}
