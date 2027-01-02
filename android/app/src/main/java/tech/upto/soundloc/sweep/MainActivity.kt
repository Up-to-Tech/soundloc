package tech.upto.soundloc.sweep

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : Activity(), GLSurfaceView.Renderer, AudioCapture.Listener {
    private enum class St { PERMS, CHECK, NOMIC, CAL, READY, SWEEP, SOLVING, RESULT, BENCH, MIC, MARK, REPORT }
    private var st = St.PERMS

    private lateinit var gl: GLSurfaceView
    private lateinit var title: TextView
    private lateinit var sub: TextView
    private lateinit var meters: TextView
    private lateinit var report: TextView
    private lateinit var reportBox: ScrollView
    private lateinit var bA: Button
    private lateinit var bB: Button
    private lateinit var bC: Button
    private lateinit var bD: Button
    private lateinit var row2: LinearLayout
    // ---- test bench
    private var benchCase: Bench.Case? = null
    private val benchTruths = ArrayList<DoubleArray>()
    private val benchRuns = LinkedHashMap<String, MutableList<Bench.Run>>()
    private var micRows: List<Bench.MicRow> = emptyList()
    private var selfRows: List<Bench.SelfRow> = emptyList()
    /** Test bench mode: tests that need only this phone, or tests with a second device as the speaker. */
    private var oneDevice = true
    private fun benchCases() = Bench.CASES.filter { it.oneDevice == oneDevice }
    private var micStep = 0
    private val micTaus = LinkedHashMap<String, DoubleArray>()
    private val micCoh = LinkedHashMap<String, ArrayList<Double>>()
    private val micChoice = HashMap<String, AudioCapture.Choice>()
    private lateinit var marker: MarkerView
    private val others = ArrayList<MarkerView>()
    private lateinit var heat: HeatView
    @Volatile private var sources: List<SweepMath.Source> = emptyList()
    /** When each source was heard during the last sweep: one flag per 3 s. */
    @Volatile private var activity: List<List<Boolean>> = emptyList()
    @Volatile private var sweepT0 = 0L
    /** Sources from earlier sweeps in this camera session (world coordinates stay valid until the app restarts tracking). */
    class Remembered(var point: DoubleArray, var band: Int, var fit: Double, val first: Long, var last: Long, var seen: Int)
    private val memory = ArrayList<Remembered>()
    /** Live map: the last windows heard, wherever the phone is, and a moving average of where the sound comes from
     *  on a world grid (LN x LN cells of LC m around where the map started). */
    private val liveMeas = ArrayList<SweepMath.Meas>()
    private val LN = 48; private val LC = 0.2
    private var liveGrid = FloatArray(0); @Volatile private var liveOrigin: DoubleArray? = null
    private val liveLock = Any()
    @Volatile private var livePeaks: List<DoubleArray> = emptyList()
    @Volatile private var liveNote = ""
    @Volatile private var miniCentre: DoubleArray? = null
    /** What each live peak sounds like and where it is, refreshed with the live map. */
    @Volatile private var liveLabels: List<String> = emptyList()
    @Volatile private var orderDecided = false
    /** Echo handling: only the first 10.7 ms of each sound (before echoes arrive). */
    @Volatile private var echoFirst = false
    @Volatile private var prevTail = 0.0
    @Volatile private var onsets = 0
    @Volatile private var camLayer = true
    /** Where sound came from, accumulated over sweeps on the floor plane: 25 cm cells, fading by half every 10 min. */
    private val memCell = 0.25; private val memN = 64
    private var memGrid = FloatArray(0); private var memOrigin: DoubleArray? = null; private var memT = 0L
    @Volatile private var model: SweepMath.Model? = null
    @Volatile private var vpSnap: FloatArray? = null
    @Volatile private var camSnap: DoubleArray? = null
    private lateinit var spectrum: SpectrumView
    private var bandLo = 200.0
    private var bandHi = 8000.0
    @Volatile private var following = false
    private val bg = BackgroundRenderer()
    private val lines = Lines()
    @Volatile private var guideFrame: GuideGeometry.Frame? = null
    @Volatile private var guideT0 = 0L
    private lateinit var ill: Illustration
    private lateinit var live: LiveSweepView
    private lateinit var mapView: MapView
    private lateinit var miniMap: MapView
    private lateinit var srcView: SourcesView
    @Volatile private var cards: List<SourcesView.Card> = emptyList()
    private lateinit var miniChip: Button
    private var miniOn = false
    @Volatile private var miniBusy = false
    private var mapOpen = false
    /** Floors (false) and walls (true) found by ARCore, as world points; refreshed about once a second. */
    @Volatile private var planesSnap: List<Pair<Boolean, List<DoubleArray>>> = emptyList()
    private var lastPlanes = 0L
    @Volatile private var camFwdSnap: DoubleArray? = null
    @Volatile private var sweepStartCam: DoubleArray? = null
    @Volatile private var movedFar = false
    private val levels = ArrayList<Double>()
    @Volatile private var jumps = 0
    private var lastCam: DoubleArray? = null
    private var lastCamT = 0L
    private fun illCompact(on: Boolean) {
        ill.layoutParams = if (on) FrameLayout.LayoutParams(dp(220f).toInt(), dp(154f).toInt(), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(210f).toInt(), dp(8f).toInt(), 0) }
                           else FrameLayout.LayoutParams(dp(330f).toInt(), dp(231f).toInt(), Gravity.CENTER)
    }

    private var session: Session? = null
    private var installRequested = false
    private lateinit var audio: AudioCapture
    private var choice: AudioCapture.Choice? = null
    private var reportLines: List<String> = emptyList()

    private var spacing = 0.15
    private var offset = 0.0
    // Direction from the channel-0 mic to the channel-1 mic in the device frame, and where it came from.
    private var axisDevice = doubleArrayOf(0.0, 1.0, 0.0)
    private var geometry = "assumed: channel 0 bottom, channel 1 top"
    private var calibrated = false
    private var posVector: DoubleArray? = null
    private var posAny: DoubleArray? = null
    /** Effective spacing from the self-test (paths around the body), metres; null until measured. */
    private var selfSpacing: Double? = null
    private val calTaus = ArrayList<Double>()

    private class Pose(val t: Long, val pos: DoubleArray, val axis: DoubleArray, val cam: DoubleArray = DoubleArray(3), val q: FloatArray = FloatArray(4))
    private val sweepPoses = ArrayList<Pose>()
    private val poses = ArrayList<Pose>()
    private val meas = ArrayList<SweepMath.Meas>()
    @Volatile private var result: SweepMath.Result? = null
    @Volatile private var level = -120.0
    @Volatile private var tracking = false
    @Volatile private var trackReason: String? = null
    private var frameClockIsBoot: Boolean? = null
    private var lastUi = 0L

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    // ------------------------------------------------------------------ UI
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        audio = AudioCapture(this).also { it.listener = this }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(11, 15, 20)) }
        gl = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true; setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0); setRenderer(this@MainActivity); renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        root.addView(gl, FrameLayout.LayoutParams(-1, -1))
        ill = Illustration(this).apply { visibility = View.GONE }
        root.addView(ill, FrameLayout.LayoutParams(dp(330f).toInt(), dp(231f).toInt(), Gravity.CENTER))
        live = LiveSweepView(this).apply { visibility = View.GONE }
        root.addView(live, FrameLayout.LayoutParams(dp(330f).toInt(), dp(187f).toInt(), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { setMargins(0, 0, 0, dp(250f).toInt()) })
        heat = HeatView(this).apply { visibility = View.GONE }
        srcView = SourcesView(this).apply { visibility = View.GONE; setOnClickListener { visibility = View.GONE } }
        mapView = MapView(this).apply { visibility = View.GONE
            setOnClickListener { mapOpen = false; visibility = View.GONE }
            setOnLongClickListener { forget(); true } }
        miniOn = getSharedPreferences("sweep", MODE_PRIVATE).getBoolean("minimap", true)
        miniMap = MapView(this).apply { compact = true; visibility = View.GONE
            setOnClickListener { mapOpen = true; mapView.visibility = View.VISIBLE }
            setOnLongClickListener { setMini(false); true } }
        miniChip = button(false).apply { text = "Mini-map"; textSize = 14f; visibility = View.GONE; setOnClickListener { setMini(true) } }
        root.addView(heat, FrameLayout.LayoutParams(-1, -1))
        root.addView(mapView, FrameLayout.LayoutParams(-1, -1).apply { setMargins(0, dp(150f).toInt(), 0, dp(150f).toInt()) })
        root.addView(srcView, FrameLayout.LayoutParams(-1, -1).apply { setMargins(0, 0, 0, dp(150f).toInt()) })
        root.addView(miniMap, FrameLayout.LayoutParams(dp(125f).toInt(), dp(125f).toInt(), Gravity.TOP or Gravity.START).apply { setMargins(dp(8f).toInt(), dp(290f).toInt(), 0, 0) })
        root.addView(miniChip, FrameLayout.LayoutParams(-2, dp(44f).toInt(), Gravity.TOP or Gravity.START).apply { setMargins(dp(8f).toInt(), dp(290f).toInt(), 0, 0) })
        gl.post(miniTick); gl.post(camTick)
        repeat(4) { val o = MarkerView(this, Color.rgb(255, 214, 102)).apply { visibility = View.GONE }; others.add(o); root.addView(o, FrameLayout.LayoutParams(dp(200f).toInt(), dp(90f).toInt())) }
        marker = MarkerView(this).apply { visibility = View.GONE }
        root.addView(marker, FrameLayout.LayoutParams(dp(200f).toInt(), dp(90f).toInt()))
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(18f).toInt(), dp(36f).toInt(), dp(18f).toInt(), dp(14f).toInt())
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.argb(220, 0, 0, 0), Color.argb(0, 0, 0, 0)))
        }
        title = text(24f, true); sub = text(16f, false); meters = text(14f, false)
        top.addView(title); top.addView(sub); top.addView(meters)
        report = text(13f, false).apply { typeface = Typeface.MONOSPACE }
        reportBox = ScrollView(this).apply { addView(report); visibility = View.GONE }
        top.addView(reportBox, LinearLayout.LayoutParams(-1, dp(320f).toInt()))
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(12f).toInt(), dp(12f).toInt(), dp(12f).toInt(), dp(36f).toInt())
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Color.argb(220, 0, 0, 0), Color.argb(0, 0, 0, 0)))
        }
        bA = button(true); bB = button(false); bC = button(false); bD = button(false)
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8f).toInt(), 0, 0) }
        for ((row, bs) in listOf(row1 to listOf(bA, bB), row2 to listOf(bC, bD)))
            for (b in bs) row.addView(b, LinearLayout.LayoutParams(0, dp(56f).toInt(), 1f).apply { setMargins(dp(4f).toInt(), 0, dp(4f).toInt(), 0) })
        bottom.addView(row1); bottom.addView(row2)
        val bottomBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        spectrum = SpectrumView(this) { lo, hi -> bandLo = lo; bandHi = hi; spectrum.label = bandText() }.apply { visibility = View.GONE; label = "All sounds, 0.2–8 kHz · tap a band to focus on one sound" }
        bottomBox.addView(spectrum, LinearLayout.LayoutParams(-1, dp(96f).toInt()).apply { setMargins(dp(12f).toInt(), 0, dp(12f).toInt(), 0) })
        bottomBox.addView(bottom)
        root.addView(bottomBox, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
        val p = getSharedPreferences("sweep", MODE_PRIVATE)
        if (p.getInt("version", 0) < 4) p.edit().clear().putInt("version", 4).apply()   // calibrations from 0.1-0.3 may be wrong
        spacing = p.getFloat("spacing", 0.15f).toDouble(); offset = p.getFloat("offset", 0f).toDouble()
        calibrated = p.getBoolean("calibrated", false)
        echoFirst = p.getBoolean("echoFirst", false); camLayer = p.getBoolean("camLayer", true)
        if (p.contains("selfSpacing")) selfSpacing = p.getFloat("selfSpacing", 0.15f).toDouble()
        if (calibrated) geometry = "finger snaps: ${"%.1f".format(abs(spacing) * 100)} cm along the long axis"
        show(St.PERMS)
    }

    private fun text(sp: Float, bold: Boolean) = TextView(this).apply {
        setTextColor(Color.WHITE); textSize = sp; if (bold) setTypeface(typeface, Typeface.BOLD)
        setShadowLayer(4f, 0f, 1f, Color.BLACK); setPadding(0, dp(4f).toInt(), 0, 0)
    }

    private fun button(primary: Boolean) = Button(this).apply {
        isAllCaps = false; textSize = 16f
        setTextColor(if (primary) Color.rgb(17, 17, 17) else Color.WHITE)
        background = GradientDrawable().apply { cornerRadius = dp(12f); setColor(if (primary) Color.rgb(255, 138, 76) else Color.rgb(20, 27, 36)); setStroke(dp(1f).toInt(), Color.rgb(60, 72, 90)) }
    }

    private fun buttons(vararg b: Pair<String, (() -> Unit)?>) {
        val all = listOf(bA, bB, bC, bD)
        for ((i, btn) in all.withIndex()) {
            val d = b.getOrNull(i)
            if (d == null) { btn.visibility = View.GONE; continue }
            btn.visibility = View.VISIBLE; btn.text = d.first; btn.isEnabled = d.second != null
            btn.alpha = if (d.second != null) 1f else 0.45f
            btn.setOnClickListener { d.second?.invoke() }
        }
        row2.visibility = if (b.size > 2) View.VISIBLE else View.GONE
    }

    private fun bandText() = if (bandLo <= 200.0 && bandHi <= 8000.0 && bandHi >= 7999.0) "All sounds, 0.2–8 kHz · tap a band to focus on one sound"
        else "Focused on ${khz(bandLo)}–${khz(bandHi)} kHz · long-press for all sounds"
    private fun khz(f: Double) = if (f < 1000) "%.2f".format(f / 1000) else "%.1f".format(f / 1000)

    private fun show(s: St) {
        st = s; following = false
        illCompact(false)
        live.visibility = if (s == St.SWEEP) View.VISIBLE else View.GONE
        when (s) {
            St.READY -> ill.set(Illustration.Scene.SWEEP, listOf("Move like this: about 1 m wide,", "rolling and tipping the phone"))
            St.SWEEP -> if (benchCase?.id == "knock") { illCompact(true); ill.set(Illustration.Scene.KNOCK) } else ill.set(Illustration.Scene.NONE)
            else -> ill.set(Illustration.Scene.NONE)
        }
        spectrum.visibility = if (s == St.READY || s == St.SWEEP) View.VISIBLE else View.GONE
        audio.events = s == St.SWEEP
        reportBox.visibility = if (s == St.CHECK || s == St.NOMIC || s == St.MIC || s == St.REPORT) View.VISIBLE else View.GONE
        audio.snapping = s == St.CAL
        audio.sweeping = s == St.SWEEP
        audio.live = s == St.READY || s == St.SWEEP || s == St.RESULT
        if (s != St.RESULT) { marker.visibility = View.GONE; others.forEach { it.visibility = View.GONE }; heat.visibility = View.GONE; mapView.visibility = View.GONE; mapOpen = false; srcView.visibility = View.GONE }
        when (s) {
            St.PERMS -> { title.text = appVersion(); sub.text = "Finds a steady sound (a hum, a whine, a fan, a beeper) while you wave the phone. It needs the camera and the microphone."
                meters.text = ""; buttons("Allow camera and microphone" to { askPerms() }) }
            St.CHECK -> { title.text = "Checking the microphones"; sub.text = "Keep the phone still for a few seconds."; meters.text = ""; buttons() }
            St.NOMIC -> { title.text = "No two separate microphones found"; sub.text = "This phone did not give the app its top and bottom mics as two channels. Share the report so the app can be adapted."
                buttons("Share the report" to { share(reportLines.joinToString("\n")) }, "Check again" to { runCheck() }) }
            St.CAL -> { calTaus.clear(); calStep(); meters.text = "" }
            St.READY -> { title.text = "Point the camera at the area"
                sub.text = "Live: move the phone slowly; red rings on the camera and the map show where sound comes from and what it sounds like. For a precise answer over time, press Start sweep, wave the phone in a big figure of eight about a metre wide, then Full analysis."
                benchCase = null
                buttons("Start sweep" to { newSweep() }, "Test bench" to { show(St.BENCH) },
                    "Mic report" to { showMicReport() },
                    "Settings…" to { settings() }) }
            St.BENCH -> { benchCase = null; title.text = "Test bench · " + if (oneDevice) "one device" else "two devices"
                sub.text = (if (oneDevice) "Only this phone: its own speakers, your knuckle and the sounds already in the room.\n1. Mic self-test with the phone's speakers\n2. Knock and household-sound tests, about 3 runs each\n3. Report card"
                            else "A second device plays the test sounds: up-to-tech.github.io/soundloc/sweep/testsounds\n1. Mic physics test (also calibrates)\n2. Standard cases, about 3 runs each\n3. Report card") + "\nBack returns to the main screen."
                meters.text = (if (oneDevice) "Mic self-test: " + (if (selfRows.isEmpty()) "not run" else if (selfRows.any { it.physical }) "physical ✓" else "not physical ✗")
                               else "Mic physics: " + (if (micRows.isEmpty()) "not run" else if (Bench.bestMic(micRows) != null) "physical ✓" else "not physical ✗")) + "\n" +
                    benchCases().joinToString("\n") { c -> val rs = benchRuns[c.id].orEmpty(); "${c.title}: " + (if (rs.isEmpty()) "not run" else "${rs.size} run(s), ${rs.count { Bench.passed(c, it) }} pass") }
                val next = benchCases().firstOrNull { benchRuns[it.id].orEmpty().size < 3 } ?: benchCases()[0]
                buttons((if (oneDevice) "1 · Mic self-test" else "1 · Mic physics test") to { if (oneDevice) startSelfTest() else startMicTest() },
                    "2 · ${next.title}" to { startCase(next) }, "3 · Report card" to { show(St.REPORT) },
                    (if (oneDevice) "Switch to two devices" else "Switch to one device") to { oneDevice = !oneDevice; show(St.BENCH) }) }
            St.MIC -> {}
            St.MARK -> {}
            St.REPORT -> { title.text = "Report card"; sub.text = ""; meters.text = ""
                val lines = Bench.report("", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}", micRows, benchRuns, audio.ultrasoundNote, selfRows).drop(1)
                report.text = lines.joinToString("\n")
                buttons("Share report" to { share(lines.joinToString("\n")) }, "Back" to { show(St.BENCH) }) }
            St.SWEEP -> { title.text = "Follow the orange figure of eight"; sub.text = "Move the phone like the white ghost phone: about a metre wide, rolling and tipping it. Your path shows in blue."
                buttons("Full analysis" to null, "Cancel" to { show(St.READY) }) }
            St.SOLVING -> { title.text = "Locating…"; sub.text = "Mapping every sound source: a few seconds."
                buttons("Cancel" to { locateGen++; audio.rawOn = false; show(St.READY) }, "New sweep" to { locateGen++; newSweep() }) }
            St.RESULT -> {}
        }
    }

    /** "SoundLoc Sweep 0.4.1 (build 5)": first line of everything shared, so each report names the app version. */
    private fun appVersion(): String = try {
        val i = packageManager.getPackageInfo(packageName, 0)
        "SoundLoc Sweep ${i.versionName} (build ${if (android.os.Build.VERSION.SDK_INT >= 28) i.longVersionCode else @Suppress("DEPRECATION") i.versionCode.toLong()})"
    } catch (e: Exception) { "SoundLoc Sweep (version unknown)" }

    private fun share(t: String) {
        val text = appVersion() + "\n" + t
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }, "Share"))
    }

    // ------------------------------------------------------------------ permissions and AR
    private fun askPerms() = requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
    private fun hasPerms() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) {
        if (!hasPerms()) { sub.text = "Both are needed: the camera tracks where the phone is, the microphones hear the sound." }
        else startAr()
    }

    override fun onResume() { super.onResume(); startAr() }

    private var arRunning = false
    private fun startAr() {
        if (!hasPerms() || arRunning) return
        if (session == null) {
            try {
                when (ArCoreApk.getInstance().requestInstall(this, !installRequested)) {
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> { installRequested = true; return }
                    else -> {}
                }
                session = Session(this).also { s ->
                    s.configure(Config(s).apply { updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE; focusMode = Config.FocusMode.AUTO; lightEstimationMode = Config.LightEstimationMode.DISABLED
                        planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL })
                }
            } catch (e: Exception) { title.text = "AR is not available"; sub.text = "ARCore could not start: ${e.message}"; return }
        }
        try { session?.resume() } catch (e: Exception) { sub.text = "Camera unavailable: ${e.message}"; return }
        gl.onResume(); arRunning = true
        if (st == St.PERMS) runCheck() else choice?.let { audio.start(it) }
    }

    @Deprecated("Back from the test bench screens returns to the main screen")
    override fun onBackPressed() {
        when (st) {
            St.BENCH, St.REPORT -> show(St.READY)
            St.MIC, St.MARK -> show(St.BENCH)
            St.RESULT -> if (benchCase != null) show(St.BENCH) else show(St.READY)
            St.SWEEP -> show(if (benchCase != null) St.BENCH else St.READY)
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    override fun onPause() {
        super.onPause(); arRunning = false; audio.stop(); gl.onPause(); session?.pause()
    }

    override fun onDestroy() { super.onDestroy(); winExec.shutdownNow(); layerExec.shutdownNow(); session?.close(); session = null }

    private fun runCheck() {
        show(St.CHECK); report.text = ""
        thread {
            val (c, lines) = audio.check { line -> runOnUiThread { report.append(line + "\n") } }
            reportLines = lines
            runOnUiThread {
                report.text = lines.joinToString("\n")
                if (c == null) { show(St.NOMIC); return@runOnUiThread }
                choice = c; audio.start(c)
                gl.postDelayed({
                    posVector = audio.pairVector; posAny = audio.pairAny
                    reportLines = reportLines + listOf("while streaming:") + audio.activeReport.map { "    $it" }
                    val p = getSharedPreferences("sweep", MODE_PRIVATE)
                    if (p.getString("calFor", "") == "${c.sourceName}|${c.deviceName}") { useGeometry(); show(St.READY) } else show(St.CAL)
                    sub.text = "Using ${c.sourceName}, ${c.deviceName}. " + sub.text
                }, 600)
            }
        }
    }

    private fun showMicReport() {
        show(St.CHECK); report.text = reportLines.joinToString("\n"); title.text = "Microphone report"
        sub.text = "Using ${choice?.sourceName}, ${choice?.deviceName}" + if (audio.stereoChoices.size > 1) ". Next mic source tries the others (${audio.stereoChoices.size} work)." else "."
        buttons("Back" to { show(St.READY) }, "Share" to { share(reportLines.joinToString("\n")) },
            "Next mic source" to { nextSource() })
    }

    /** Cycle through the sources that gave two channels; calibration is per source. */
    private fun nextSource() {
        val all = audio.stereoChoices; if (all.isEmpty()) return
        val i = all.indexOfFirst { it.sourceName == choice?.sourceName && it.deviceName == choice?.deviceName }
        val c = all[(i + 1) % all.size]; choice = c; audio.start(c)
        val p = getSharedPreferences("sweep", MODE_PRIVATE)
        calibrated = p.getString("calFor", "") == "${c.sourceName}|${c.deviceName}" && p.getBoolean("calibrated", false)
        gl.postDelayed({ posVector = audio.pairVector; posAny = audio.pairAny ?: posAny; useGeometry(); showMicReport()
            sub.text = "Now using ${c.sourceName}, ${c.deviceName}. " + sub.text }, 600)
    }

    /** Decide the mic pair's direction and spacing from the mic positions and the finger snaps. */
    private fun useGeometry(): String {
        val pv = posVector
        if (pv != null) {
            val d = SweepMath.norm(pv); val u = SweepMath.unit(pv)
            // Snaps above then below measure the pair's projection on the long axis: sp = d * u_y.
            if (calibrated && abs(u[1]) > 0.5 && Math.signum(spacing) != Math.signum(u[1])) {
                axisDevice = doubleArrayOf(0.0, 1.0, 0.0); geometry = "finger snaps (mic positions disagreed: snaps trusted)"
                return "The mic positions and your snaps disagree on which mic is on top; using the snaps."
            }
            axisDevice = u; spacing = d
            geometry = "mic positions: ${"%.1f".format(d * 100)} cm, direction x ${"%.2f".format(u[0])} y ${"%.2f".format(u[1])} z ${"%.2f".format(u[2])}" +
                if (calibrated) ", confirmed by snaps" else ", not checked by snaps"
            return "Mics ${"%.1f".format(d * 100)} cm apart" + if (calibrated) ", snaps agree ✓." else "."
        }
        val pa = posAny
        if (pa != null && calibrated && abs(pa[1]) > 0.03) {
            // Positions known but not which channel is which (processed channels): the snaps give the order,
            // and the spacing they measure tells whether the channels behave like the two physical mics.
            val d = if (Math.signum(pa[1]) == Math.signum(spacing)) pa else SweepMath.scl(pa, -1.0)
            val expected = abs(d[1]); val measured = abs(spacing)
            // snaps from the ends reach the far mic around the body: longer than the straight spacing (S26: 19.6 vs 14.0 cm)
            if (measured > expected - 0.015 && measured < expected + 0.08) {
                axisDevice = SweepMath.unit(d); spacing = measured
                geometry = "direction from the mic positions, order and effective spacing ${"%.1f".format(measured * 100)} cm from the snaps (straight spacing ${"%.1f".format(expected * 100)} cm; sound goes around the body)"
                return "Mics measured: ${"%.1f".format(measured * 100)} cm effective spacing ✓."
            }
            axisDevice = doubleArrayOf(0.0, 1.0, 0.0)
            geometry = "WARNING snaps ${"%.1f".format(measured * 100)} cm, mic positions ${"%.1f".format(expected * 100)} cm: outside the expected range"
            return "Warning: your snaps measured ${"%.1f".format(measured * 100)} cm between the mics; ${"%.1f".format(expected * 100)} to ${"%.1f".format(expected * 100 + 8)} cm was expected. Measure again, snapping close to the very top and bottom edges, in line with the phone."
        }
        if (pa != null && !calibrated) {
            axisDevice = SweepMath.unit(pa); spacing = selfSpacing ?: SweepMath.norm(pa); offset = 0.0
            geometry = "direction from the mic positions, spacing ${"%.1f".format(spacing * 100)} cm (${if (selfSpacing != null) "effective, from the self-test" else "straight"}); mic order decided by the sweep"
            return "Mics ${"%.1f".format(spacing * 100)} cm apart; the sweep will decide which is which."
        }
        axisDevice = doubleArrayOf(0.0, 1.0, 0.0)
        if (!calibrated) { spacing = 0.15; offset = 0.0 }
        geometry = if (calibrated) "finger snaps: ${"%.1f".format(abs(spacing) * 100)} cm along the long axis" else "assumed: channel 0 bottom, channel 1 top"
        return if (calibrated) "Mics measured: ${"%.1f".format(abs(spacing) * 100)} cm apart." else ""
    }

    // ------------------------------------------------------------------ audio callbacks
    override fun onLevel(db: Double) { level = db; if (audio.sweeping) synchronized(levels) { if (levels.size < 20000) levels.add(db) } }

    override fun onSpectrum(db: FloatArray, fs: Int) { runOnUiThread { spectrum.update(db, fs) } }

    // ---- calibration, paced by the user: tap, then snap; the loudest sound in the next 3 s counts
    @Volatile private var calUntil = 0L
    @Volatile private var calBest = Double.NaN
    @Volatile private var calBestE = 0.0
    private val calNames = listOf("above the top", "above the top", "below the bottom", "below the bottom")
    private fun calAgain(k: Int) = if (k % 2 == 1) " (second time)" else ""
    private fun calStep() {
        val k = calTaus.size
        if (k == 0) {
            title.text = "Measure the mics"
            sub.text = "Easiest: put the phone flat on a table, media volume up, and tap Automatic. It plays clicks through its own speakers and listens (about 6 s). Or measure with finger snaps, or skip: the app then decides from your sweep."
            ill.set(Illustration.Scene.SELF, listOf("Flat on the table, volume up, do not touch it"))
            buttons("Automatic" to { speakerCal() }, "Finger snaps" to { snapStep() }, "Skip" to { skipCal() })
            return
        }
        snapStep()
    }
    private fun skipCal() {
        calibrated = false; choice?.let { c -> getSharedPreferences("sweep", MODE_PRIVATE).edit().putString("calFor", "${c.sourceName}|${c.deviceName}").apply() }
        useGeometry(); show(St.READY)
    }
    /** The phone's own speakers as the calibration source: the self-test lags give the effective spacing. */
    private fun speakerCal() {
        val c = choice ?: return
        title.text = "Listening to its own clicks: do not touch the phone"; buttons()
        thread {
            audio.stop()
            val a = audio.selfTest(c, left = true); runOnUiThread { ill.progress = 0.5f }
            val b = audio.selfTest(c, left = false)
            val row = Bench.SelfRow("${c.sourceName}, ${c.deviceName}", a, b)
            runOnUiThread {
                audio.start(c); ill.progress = 1f
                if (row.physical) {
                    val sp = if (row.strong) (abs(row.aCm) + abs(row.bCm)) / 200 else abs(row.aCm) / 100
                    selfSpacing = sp; calibrated = false
                    getSharedPreferences("sweep", MODE_PRIVATE).edit().putFloat("selfSpacing", sp.toFloat()).putBoolean("calibrated", false)
                        .putString("calFor", "${c.sourceName}|${c.deviceName}").apply()
                    gl.postDelayed({ posVector = audio.pairVector; posAny = audio.pairAny ?: posAny; val note = useGeometry(); show(St.READY)
                        sub.text = "Mics measured with the phone's speaker: ${"%.1f".format(sp * 100)} cm effective spacing ✓ (${row.line()}). $note " + sub.text }, 600)
                } else {
                    title.text = "The automatic measurement did not work"
                    sub.text = (if (a.isEmpty() && b.isEmpty()) "No clicks were heard: turn the media volume up." else "The clicks did not give a clear delay between the mics (${row.line()}). Try Next mic source in the mic report, or finger snaps.")
                    buttons("Try again" to { speakerCal() }, "Finger snaps" to { snapStep() }, "Skip" to { skipCal() })
                }
            }
        }
    }
    private fun snapStep() {
        val k = calTaus.size
        title.text = "Finger snaps (${k}/4)"
        sub.text = "Hold the phone upright. Tap the button, then snap your fingers about 10 cm ${calNames[k]} of the phone${calAgain(k)}, in line with it."
        ill.set(if (k < 2) Illustration.Scene.SNAP_TOP else Illustration.Scene.SNAP_BOTTOM, listOf("Snap ${k + 1} of 4"))
        buttons("Tap, then snap ${calNames[k]}" to { startCalWindow() }, "Skip" to { skipCal() })
    }
    private fun startCalWindow() {
        calBest = Double.NaN; calBestE = 0.0; calUntil = SystemClock.elapsedRealtime() + 3000
        title.text = "Snap now, ${calNames[calTaus.size]}${calAgain(calTaus.size)}"; buttons()
        val start = SystemClock.uptimeMillis()
        val tick = object : Runnable { override fun run() { val p = (SystemClock.uptimeMillis() - start) / 3000f; if (p < 1f && st == St.CAL) { ill.progress = p; gl.postDelayed(this, 80) } } }
        gl.post(tick)
        gl.postDelayed({
            calUntil = 0L
            if (calBest.isNaN()) { snapStep(); sub.text = "No snap heard. Try again, a little louder. " + sub.text; return@postDelayed }
            calTaus.add(calBest)
            if (calTaus.size < 4) { snapStep(); return@postDelayed }
            finishCal()
        }, 3000)
    }

    override fun onSnap(a: DoubleArray, b: DoubleArray, na: DoubleArray, nb: DoubleArray, onsetNanos: Long) {
        val tau = SweepMath.snapTdoa(a, b, na, nb, audio.fs.toDouble())
        if (st == St.CAL) {
            if (SystemClock.elapsedRealtime() < calUntil) { val e = a.sumOf { it * it } + b.sumOf { it * it }; if (e > calBestE) { calBestE = e; calBest = tau } }
            return
        }
        if (audio.sweeping) {
            // A click, knock or scratch during the sweep: its first arrival, before any echo, gives a clean cone.
            val p = nearestPose(onsetNanos) ?: return
            val c = orderSign * SweepMath.C * (tau - offset) / spacing
            if (sweepT0 == 0L) sweepT0 = onsetNanos
            if (abs(c) <= 1.05) synchronized(meas) { meas.add(SweepMath.Meas(p.pos, p.axis, listOf(SweepMath.Cand(c.coerceIn(-1.0, 1.0), 1.0)), 1.0, (onsetNanos - sweepT0) / 1e9)) }
            clicks++
            return
        }
    }

    private fun finishCal() {
        val top = (calTaus[0] + calTaus[1]) / 2; val bot = (calTaus[2] + calTaus[3]) / 2
        val sp = SweepMath.C * (top - bot) / 2; val off = (top + bot) / 2
        val agree = abs(calTaus[0] - calTaus[1]) * SweepMath.C < 0.03 && abs(calTaus[2] - calTaus[3]) * SweepMath.C < 0.03
        if (abs(sp) < 0.04 || abs(sp) > 0.3 || !agree) {
            calTaus.clear(); title.text = "That did not work"
            sub.text = if (abs(sp) < 0.005 && agree) "Measured ${"%.1f".format(sp * 100)} cm: both channels got exactly the same sound, so the snaps were drowned in noise or this mic source (${choice?.sourceName}) copies one mic to both channels. Use Automatic (the phone's own speaker), or skip."
                       else "Measured ${"%.1f".format(sp * 100)} cm${if (!agree) ", and the two snaps on one side disagree" else ""}. Snap close to the very edge, in line with the phone, or use Automatic."
            buttons("Automatic" to { speakerCal() }, "Snaps again" to { snapStep() }, "Skip" to { skipCal() }); return
        }
        spacing = sp; offset = off; calibrated = true
        val c = choice!!
        getSharedPreferences("sweep", MODE_PRIVATE).edit().putFloat("spacing", sp.toFloat()).putFloat("offset", off.toFloat())
            .putBoolean("calibrated", true).putString("calFor", "${c.sourceName}|${c.deviceName}").apply()
        val note = useGeometry()
        show(St.READY); sub.text = note + " " + sub.text
    }

    @Volatile private var clicks = 0
    /** -1 when the sweep found the mics the other way round; applied to every new measurement. */
    @Volatile private var orderSign = 1.0
    private fun nearestPose(t: Long): Pose? {
        val p = synchronized(poses) { poses.minByOrNull { abs(it.t - t) } } ?: return null
        return if (abs(p.t - t) > 150_000_000L) null else p
    }

    /** Windows are worked out on their own thread, in order, so the audio thread only records (and never falls behind). */
    private val winExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "windows").apply { priority = Thread.NORM_PRIORITY + 1 } }
    private val winQueued = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var winDropped = 0

    override fun onWindow(x0: DoubleArray, x1: DoubleArray, centreNanos: Long) {
        // a slow phone: drop a window rather than fall further and further behind
        if (winQueued.get() > 8) { winDropped++; return }
        winQueued.incrementAndGet()
        winExec.execute { try { processWindow(x0, x1, centreNanos) } catch (e: Exception) { android.util.Log.w("SoundLoc", "window", e) } finally { winQueued.decrementAndGet() } }
    }

    private fun processWindow(x0: DoubleArray, x1: DoubleArray, centreNanos: Long) {
        val p = nearestPose(centreNanos) ?: return
        val fs = audio.fs.toDouble()
        val picked = !(bandLo <= 200.0 && bandHi in 7999.0..8001.0)
        var a0 = x0; var a1 = x1
        if (echoFirst) {
            // only the start of a sound: it comes straight from the source, before the echoes (simulated hidden source: 43 -> 96 % right)
            val seg = SweepMath.onsetSegment(x0, x1, prevTail, 512 * audio.fs / 48000)
            prevTail = SweepMath.tailEnergy(x0, x1)
            if (seg == null) return
            a0 = seg.first; a1 = seg.second; if (audio.sweeping) onsets++
        }
        val (raw, q) = if (picked) SweepMath.bandCandidates(a0, a1, fs, spacing, offset, listOf(bandLo to bandHi), listOf(-1), k = 3)
                       else SweepMath.bandCandidates(a0, a1, fs, spacing, offset, SweepMath.BANDS, SweepMath.BANDS.indices.toList())
        val cands = raw.map { SweepMath.Cand(it.cos * orderSign, it.w, it.band) }
        // what this window sounds like (the whole window, whatever the echo setting), for the sources' signatures, live and after Locate
        val sig = Signature.window(x0, x1, fs)
        synchronized(liveMeas) { liveMeas.add(SweepMath.Meas(p.pos, p.axis, cands, q, 0.0, sig)); if (liveMeas.size > 400) liveMeas.subList(0, 100).clear() }
        if (!audio.sweeping) return
        if (sweepT0 == 0L) sweepT0 = centreNanos
        synchronized(meas) { meas.add(SweepMath.Meas(p.pos, p.axis, cands, q, (centreNanos - sweepT0) / 1e9, sig)) }
    }

    // ------------------------------------------------------------------ sweep
    private fun newSweep() {
        synchronized(meas) { meas.clear() }; synchronized(poses) { poses.clear() }; result = null; resultVol = null; clicks = 0; orderSign = 1.0; sweepT0 = 0L; onsets = 0
        guideFrame = null; guideT0 = SystemClock.uptimeMillis(); live.reset(); jumps = 0; lastCam = null
        sweepStartCam = null; movedFar = false; synchronized(levels) { levels.clear() }
        audio.rawReset(); synchronized(sweepPoses) { sweepPoses.clear() }; audio.rawOn = true
        show(St.SWEEP)
    }

    private fun coverage(): Triple<Double, Double, Int> {
        val m = synchronized(meas) { ArrayList(meas) }
        if (m.size < 2) return Triple(0.0, 0.0, m.size)
        val lo = doubleArrayOf(1e9, 1e9, 1e9); val hi = doubleArrayOf(-1e9, -1e9, -1e9); var mean = doubleArrayOf(0.0, 0.0, 0.0)
        for (x in m) { for (k in 0..2) { lo[k] = min(lo[k], x.pos[k]); hi[k] = max(hi[k], x.pos[k]) }; mean = SweepMath.add(mean, x.axis) }
        mean = SweepMath.unit(mean); var tilt = 0.0
        for (x in m) tilt = max(tilt, acos((x.axis[0] * mean[0] + x.axis[1] * mean[1] + x.axis[2] * mean[2]).coerceIn(-1.0, 1.0)))
        return Triple(SweepMath.norm(SweepMath.sub(hi, lo)), Math.toDegrees(2 * tilt), m.size)
    }

    private fun sweepUi() {
        val (w, t, n) = coverage(); val secs = n * 4096.0 / audio.fs
        fun bar(v: Double, goal: Double) = if (v >= goal) "✓" else "${(v / goal * 100).roundToInt()}%"
        meters.text = "Width ${"%.1f".format(w)} m ${bar(w, 0.8)}   Tilt ${t.roundToInt()}° ${bar(t, 40.0)}   Listened ${secs.roundToInt()} s ${bar(secs, 8.0)}\n" +
            "Sound level ${level.roundToInt()} dB" + (if (clicks > 0) "   ·   $clicks clicks heard" else "") + (if (echoFirst) "   ·   first sound only: $onsets starts" else "") + (trackReason?.let { "\nTracking lost: $it" } ?: "")
        val unstable = jumps > 3 || w > 1.8 || movedFar
        live.warning = if (movedFar) "You are moving (in a vehicle?): stay in one place" else trackReason?.let { "Tracking lost: $it" }
            ?: if (unstable) "Tracking unstable: more light, move slower, aim at a still scene" else null
        val lt = liveText(); if (lt.isNotEmpty()) meters.text = meters.text.toString() + "\n" + lt
        if (unstable) meters.text = meters.text.toString() + "\nTracking unstable (${jumps} jumps): results will be wrong. Aim the camera at a nearby, still, textured scene; not through a window or in a moving car."
        val ready = w >= 0.5 && t >= 25 && n >= 60
        if (n > 20 && !ready) {
            if (w < 0.5) { title.text = "Wider"; sub.text = "Move the phone further left and right, and up and down." }
            else if (t < 25) { title.text = "Tilt the phone more"; sub.text = "Roll it sideways and tip it forward and back while you sweep." }
        } else if (ready) { title.text = "Good: press Full analysis"; sub.text = "Or keep sweeping a little longer for a tighter result." }
        buttons("Full analysis" to (if (ready) ({ locate() }) else null), "Cancel" to { show(St.READY) })
    }

    @Volatile private var locateGen = 0
    private fun locate() {
        show(St.SOLVING); audio.rawOn = false
        val gen = ++locateGen
        val t0 = SystemClock.uptimeMillis()
        fun step(text: String) = runOnUiThread { if (gen == locateGen) sub.text = "$text (${(SystemClock.uptimeMillis() - t0) / 1000} s)" }
        val ticker = object : Runnable { override fun run() { if (gen == locateGen && st == St.SOLVING) { meters.text = "Working… ${(SystemClock.uptimeMillis() - t0) / 1000} s"; gl.postDelayed(this, 500) } } }
        gl.post(ticker)
        val m = synchronized(meas) { ArrayList(meas) }
        val thin = if (m.size <= 300) m else List(300) { m[it * m.size / 300] }
        thread { try { locateWork(gen, thin, ::step) } catch (e: Throwable) {
            runOnUiThread { if (gen != locateGen) return@runOnUiThread
                st = St.RESULT; title.text = "Locating failed"; sub.text = "${e.javaClass.simpleName}: ${e.message ?: ""}. Please share this screen."
                buttons("New sweep" to { newSweep() }, "Share" to { share("SoundLoc Sweep locate error: $e\n" + e.stackTrace.take(8).joinToString("\n")) }) } } }
    }

    private fun locateWork(gen: Int, thin: List<SweepMath.Meas>, step: (String) -> Unit) {
        run {
            step("1 of 3 · overall direction and mic order")
            val r = if (calibrated) SweepMath.solve(thin, spacing, centreOffset = 0.0) else SweepMath.solveEitherOrder(thin, spacing, 0.0)
            if (r != null && r.flipped) {
                // keep the order the sweep chose for Follow and Sweep more: swap what is stored and what comes next
                synchronized(meas) { val sw = SweepMath.swapped(meas); meas.clear(); meas.addAll(sw) }
                synchronized(liveMeas) { val sw = SweepMath.swapped(liveMeas); liveMeas.clear(); liveMeas.addAll(sw) }
                orderSign = -orderSign
            }
            val used = if (r != null && r.flipped) SweepMath.swapped(thin) else thin
            val atEdge = r != null && r.distance > 7.0
            if (gen != locateGen) return
            step("2 of 3 · every source, over the whole sweep and over time")
            // sounds that come and go: sources found in parts of the sweep, kept where they are not already found (both searches side by side)
            var timed: List<SweepMath.TimedSource> = emptyList()
            val tt = Thread { timed = if (r != null) SweepMath.findSourcesOverTime(used, spacing, cancelled = { gen != locateGen }) else emptyList() }.also { it.start() }
            val whole = if (r != null) SweepMath.findSources(used, spacing) else emptyList()
            tt.join()
            if (gen != locateGen) return
            step("3 of 3 · when each source was heard")
            val ctr = r?.centre ?: doubleArrayOf(0.0, 0.0, 0.0)
            fun samePlace(a: DoubleArray, b: DoubleArray): Boolean { val u = SweepMath.unit(SweepMath.sub(a, ctr)); val v = SweepMath.unit(SweepMath.sub(b, ctr))
                return SweepMath.norm(SweepMath.sub(a, b)) < 0.5 || u[0] * v[0] + u[1] * v[1] + u[2] * v[2] > cos(Math.toRadians(12.0)) }
            val srcs = (whole + timed.map { it.src }.filter { t -> whole.none { samePlace(it.point, t.point) } }).take(5).let { l ->
                val top = l.maxOfOrNull { it.fit } ?: 1.0; l.map { it.copy(strength = it.fit / top) } }
            val acts = srcs.map { SweepMath.activity(used, it.point, spacing) }
            // what each source sounds like: the windows that fit it and no other, against the windows that fit none
            // band by band: sources playing at once share windows, rarely bands (simulated hiss + rumble: each gets its own)
            val masks = Signature.attributeBands(used, srcs.map { it.point }, spacing)
            val mainsHz = Signature.mainsFor(java.util.Locale.getDefault().country)
            val sigs = srcs.indices.map { j ->
                val share = acts.getOrNull(j)?.let { a -> if (a.isEmpty()) 1.0 else a.count { it }.toDouble() / a.size } ?: 1.0
                Signature.buildFor(j, used, masks, share)?.let { Pair(it, Signature.classify(it, mainsHz)) }
            }
            val mdl = if (r != null) SweepMath.Model(used, spacing) else null
            // diagnostics: are the channel timings physical?  Coherence and where the best cones fall
            val qs = used.map { it.q }.sorted(); val medQ = if (qs.isEmpty()) 0.0 else qs[qs.size / 2]
            val p75 = if (qs.isEmpty()) 0.0 else qs[qs.size * 3 / 4]; val goodWin = used.count { it.q >= 0.3 }
            val tops = used.mapNotNull { m -> m.cands.maxByOrNull { it.w }?.cos }
            val edge = if (tops.isEmpty()) 0.0 else tops.count { abs(it) > 0.9 }.toDouble() / tops.size
            val mid = if (tops.isEmpty()) 0.0 else tops.count { abs(it) < 0.1 }.toDouble() / tops.size
            runOnUiThread {
                if (gen != locateGen) return@runOnUiThread
                sources = srcs; model = mdl; activity = acts
                val echoes = echoNotes(srcs)
                val camNow = camSnap; val fwdNow = camFwdSnap
                val floorY = planesSnap.filter { !it.first && it.second.size > 2 }.minOfOrNull { q -> q.second.sumOf { it[1] } / q.second.size }
                fun whereOf(x: SweepMath.Source) = if (camNow != null && fwdNow != null) Signature.whereText(x.point, camNow, fwdNow, floorY)
                    else "%.1f m from the sweep".format(SweepMath.norm(SweepMath.sub(x.point, r?.centre ?: x.point)))
                fun whatOf(i: Int) = sigs.getOrNull(i)?.second?.label ?: bandName(srcs[i].band)
                cards = srcs.mapIndexed { i, x -> val sw = sigs.getOrNull(i)
                    SourcesView.Card(i + 1, x.band, sw?.second?.label ?: "not enough of its own sound to tell", sw?.second?.confidence ?: 0.0,
                        sw?.second?.examples ?: "", whereOf(x), sw?.second?.facts ?: bandName(x.band), sw?.first?.excess, acts.getOrNull(i) ?: emptyList(), echoes.getOrNull(i)) }
                result = if (r != null && srcs.isNotEmpty()) r.copy(point = srcs[0].point) else if (atEdge) null else r; st = St.RESULT
                val atEdge = atEdge && srcs.isEmpty()
                if (r == null) { title.text = "Not enough sound heard"; sub.text = "Make sure the sound keeps playing, then sweep again." }
                else {
                    title.text = when { r.ambiguity > 0.8 -> "Two places fit: sweep again, wider and with more tilt"
                        r.distance > 1.4 -> "Direction found: walk towards the marker"
                        r.spread > 0.3 -> "Found, roughly: sweep again for a tighter fix"; else -> "Found" }
                    sub.text = if (r.ambiguity > 0.8) "The sweep fits two places about equally. Sweep again: wider, rolling and tipping the phone more, with the sound in front of you."
                               else if (r.distance > 1.4) "Beyond about 1.5 m echoes blur the distance but the direction holds. From about 1 m away, press New sweep for the exact spot."
                               else "Uncertainty about ±${max(2, (r.spread * 100).roundToInt())} cm. Walk round it: the marker stays on the spot."
                }
                if (srcs.size > 1 && r != null) {
                    title.text = "${srcs.size} sound sources found"
                    sub.text = srcs.mapIndexed { i, x -> "${i + 1} · ${whatOf(i)} · ${whereOf(x)} · ${timeline(acts.getOrNull(i))}${echoes.getOrNull(i)?.let { " · $it" } ?: ""}" }.joinToString("\n") +
                        "\nThe strip shows when each was heard (one mark per 3 s). Map: every source, this sweep and earlier ones."
                }
                if (r != null && srcs.size == 1) sub.text = sub.text.toString() + "\nSounds like: ${whatOf(0)} · ${whereOf(srcs[0])}\nHeard: " + timeline(acts.getOrNull(0))
                if (r != null && srcs.isEmpty() && atEdge) {
                    title.text = "Direction only, no exact spot"
                    sub.text = "The sweep narrows the sound down to a line, not a spot: the red band on the mini-map (one side of you or the other). Walk a few steps along it and sweep again, wider and with more tilt; or pick a higher band in the strip if the sound has one (a hum under 700 Hz is hard)."
                }
                // intermittent sounds (crackling fire, voices, snoring) leave most windows empty: judge on the clear ones and the clicks
                val weak = goodWin < 12 && clicks < 6 && timed.isEmpty()
                // one mic copied to both channels: no delay ever, near-perfect agreement (0.13.1 on the S26: "mic, back", 226 of 226 windows)
                val copied = mid > 0.8 && medQ > 0.7
                if (r != null && orderMarginOk(r)) orderDecided = true
                if (copied) {
                    title.text = "This mic source copies one mic to both channels"
                    sub.text = "${choice?.sourceName}, ${choice?.deviceName}: the delay between the channels was 0 in ${(mid * 100).roundToInt()}% of the windows, so no direction can be found. Switch mic source, then sweep again."
                    sources = emptyList(); result = null
                    choice?.let { c -> audio.stereoChoices = audio.stereoChoices.filter { it != c } }
                } else if (movedFar) {
                    title.text = "You moved too far during the sweep"
                    sub.text = "The phone travelled more than 4 m (in a vehicle?). The method needs you, the phone's surroundings and the sound to stay in one place."
                    sources = emptyList(); result = null
                } else if (weak && r != null) {
                    title.text = "Signal too weak or too diffuse"
                    sub.text = "Only $goodWin clear moments and $clicks clicks (12 moments or 6 clicks needed). Sweep longer while the sound happens, come closer, tap its band in the strip, or try another mic source (Mic report → Next mic source)."
                    sources = emptyList(); result = null
                }
                // the camera overlay only when there is a source to point at; the line alone is clearer on the map
                if (r != null && !movedFar && !weak && !copied && srcs.isEmpty()) { if (benchCase == null) remember(srcs, mdl, r.centre) }
                if (r != null && !movedFar && !weak && !copied && srcs.isNotEmpty()) { heat.visibility = View.VISIBLE; startHeat(); if (benchCase == null) remember(srcs, mdl, r.centre) }
                val bc = benchCase
                if (bc != null) { benchResult(bc, r, srcs); return@runOnUiThread }
                meters.text = ""
                val sourceLines = if (r == null) emptyList() else srcs.mapIndexed { i, x -> "source ${i + 1}: ${"%.2f".format(SweepMath.norm(SweepMath.sub(x.point, r.centre)))} m from the sweep, ${bandName(x.band)} (${(x.bandShare * 100).roundToInt()}% of its support), strength ${(x.strength * 100).roundToInt()}%, fit ${"%.2f".format(x.fit)}${if (whole.none { samePlace(it.point, x.point) }) " (found in part of the sweep)" else ""}, heard ${timeline(acts.getOrNull(i))}${echoes.getOrNull(i)?.let { ", $it" } ?: ""}" +
                    (sigs.getOrNull(i)?.let { (sg, w) -> "\n    sounds like: ${w.label} (${(w.confidence * 100).roundToInt()}%; ${w.facts}; ${sg.windows} windows of its own); where: ${whereOf(x)}" } ?: "\n    not enough of its own sound to tell what it is") } +
                    listOf("found over the whole sweep ${whole.size}, in parts of it ${timed.size}; remembered from earlier sweeps ${memory.size}")
                val lv = synchronized(levels) { levels.sorted() }; val medL = if (lv.isEmpty()) Double.NaN else lv[lv.size / 2]
                val diag = "diagnostics: coherence median ${"%.2f".format(medQ)}, 75th percentile ${"%.2f".format(p75)}, clear windows $goodWin of ${used.size}; median level ${"%.0f".format(medL)} dB${if (movedFar) "; MOVED more than 4 m" else ""}; best cone at the ends (|cos|>0.9) ${(edge * 100).roundToInt()}% of windows, broadside (|cos|<0.1) ${(mid * 100).roundToInt()}%; clicks $clicks; echoes ${if (echoFirst) "first sound only, $onsets starts" else "whole sound"}; band ${if (bandLo <= 200.0 && bandHi in 7999.0..8001.0) "all" else "${bandLo.roundToInt()}-${bandHi.roundToInt()} Hz"}"
                val summary = { (listOf(r?.let { "SoundLoc Sweep result: ${"%.2f".format(it.distance)} m from the sweep, ±${(it.spread * 100).roundToInt()} cm, ${it.used} windows, ambiguity ${"%.2f".format(it.ambiguity)}" } ?: "SoundLoc Sweep: no result",
                    "mics: ${choice?.sourceName}, ${choice?.deviceName}; spacing ${"%.1f".format(spacing * 100)} cm, offset ${"%.1f".format(offset * 1e6)} µs",
                    "geometry: $geometry" + (r?.let { if (calibrated) "" else "; mic order from the sweep: ${if (it.flipped) "swapped" else "as listed"}, margin ${"%.2f".format(it.orderMargin)}" } ?: ""), "camera clock: ${if (frameClockIsBoot == true) "frame timestamps" else "update time"}", diag) + sourceLines + audio.activeReport).joinToString("\n") }
                val more = { st = St.SWEEP; audio.sweeping = true; audio.events = true; result = null; marker.visibility = View.GONE; spectrum.visibility = View.VISIBLE; title.text = "Keep sweeping"; sub.text = "New windows are added to the earlier ones." }
                val moreMenu = { moreMenu(summary, { exportRun(null, r, srcs) }, more) }
                if (copied) buttons("Switch mic source" to { nextSource(); show(St.READY) }, "More…" to moreMenu)
                else if (r == null || result == null) buttons("New sweep" to { newSweep() }, "Map" to { toggleMap(r) }, "Sweep more" to more, "More…" to moreMenu)
                else buttons("Follow" to { startFollow() }, "Sources" to { srcView.cards = cards; srcView.visibility = View.VISIBLE }, "New sweep" to { newSweep() }, "More…" to moreMenu)
            }
        }
    }

    /** Follow mode: keep listening while you walk in; every second, refine the marker from the last ~6 s. */
    private fun startFollow() {
        following = true; audio.sweeping = true; audio.events = true; live.visibility = View.VISIBLE
        title.text = "Following: walk towards the marker"; sub.text = "Keep the sound playing and keep moving the phone a little, left and right. The marker tightens as you get closer."
        buttons("Stop following" to { following = false; audio.sweeping = false; audio.events = false; title.text = "Stopped following"; buttons("Follow" to { startFollow() }, "New sweep" to { newSweep() }) }, "New sweep" to { newSweep() })
        val tick = object : Runnable { override fun run() {
            if (!following || st != St.RESULT) return
            val cur = result ?: return
            val recent = synchronized(meas) { meas.takeLast(70) }
            thread {
                val r = SweepMath.refine(recent, spacing, cur.point)
                runOnUiThread {
                    if (!following) return@runOnUiThread
                    if (r != null) { result = r; sub.text = "Following · ±${max(1, (r.spread * 100).roundToInt())} cm · keep moving the phone a little" }
                    else sub.text = "Following · move the phone a little more, left and right"
                    gl.postDelayed(this, 1000)
                }
            }
        } }
        gl.postDelayed(tick, 1000)
    }

    // ------------------------------------------------------------------ test bench: mic physics
    private val micPoses = listOf(
        "Point the TOP of the phone at the speaker, 30 to 50 cm away, in line with it.",
        "Point the BOTTOM of the phone at the speaker, same distance, in line with it.",
        "Hold the phone upright with its SCREEN facing the speaker, same distance.")

    private fun startMicTest() {
        micStep = 0; micTaus.clear(); micCoh.clear(); micChoice.clear(); micRows = emptyList()
        show(St.MIC); report.text = ""; micStepUi()
    }

    private fun micStepUi() {
        val n = max(1, audio.stereoChoices.size)
        title.text = "Mic physics test ${micStep + 1}/3"
        sub.text = "Play Noise on the speaker. ${micPoses[micStep]} Then tap Measure and hold still for about ${(n * 1.7).roundToInt()} s while each mic source is measured."
        meters.text = ""
        ill.set(listOf(Illustration.Scene.MIC_TOP, Illustration.Scene.MIC_BOTTOM, Illustration.Scene.MIC_SCREEN)[micStep], listOf("Speaker playing Noise, phone held still"))
        buttons("Measure" to { measureMicPose() }, "Cancel" to { choice?.let { audio.start(it) }; show(St.BENCH) })
    }

    private fun measureMicPose() {
        title.text = "Measuring: hold still"; buttons()
        val step = micStep
        thread {
            audio.stop()
            val cands = audio.stereoChoices.ifEmpty { listOfNotNull(choice) }
            for ((i, c) in cands.withIndex()) {
                val key = "${c.sourceName}, ${c.deviceName}" + if (c.rate > 48000) ", 96 kHz" else ""
                runOnUiThread { ill.progress = i.toFloat() / cands.size }
                val rec = audio.record(c, 1.5) ?: continue
                val (tau, coh) = SweepMath.tdoaMedian(rec.first, rec.second, c.rate.toDouble())
                micTaus.getOrPut(key) { DoubleArray(3) { Double.NaN } }[step] = tau
                micCoh.getOrPut(key) { ArrayList() }.add(coh); micChoice[key] = c
                runOnUiThread { report.append("pose ${step + 1}, $key: ${"%.1f".format(tau * 1e6)} µs, coherence ${"%.2f".format(coh)}\n") }
            }
            runOnUiThread {
                micStep++
                if (micStep < 3) { choice?.let { audio.start(it) }; micStepUi() } else finishMic()
            }
        }
    }

    private fun finishMic() {
        ill.set(Illustration.Scene.NONE)
        val expected = posAny?.let { abs(it[1]) * 100 }
        micRows = micTaus.filter { e -> e.value.none { it.isNaN() } }.map { (k, t) ->
            Bench.MicRow(k, t[0], t[1], t[2], Bench.median(micCoh[k].orEmpty()), expected) }
        val best = Bench.bestMic(micRows)
        report.text = micRows.joinToString("\n") { it.line() }
        if (best != null) {
            val c = micChoice[best.name]!!
            choice = c; spacing = best.spacingCm / 100; offset = best.offsetUs / 1e6; calibrated = true
            getSharedPreferences("sweep", MODE_PRIVATE).edit().putFloat("spacing", spacing.toFloat()).putFloat("offset", offset.toFloat())
                .putBoolean("calibrated", true).putString("calFor", "${c.sourceName}|${c.deviceName}").apply()
            audio.start(c)
            gl.postDelayed({ posVector = audio.pairVector; posAny = audio.pairAny ?: posAny; useGeometry() }, 600)
            title.text = "Timing is physical ✓"
            sub.text = "Using ${best.name}: mics ${"%.1f".format(abs(best.spacingCm))} cm apart, now calibrated. Next: the standard cases."
        } else {
            choice?.let { audio.start(it) }
            title.text = "No source gives physical timing ✗"
            sub.text = "With its built-in mics, this phone cannot measure where sounds come from. An external two-mic accessory would be needed."
        }
        buttons("Back to tests" to { show(St.BENCH) }, "Share" to { share((listOf("Mic physics test") + micRows.map { it.line() } + report.text.lines()).joinToString("\n")) })
    }

    // ------------------------------------------------------------------ test bench: mic self-test (one device)
    private fun startSelfTest() {
        selfRows = emptyList(); show(St.MIC); report.text = ""
        val n = max(1, audio.stereoChoices.size)
        title.text = "Mic self-test"
        sub.text = "Turn the media volume up. Put the phone on a table, screen up, in a quiet room, and do not touch it. The phone plays clicks through its bottom speaker, then its top speaker, about ${(n * 6.5).roundToInt()} s in all."
        meters.text = ""
        ill.set(Illustration.Scene.SELF, listOf("Flat on the table, volume up, do not touch it"))
        buttons("Run" to { runSelfTest() }, "Cancel" to { show(St.BENCH) })
    }

    private fun runSelfTest() {
        title.text = "Listening to its own clicks: do not touch the phone"; buttons()
        thread {
            audio.stop()
            val rows = ArrayList<Bench.SelfRow>()
            val all = audio.stereoChoices.ifEmpty { listOfNotNull(choice) }
            for ((i, c) in all.withIndex()) {
                val key = "${c.sourceName}, ${c.deviceName}" + if (c.rate > 48000) ", 96 kHz" else ""
                runOnUiThread { ill.progress = (2f * i) / (2 * all.size) }
                val a = audio.selfTest(c, left = true)
                runOnUiThread { ill.progress = (2f * i + 1) / (2 * all.size) }
                val b = audio.selfTest(c, left = false)
                val row = Bench.SelfRow(key, a, b); rows.add(row)
                runOnUiThread { report.append(row.line() + "\n") }
            }
            runOnUiThread {
                selfRows = rows; choice?.let { audio.start(it) }; ill.set(Illustration.Scene.NONE)
                // the chosen source's lags give the effective spacing (sound goes around the body)
                val mine = choice?.let { c -> rows.firstOrNull { it.strong && it.name.startsWith("${c.sourceName}, ${c.deviceName}") } }
                if (mine != null) { selfSpacing = (abs(mine.aCm) + abs(mine.bCm)) / 200; if (!calibrated) useGeometry() }
                val ok = rows.filter { it.physical }
                title.text = if (ok.any { it.strong }) "Timing is physical ✓" else if (ok.isNotEmpty()) "Timing looks physical (one speaker only)" else "No source gives physical timing ✗"
                sub.text = when {
                    ok.isNotEmpty() -> "Sources that work: " + ok.joinToString("; ") { it.name } + ". Next: the knock and household tests."
                    rows.all { it.tauA.isEmpty() && it.tauB.isEmpty() } -> "No clicks were heard: turn the media volume up and try again."
                    else -> "With its built-in mics, this phone does not give two separate mic signals to apps. An external two-mic accessory would be needed."
                }
                buttons("Back to tests" to { show(St.BENCH) }, "Run again" to { startSelfTest() },
                    "Share" to { share((listOf("Mic self-test (phone's own speakers)") + rows.map { it.line() }).joinToString("\n")) })
            }
        }
    }

    // ------------------------------------------------------------------ test bench: standard cases
    private fun startCase(c: Bench.Case) {
        benchCase = c; benchTruths.clear(); show(St.MARK); markUi()
    }

    private fun markUi() {
        val c = benchCase ?: return
        title.text = "${c.title}: mark the ${c.target}" + if (c.sources > 1) " (${benchTruths.size + 1} of ${c.sources})" else ""
        sub.text = "${c.howTo} Hold the phone so its camera touches the ${c.target}, then tap Mark. Moving the phone slowly first helps tracking."
        meters.text = ""
        ill.set(Illustration.Scene.MARK, emptyList(), c.target)
        buttons("Mark: camera at the ${c.target}" to { mark() }, "Cancel" to { show(St.BENCH) })
    }

    private fun mark() {
        val c = benchCase ?: return
        val cam = camSnap
        if (cam == null || !tracking) { sub.text = "Tracking is not ready: move the phone slowly over a textured surface, then try again."; return }
        benchTruths.add(cam.copyOf())
        if (benchTruths.size < c.sources) { markUi(); return }
        stepBackUi()
    }

    private fun stepBackUi() {
        val c = benchCase ?: return
        show(St.MARK)
        if (c.id == "knock") ill.set(Illustration.Scene.KNOCK) else ill.set(Illustration.Scene.STEPBACK, emptyList(), c.target, c.distance)
        if (c.id == "knock") {
            title.text = "${c.title}: hold the phone 40 to 70 cm from the spot"
            sub.text = "Hold the phone in one hand, camera towards the spot. Tap Start sweep, then knock on the spot twice a second with the other hand while slowly moving the phone left and right, up and down, for about 10 s. Then Locate."
        } else {
            title.text = "${c.title}: step back to about ${"%.1f".format(c.distance)} m"
            sub.text = "Stand on the green ring around the ${c.target}${if (c.sources > 1) "s" else ""} and face it. Keep the sound going, tap Start sweep and follow the orange figure of eight with the phone."
        }
        meters.text = ""
        buttons("Start sweep" to { newSweep() }, "Mark again" to { startCase(c) }, "Cancel" to { show(St.BENCH) })
    }

    private fun benchResult(c: Bench.Case, r: SweepMath.Result?, srcs: List<SweepMath.Source>) {
        if (r == null) {
            title.text = "${c.title}: no result"; sub.text = "Not enough sound heard. Check the volume, then repeat."
            buttons("Repeat" to { stepBackUi() }, "Tests" to { show(St.BENCH) }); return
        }
        val found = if (srcs.isNotEmpty()) srcs.map { it.point } else listOf(r.point)
        val run = Bench.score(benchTruths, found, r.centre, r.spread * 100, r.orderMargin)
        benchRuns.getOrPut(c.id) { ArrayList() }.add(run)
        val ok = Bench.passed(c, run); val n = benchRuns[c.id]!!.size
        title.text = "${c.title}: " + (if (run.errCm.isInfinite()) "missed" else "${"%.0f".format(run.errCm)} cm, ${"%.1f".format(run.dirDeg)}°") + " → " + if (ok) "PASS" else "FAIL"
        sub.text = "Pass mark: " + (if (c.byDirection) "direction ≤ ${c.passDeg.roundToInt()}°" else "≤ ${c.passCm.roundToInt()} cm") +
            (if (c.simCm.isNaN()) "" else "; simulated ${"%.0f".format(c.simCm)} cm, ${"%.1f".format(c.simDeg)}°") + ". Run $n, about 3 recommended." +
            (if (!calibrated) " Mic order from the sweep, margin ${"%.2f".format(r.orderMargin)}." else "")
        val next = benchCases().firstOrNull { benchRuns[it.id].orEmpty().size < 3 } ?: c
        buttons("Repeat" to { stepBackUi() }, "Next: ${next.title}" to { startCase(next) },
            "Save raw data" to { exportRun(c, r, srcs) }, "Tests" to { show(St.BENCH) })
    }

    /** Zip the last sweep's raw audio, poses and settings, and share it (see ExportWriter). */
    private fun exportRun(c: Bench.Case?, r: SweepMath.Result?, srcs: List<SweepMath.Source>) {
        val (samples, times) = audio.rawSnapshot()
        if (samples.isEmpty()) { sub.text = "No raw data recorded for this sweep."; return }
        val rows = synchronized(sweepPoses) { sweepPoses.map { ExportWriter.PoseRow(it.t, it.pos, it.axis, it.cam, it.q) } }
        val meta = ExportWriter.json(mapOf(
            "format" to 1, "app" to appVersion(), "phone" to "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
            "android" to android.os.Build.VERSION.RELEASE, "source" to choice?.sourceName, "device" to choice?.deviceName, "fs" to audio.fs,
            "window" to 4096 * audio.fs / 48000, "spacing" to spacing, "offset" to offset, "axis_device" to axisDevice, "calibrated" to calibrated,
            "geometry" to geometry, "order_sign" to orderSign, "band" to listOf(bandLo, bandHi), "centre_offset_device" to listOf(0.0, -0.06, 0.0),
            "case" to c?.id, "truths" to benchTruths.map { it.toList() }, "result" to r?.point?.toList(), "result_centre" to r?.centre?.toList(),
            "order_margin" to r?.orderMargin, "flipped" to r?.flipped, "sources" to srcs.map { mapOf("point" to it.point.toList(), "band" to it.band, "strength" to it.strength) },
            "mic_rows" to micRows.map { it.line() }, "active_mics" to audio.activeReport))
        val f = java.io.File(cacheDir, "exports/soundloc-${c?.id ?: "sweep"}-${System.currentTimeMillis()}.zip")
        thread {
            try {
                ExportWriter.write(f, samples, audio.fs, times, rows, meta)
                val uri = ExportProvider.uri(this, f)
                val shareIt = { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"; putExtra(Intent.EXTRA_STREAM, uri); putExtra(Intent.EXTRA_TEXT, appVersion() + " raw data, " + (c?.title ?: "sweep"))
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }, "Share raw data")) }
                // a copy in Downloads/SoundLoc (Android 10 and later need no permission for that)
                var saved: String? = null
                if (android.os.Build.VERSION.SDK_INT >= 29) try {
                    val cv = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, f.name); put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/SoundLoc") }
                    val du = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    if (du != null) { contentResolver.openOutputStream(du)?.use { out -> f.inputStream().use { it.copyTo(out) } }; saved = "Downloads/SoundLoc/${f.name}" }
                } catch (e: Exception) { saved = null }
                runOnUiThread {
                    if (saved != null) android.app.AlertDialog.Builder(this).setTitle("Raw data saved")
                        .setMessage("Saved in $saved (${f.length() / 1024} KB). Open it from the Files app, or share it now.")
                        .setPositiveButton("Share") { _, _ -> shareIt() }.setNegativeButton("OK", null).show()
                    else shareIt()
                }
            } catch (e: Exception) { runOnUiThread { sub.text = "Could not save: ${e.message}" } }
        }
    }


    /** Scale fits so that only spots standing out from the rest light up: 0 at the median, 1 at the best. */
    private fun contrast(v: FloatArray, best: Double) {
        if (v.isEmpty()) return
        val med = v.sorted()[v.size / 2]; val top = maxOf(v.maxOrNull() ?: 0f, best.toFloat())
        for (i in v.indices) v[i] = if (top - med < 0.05f || top < SweepMath.MIN_FIT) 0f else ((v[i] - med) / (top - med)).coerceIn(0f, 1f)
    }

    /** The sweep's frame (the way you faced at the start), or one built from where the camera looks now. */
    private fun mapFrame(): GuideGeometry.Frame? {
        val F = guideFrame ?: camSnap?.let { c -> val f = camFwdSnap ?: doubleArrayOf(0.0, 0.0, -1.0); GuideGeometry.frame(c, doubleArrayOf(-f[0], -f[1], -f[2])) } ?: return null
        // turn the map so the room's walls run along the screen edges: up is the wall closest to the way you faced
        val ra = roomAngle() ?: return F
        val fa = Math.atan2(F.fwd[2], F.fwd[0])
        var best = ra; var bd = 9.0
        for (k in 0..3) { val a = ra + k * Math.PI / 2; val d = abs(Math.IEEEremainder(fa - a, 2 * Math.PI)); if (d < bd) { bd = d; best = a } }
        return GuideGeometry.frame(F.c, doubleArrayOf(-cos(best), 0.0, -kotlin.math.sin(best)))
    }

    /** Everything the map shows around [centre], with a probability layer from [m] when given (n x n cells over +-[rh] m). */
    private fun mapData(centre: DoubleArray, F: GuideGeometry.Frame, m: SweepMath.Model?, srcList: List<SweepMath.Source>, note: String,
                        n: Int = 40, rh: Double = 4.0, heights: DoubleArray = doubleArrayOf(-0.5, 0.0, 0.5)): MapView.Data {
        fun uv(p: DoubleArray): DoubleArray { val d = SweepMath.sub(p, centre); return doubleArrayOf(d[0] * F.right[0] + d[1] * F.right[1] + d[2] * F.right[2], d[0] * F.fwd[0] + d[1] * F.fwd[1] + d[2] * F.fwd[2]) }
        val path = synchronized(poses) { poses.map { uv(it.pos) } }
        val you = camSnap?.let { c -> val f = camFwdSnap ?: F.fwd; val a = uv(c); doubleArrayOf(a[0], a[1], Math.atan2(f[0] * F.right[0] + f[2] * F.right[2], f[0] * F.fwd[0] + f[2] * F.fwd[2])) }
        val pl = planesSnap
        val horiz = pl.filter { !it.first && it.second.size > 2 }
        val floorY = horiz.minOfOrNull { q -> q.second.sumOf { it[1] } / q.second.size }
        val isFloor = { q: Pair<Boolean, List<DoubleArray>> -> floorY != null && q.second.sumOf { it[1] } / q.second.size < floorY + 0.25 }
        val floors = horiz.filter(isFloor).map { q -> q.second.map { uv(it) } }
        val furniture = horiz.filter { !isFloor(it) }.map { q -> q.second.map { uv(it) } }
        val walls = pl.filter { it.first }.map { q -> q.second.map { uv(it) } }
        // the room as a rectangle along the map's axes (already turned to the walls): floor and wall extents, 2-98%
        val pts = floors.flatten() + walls.flatten()
        val room = if (pts.size < 8) emptyList() else {
            val us = pts.map { it[0] }.sorted(); val vs = pts.map { it[1] }.sorted()
            val u0 = us[us.size / 50]; val u1 = us[us.size - 1 - us.size / 50]; val v0 = vs[vs.size / 50]; val v1 = vs[vs.size - 1 - vs.size / 50]
            if (u1 - u0 > 1.0 && v1 - v0 > 1.0) listOf(doubleArrayOf(u0, v0), doubleArrayOf(u1, v0), doubleArrayOf(u1, v1), doubleArrayOf(u0, v1)) else emptyList()
        }
        var heat = FloatArray(0)
        if (liveOrigin != null) {
            heat = FloatArray(n * n)
            for (j in 0 until n) for (i in 0 until n) {
                val u = -rh + (i + 0.5) * 2 * rh / n; val w = -rh + (j + 0.5) * 2 * rh / n
                heat[j * n + i] = liveAt(centre[0] + F.right[0] * u + F.fwd[0] * w, centre[2] + F.right[2] * u + F.fwd[2] * w)
            }
        }
        if (memOrigin != null) {
            // earlier sweeps, fainter: under whatever this sweep shows
            if (heat.size != n * n) heat = FloatArray(n * n)
            for (j in 0 until n) for (i in 0 until n) {
                val u = -rh + (i + 0.5) * 2 * rh / n; val w = -rh + (j + 0.5) * 2 * rh / n
                heat[j * n + i] = max(heat[j * n + i], 0.6f * memAt(centre[0] + F.right[0] * u + F.fwd[0] * w, centre[2] + F.right[2] * u + F.fwd[2] * w))
            }
        }
        if (m != null && m.rows >= 20) {
            val mem = heat
            heat = FloatArray(n * n)
            for (j in 0 until n) for (i in 0 until n) {
                val u = -rh + (i + 0.5) * 2 * rh / n; val w = -rh + (j + 0.5) * 2 * rh / n; var best = 0.0
                for (dy in heights) best = max(best, m.at(doubleArrayOf(centre[0] + F.right[0] * u + F.fwd[0] * w, centre[1] + dy, centre[2] + F.right[2] * u + F.fwd[2] * w)))
                heat[j * n + i] = best.toFloat()
            }
            contrast(heat, srcList.firstOrNull()?.fit ?: 0.0)
            if (mem.size == heat.size) for (k in heat.indices) heat[k] = max(heat[k], mem[k])
        }
        val now = System.currentTimeMillis()
        val mem = synchronized(memory) { memory.filter { r -> srcList.none { SweepMath.norm(SweepMath.sub(it.point, r.point)) < 0.5 } }
            .map { r -> MapView.Mem(uv(r.point), r.band, "×${r.seen} · ${ago(now - r.last)}") } }
        val cam = camSnap
        val peaks = livePeaks.map { q -> Pair(uv(q), if (cam != null) "%.1f m".format(Math.hypot(q[0] - cam[0], q[2] - cam[2])) else "") }
        return MapView.Data(path, you, heat, if (heat.isEmpty()) 0 else n, rh, srcList.map { Triple(uv(it.point), it.band, it.strength) }, benchTruths.map { uv(it) }, floors, walls, note, mem, furniture, room, peaks, centre, F.right, F.fwd)
    }

    private fun ago(ms: Long): String = when { ms < 60_000 -> "now"; ms < 3_600_000 -> "${ms / 60_000} min ago"; else -> "${ms / 3_600_000} h ago" }


    /** The map: the scene seen from above (see MapView). */
    private fun toggleMap(r: SweepMath.Result?) {
        mapOpen = !mapOpen
        mapView.visibility = if (mapOpen) View.VISIBLE else View.GONE
        if (!mapOpen) return
        val centre = r?.centre ?: synchronized(poses) { poses.lastOrNull()?.pos } ?: camSnap ?: return
        val F = mapFrame() ?: return
        val note = if (movedFar) "You moved more than 4 m: positions are not reliable" else if (result == null) "No reliable source: see the message above" else ""
        val srcs = sources
        mapView.data = mapData(centre, F, null, srcs, note)
        val m = model ?: return
        if (result == null) return
        thread { val d = mapData(centre, F, m, srcs, note); runOnUiThread { if (mapOpen) mapView.data = d } }
    }

    // ------------------------------------------------------------------ mini-map
    private fun setMini(on: Boolean) { miniOn = on; getSharedPreferences("sweep", MODE_PRIVATE).edit().putBoolean("minimap", on).apply() }

    /** About every 1.5 s: the mini-map rebuilt from the room the camera has found so far and, during and after a sweep,
     *  where the sound probably comes from given what has been heard so far. */
    private val miniTick: Runnable = object : Runnable { override fun run() {
        gl.postDelayed(this, 400)
        val show = st == St.READY || st == St.SWEEP || st == St.RESULT || st == St.MARK
        if (!show && mapOpen) { mapOpen = false; mapView.visibility = View.GONE }
        miniMap.visibility = if (show && miniOn && !mapOpen) View.VISIBLE else View.GONE
        miniChip.visibility = if (show && !miniOn) View.VISIBLE else View.GONE
        if (!show || miniBusy) return
        val F = mapFrame() ?: return
        val cam = camSnap ?: return
        // the map stays put while you move about; it re-centres only once you are 0.8 m from its centre
        val mc = miniCentre
        val centre = if (mc != null && Math.hypot(cam[0] - mc[0], cam[2] - mc[2]) < 0.8) mc else cam.copyOf().also { miniCentre = it }
        val srcs = if (st == St.RESULT) sources else emptyList()
        val full = mapOpen; val small = miniOn && !mapOpen
        miniBusy = true
        thread {
            try {
                liveUpdate(cam)
                if (small) { val d = mapData(centre, F, null, srcs, liveNote, n = 24, rh = 3.0); runOnUiThread { miniMap.data = d } }
                runOnUiThread { if (st == St.READY) meters.text = liveText() }
                if (full) { val d = mapData(centre, F, null, srcs, liveNote, n = 40, rh = 4.0); runOnUiThread { if (mapOpen) mapView.data = d } }
            } finally { miniBusy = false }
        }
    } }

    /** Live map: fit the last ~14 s of windows on the grid around you and fold it into the moving average
     *  (each update weighs 25%, so the map follows a sound within a few seconds and forgets one that stops). */
    private fun liveUpdate(cam: DoubleArray) {
        val m = synchronized(liveMeas) { ArrayList(liveMeas.takeLast(120)) }
        if (m.size < 40) { liveNote = "listening… ${m.size * 100 / 40}%"; return }
        val o0 = liveOrigin
        if (o0 == null || Math.hypot(cam[0] - o0[0], cam[2] - o0[2]) > LN * LC * 0.35) synchronized(liveLock) { liveOrigin = cam.copyOf(); liveGrid = FloatArray(LH.size * LN * LN) }
        val o = liveOrigin!!
        val mdl = if (calibrated || orderDecided) SweepMath.Model(m, spacing) else SweepMath.liveModel(m, spacing, false, cam)
        // four heights around where the map started, one grid row per core
        val v = FloatArray(LH.size * LN * LN)
        java.util.stream.IntStream.range(0, LN).parallel().forEach { j ->
            for (i in 0 until LN) { val x = o[0] + (i - LN / 2 + 0.5) * LC; val z = o[2] + (j - LN / 2 + 0.5) * LC
                for (h in LH.indices) v[(h * LN + j) * LN + i] = mdl.at(doubleArrayOf(x, o[1] + LH[h], z)).toFloat() }
        }
        val top = v.maxOrNull() ?: 0f
        contrast(v, top.toDouble())     // nothing lights up unless something fits (MIN_FIT)
        // how much the phone moved lately: standing still, the cones only give rings
        var lo0 = 1e9; var hi0 = -1e9; var lo2 = 1e9; var hi2 = -1e9
        for (x in m.takeLast(80)) { lo0 = min(lo0, x.pos[0]); hi0 = max(hi0, x.pos[0]); lo2 = min(lo2, x.pos[2]); hi2 = max(hi2, x.pos[2]) }
        val moved = Math.hypot(hi0 - lo0, hi2 - lo2)
        val peaks = ArrayList<Pair<Float, DoubleArray>>()
        synchronized(liveLock) {
            if (liveGrid.size != v.size) liveGrid = FloatArray(v.size)
            for (k in v.indices) liveGrid[k] = 0.78f * liveGrid[k] + 0.22f * v[k]   // every 0.4 s: the same memory as 35 % every 0.7 s
            fun col(j: Int, i: Int): Float { var b = 0f; for (h in LH.indices) b = max(b, liveGrid[(h * LN + j) * LN + i]); return b }
            for (j in 1 until LN - 1) for (i in 1 until LN - 1) {
                val c = col(j, i); if (c < 0.5f) continue
                var isMax = true
                for (dj in -1..1) for (di in -1..1) if ((di != 0 || dj != 0) && col(j + dj, i + di) > c) isMax = false
                val hb = LH.indices.maxByOrNull { liveGrid[(it * LN + j) * LN + i] }!!
                if (isMax) peaks.add(Pair(c, doubleArrayOf(o[0] + (i - LN / 2 + 0.5) * LC, o[1] + LH[hb], o[2] + (j - LN / 2 + 0.5) * LC)))
            }
        }
        livePeaks = peaks.sortedByDescending { it.first }.take(3).map { it.second }
        // live "what and where": the recent windows attributed band by band to each live peak, as after Locate
        val lp = livePeaks
        liveLabels = if (lp.isEmpty()) emptyList() else {
            val masks = Signature.attributeBands(m, lp, spacing); val mainsHz = Signature.mainsFor(java.util.Locale.getDefault().country)
            val fwd = camFwdSnap; val floorY = planesSnap.filter { !it.first && it.second.size > 2 }.minOfOrNull { q -> q.second.sumOf { it[1] } / q.second.size }
            lp.indices.map { j ->
                val share = masks.count { it[j] != 0 }.toDouble() / max(1, masks.size)
                val what = Signature.buildFor(j, m, masks, share)?.let { Signature.classify(it, mainsHz).label } ?: "listening…"
                val where = if (fwd != null) Signature.whereText(lp[j], cam, fwd, floorY) else "%.1f m".format(Math.hypot(lp[j][0] - cam[0], lp[j][2] - cam[2]))
                "${j + 1} · $what · $where"
            }
        }
        liveNote = when {
            top < SweepMath.MIN_FIT -> "listening: nothing clear yet"
            moved < 0.3 -> "move the phone around slowly to sharpen the map"
            livePeaks.isEmpty() -> "listening: building up"
            else -> "red rings: where the sound comes from now"
        }
    }

    private val LH = doubleArrayOf(-1.2, -0.6, 0.0, 0.4)

    /** The live estimate in words: no Locate needed (Locate adds the whole sweep, sounds that come and go, precision). */
    private fun liveText(): String { val l = liveLabels
        return if (l.isEmpty()) (if (liveNote.isNotEmpty()) "Live: $liveNote" else "") else "Live, the last 10 s:\n" + l.joinToString("\n") }

    /** Probability on a grid of n x n cells of [cell] m at a few [heights] around [o]: looked up many times a second. */
    private class Vol(val o: DoubleArray, val n: Int, val cell: Double, val heights: DoubleArray, val v: FloatArray) {
        fun at(x: Double, y: Double, z: Double): Float {
            val dy = y - o[1]; if (dy < heights.first() - 0.3 || dy > heights.last() + 0.3) return 0f
            var h = 0; for (k in heights.indices) if (abs(heights[k] - dy) < abs(heights[h] - dy)) h = k
            val i = floor((x - o[0]) / cell + n / 2).toInt(); val j = floor((z - o[2]) / cell + n / 2).toInt()
            if (i !in 0 until n || j !in 0 until n) return 0f
            return v[(h * n + j) * n + i]
        }
    }
    /** The result of Locate as a volume, for the camera layer (the model itself is far too slow to ask 12 times a second). */
    @Volatile private var resultVol: Vol? = null
    private fun liveVol(): Vol? { val o = liveOrigin ?: return null
        return synchronized(liveLock) { if (liveGrid.size != LH.size * LN * LN) null else Vol(o, LN, LC, LH, liveGrid.copyOf()) } }

    /** Live probability on the floor plan: the best of the four heights. */
    private fun liveAt(x: Double, z: Double): Float {
        val o = liveOrigin ?: return 0f
        val i = floor((x - o[0]) / LC + LN / 2).toInt(); val j = floor((z - o[2]) / LC + LN / 2).toInt()
        if (i !in 0 until LN || j !in 0 until LN) return 0f
        return synchronized(liveLock) { if (liveGrid.size != LH.size * LN * LN) 0f else LH.indices.maxOf { liveGrid[(it * LN + j) * LN + i] } }
    }

    /** Live peaks projected on the camera image: (x, y) in 0..1 of the view, and their label. */
    private fun liveMarks(): List<Pair<FloatArray, String>> {
        val vp = vpSnap ?: return emptyList(); val pk = livePeaks; val lb = liveLabels; val out = ArrayList<Pair<FloatArray, String>>()
        for ((j, p) in pk.withIndex()) {
            val c = FloatArray(4); Matrix.multiplyMV(c, 0, vp, 0, floatArrayOf(p[0].toFloat(), p[1].toFloat(), p[2].toFloat(), 1f), 0)
            if (c[3] <= 0) continue
            val x = c[0] / c[3]; val y = c[1] / c[3]; if (abs(x) > 1 || abs(y) > 1) continue
            out.add(Pair(floatArrayOf((x + 1) / 2, (1 - y) / 2), lb.getOrNull(j)?.substringBeforeLast(",") ?: "${j + 1}"))
        }
        return out
    }

    /** The probability in [vol] along each line of sight of the camera image. */
    private fun cameraLayer(vol: Vol): FloatArray? {
        val vp = vpSnap ?: return null; val cam = camSnap ?: return null
        val inv = FloatArray(16); Matrix.invertM(inv, 0, vp, 0)
        val dists = doubleArrayOf(0.3, 0.5, 0.75, 1.0, 1.4, 1.9, 2.5, 3.3, 4.3)
        val v = FloatArray(heatCols * heatRows); var any = false
        for (j in 0 until heatRows) for (i in 0 until heatCols) {
            val nx = -1f + (i + 0.5f) * 2f / heatCols; val ny = 1f - (j + 0.5f) * 2f / heatRows
            val far = FloatArray(4); Matrix.multiplyMV(far, 0, inv, 0, floatArrayOf(nx, ny, 1f, 1f), 0)
            val dir = SweepMath.unit(doubleArrayOf(far[0] / far[3] - cam[0], far[1] / far[3] - cam[1], far[2] / far[3] - cam[2]))
            var best = 0f; for (d in dists) best = max(best, vol.at(cam[0] + dir[0] * d, cam[1] + dir[1] * d, cam[2] + dir[2] * d))
            v[j * heatCols + i] = best; if (best >= 0.4f) any = true
        }
        return if (any) v else null
    }

    private fun settings() {
        val items = arrayOf(
            "Echoes: " + if (echoFirst) "first sound only ✓ (tap for whole sound)" else "whole sound ✓ (tap for first sound only)",
            "Probability layer on the camera: " + if (camLayer) "on ✓" else "off",
            "Measure the mics again")
        android.app.AlertDialog.Builder(this).setTitle("Settings").setItems(items) { _, w ->
            val p = getSharedPreferences("sweep", MODE_PRIVATE).edit()
            when (w) {
                0 -> { echoFirst = !echoFirst; p.putBoolean("echoFirst", echoFirst).apply(); synchronized(liveMeas) { liveMeas.clear() }
                    android.app.AlertDialog.Builder(this).setTitle(if (echoFirst) "First sound only" else "Whole sound")
                        .setMessage(if (echoFirst) "Only the first 10 ms of each sound count: it comes straight from the source, before echoes off walls and furniture. Best for knocks, drips, clicks, crackles, voices, and for a source hidden behind something (simulated: 43% → 96% right). A steady sound (fan, hum, hiss) has no starts: use Whole sound for it."
                                    else "Every window counts. Best for steady sounds: fans, hums, hisses, running water.")
                        .setPositiveButton("OK", null).show() }
                1 -> { camLayer = !camLayer; p.putBoolean("camLayer", camLayer).apply(); if (!camLayer && st != St.RESULT) heat.visibility = View.GONE }
                2 -> show(St.CAL)
            }
        }.show()
    }

    /** Sources that are mirror images of a stronger one across the floor or a wall the camera found: probably echoes. */
    private fun echoNotes(srcs: List<SweepMath.Source>): List<String?> {
        val planes = ArrayList<Triple<DoubleArray, DoubleArray, String>>()
        val pl = planesSnap
        val floorY = pl.filter { !it.first && it.second.size > 2 }.minOfOrNull { q -> q.second.sumOf { it[1] } / q.second.size }
        if (floorY != null) planes.add(Triple(doubleArrayOf(0.0, floorY, 0.0), doubleArrayOf(0.0, 1.0, 0.0), "the floor"))
        for ((vert, pts) in pl) if (vert && pts.size > 1) {
            var a = pts[0]; var b = pts[0]; var best = -1.0
            for (x in pts) for (y in pts) { val d = Math.hypot(x[0] - y[0], x[2] - y[2]); if (d > best) { best = d; a = x; b = y } }
            if (best < 0.4) continue
            val dx = (b[0] - a[0]) / best; val dz = (b[2] - a[2]) / best
            planes.add(Triple(a, doubleArrayOf(-dz, 0.0, dx), "a wall"))
        }
        return srcs.mapIndexed { i, x ->
            var note: String? = null
            for (j in 0 until i) for ((p0, nrm, name) in planes) if (note == null && SweepMath.norm(SweepMath.sub(SweepMath.mirror(srcs[j].point, p0, nrm), x.point)) < 0.5)
                note = "probably an echo of ${j + 1} off $name"
            note
        }
    }

    /** Share, raw data, sweep more and the full reset. */
    private fun moreMenu(summary: () -> String, save: () -> Unit, more: () -> Unit) {
        val items = arrayOf("Share the result", "Save raw data", "Sweep more (add to this sweep)", "Full map", "Reset everything (forget earlier sweeps too)")
        android.app.AlertDialog.Builder(this).setItems(items) { _, w ->
            when (w) { 0 -> share(summary()); 1 -> save(); 2 -> more(); 3 -> { mapOpen = true; mapView.visibility = View.VISIBLE }; 4 -> { forget(); synchronized(liveLock) { liveGrid = FloatArray(0); liveOrigin = null }; livePeaks = emptyList(); synchronized(liveMeas) { liveMeas.clear() }; newSweep() } }
        }.show()
    }

    /** One mark per 3 s: filled when the source was heard. */
    private fun timeline(a: List<Boolean>?): String = if (a.isNullOrEmpty()) "" else a.joinToString("") { if (it) "●" else "○" }

    private fun orderMarginOk(r: SweepMath.Result) = calibrated || r.orderMargin > 0.1

    /** Direction of the room's walls (radians in world x-z, modulo 90 degrees), from walls, else from floor edges. */
    private fun roomAngle(): Double? {
        var sx = 0.0; var sy = 0.0
        fun addEdge(a: DoubleArray, b: DoubleArray) { val dx = b[0] - a[0]; val dz = b[2] - a[2]; val l = Math.hypot(dx, dz); if (l < 0.2) return
            val t = 4 * Math.atan2(dz, dx); sx += l * l * cos(t); sy += l * l * kotlin.math.sin(t) }
        val pl = planesSnap
        for ((vert, pts) in pl) if (vert && pts.size > 1) { var a = pts[0]; var b = pts[0]; var best = -1.0
            for (x in pts) for (y in pts) { val d = Math.hypot(x[0] - y[0], x[2] - y[2]); if (d > best) { best = d; a = x; b = y } }; addEdge(a, b) }
        if (sx == 0.0 && sy == 0.0) for ((vert, pts) in pl) if (!vert) for (i in pts.indices) addEdge(pts[i], pts[(i + 1) % pts.size])
        if (Math.hypot(sx, sy) < 0.3) return null
        return Math.atan2(sy, sx) / 4
    }

    /** Add this sweep's sources and floor heat to the memory of the scene. */
    private fun remember(srcs: List<SweepMath.Source>, m: SweepMath.Model?, centre: DoubleArray) {
        val now = System.currentTimeMillis()
        for (x in srcs) {
            val r = memory.firstOrNull { SweepMath.norm(SweepMath.sub(it.point, x.point)) < 0.5 }
            if (r == null) memory.add(Remembered(x.point, x.band, x.fit, now, now, 1))
            else { val w = r.seen.toDouble(); r.point = SweepMath.scl(SweepMath.add(SweepMath.scl(r.point, w), x.point), 1 / (w + 1)); r.last = now; r.seen++; if (x.fit > r.fit) { r.fit = x.fit; r.band = x.band } }
        }
        if (m == null) return
        val o = memOrigin ?: centre.copyOf().also { memOrigin = it; memGrid = FloatArray(memN * memN); memT = now }
        thread {
            val add = FloatArray(memN * memN)
            for (j in 0 until memN) for (i in 0 until memN) {
                val x = o[0] + (i - memN / 2 + 0.5) * memCell; val z = o[2] + (j - memN / 2 + 0.5) * memCell
                var best = 0.0; for (dy in doubleArrayOf(-0.5, 0.0, 0.5)) best = max(best, m.at(doubleArrayOf(x, centre[1] + dy, z)))
                add[j * memN + i] = best.toFloat()
            }
            contrast(add, srcs.firstOrNull()?.fit ?: 0.0)
            synchronized(memory) {
                val fade = Math.pow(0.5, (System.currentTimeMillis() - memT) / 600_000.0).toFloat(); memT = System.currentTimeMillis()
                for (k in memGrid.indices) memGrid[k] = max(memGrid[k] * fade, add[k])
            }
        }
    }

    /** Remembered heat at a world point (0 outside the grid). */
    private fun memAt(x: Double, z: Double): Float {
        val o = memOrigin ?: return 0f
        val i = floor((x - o[0]) / memCell + memN / 2).toInt(); val j = floor((z - o[2]) / memCell + memN / 2).toInt()
        if (i !in 0 until memN || j !in 0 until memN) return 0f
        val fade = Math.pow(0.5, (System.currentTimeMillis() - memT) / 600_000.0).toFloat()
        return synchronized(memory) { memGrid[j * memN + i] * fade }
    }

    private fun forget() { synchronized(memory) { memory.clear(); memGrid = FloatArray(0); memOrigin = null }; mapOpen = false; mapView.visibility = View.GONE
        android.widget.Toast.makeText(this, "Memory of earlier sweeps cleared", android.widget.Toast.LENGTH_SHORT).show() }

    private fun bandName(b: Int) = if (b in SweepMath.BAND_NAMES.indices) SweepMath.BAND_NAMES[b] else "picked band"

    /** Acoustic-camera view: about once a second, the fit of a source along each screen direction, shown as heat. */
    private val heatCols = 18; private val heatRows = 36
    /** After Locate: the model on a 40 x 40 x 8 volume around the sweep (once, in parallel), then the camera layer follows the phone. */
    private fun startHeat() {
        val m = model ?: return; val c = result?.centre ?: camSnap ?: return
        val norm = sources.firstOrNull()?.fit ?: 0.3
        resultVol = null
        thread {
            val n = 40; val cell = 0.25; val hs = doubleArrayOf(-1.5, -1.1, -0.7, -0.35, 0.0, 0.35, 0.7, 1.1)
            val v = FloatArray(hs.size * n * n)
            java.util.stream.IntStream.range(0, n).parallel().forEach { j ->
                for (i in 0 until n) for (h in hs.indices)
                    v[(h * n + j) * n + i] = m.at(doubleArrayOf(c[0] + (i - n / 2 + 0.5) * cell, c[1] + hs[h], c[2] + (j - n / 2 + 0.5) * cell)).toFloat() }
            contrast(v, norm)
            if (model === m) resultVol = Vol(c.copyOf(), n, cell, hs, v)
        }
    }

    /** About 12 times a second: the camera layer redrawn for where the phone points now (live map, or the result after Locate). */
    @Volatile private var camBusy = false
    private val layerExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "layer") }
    private val camTick: Runnable = object : Runnable { override fun run() {
        gl.postDelayed(this, 80)
        // where you are and where you look, on the maps, at the same pace
        camSnap?.let { c -> val f = camFwdSnap; if (miniMap.visibility == View.VISIBLE) miniMap.setYou(c, f); if (mapOpen) mapView.setYou(c, f) }
        val vol = when { st == St.RESULT -> resultVol; camLayer && (st == St.READY || st == St.SWEEP) -> liveVol(); else -> null }
        if (vol == null) { if (heat.visibility != View.GONE && st != St.RESULT) heat.visibility = View.GONE; return }
        if (camBusy) return
        camBusy = true
        layerExec.execute {
            try { val cl = cameraLayer(vol)
                // the live peaks as rings on the camera, with what and where (READY and SWEEP)
                val marks = if (st == St.RESULT) emptyList() else liveMarks()
                runOnUiThread { heat.marks = marks
                    if (cl != null || marks.isNotEmpty()) { heat.set(cl ?: FloatArray(heatCols * heatRows), heatCols, heatRows); heat.visibility = View.VISIBLE } else if (st != St.RESULT) heat.visibility = View.GONE }
            } finally { camBusy = false }
        }
    } }

    // ------------------------------------------------------------------ GL thread
    override fun onSurfaceCreated(g: GL10?, c: EGLConfig?) {
        GLES20.glClearColor(0.04f, 0.06f, 0.08f, 1f); bg.create(); lines.create()
    }

    private var vw = 1; private var vh = 1
    override fun onSurfaceChanged(g: GL10?, w: Int, h: Int) {
        vw = w; vh = h; GLES20.glViewport(0, 0, w, h); session?.setDisplayGeometry(0, w, h)
    }

    override fun onDrawFrame(g: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        try {
            s.setCameraTextureName(bg.textureId)
            val f = s.update(); bg.draw(f)
            val cam = f.camera
            tracking = cam.trackingState == TrackingState.TRACKING
            trackReason = if (tracking) null else when (cam.trackingFailureReason) {
                com.google.ar.core.TrackingFailureReason.INSUFFICIENT_LIGHT -> "too dark: turn on a light"
                com.google.ar.core.TrackingFailureReason.EXCESSIVE_MOTION -> "moving too fast: slow down"
                com.google.ar.core.TrackingFailureReason.INSUFFICIENT_FEATURES -> "not enough detail in view: aim at furniture or a textured wall"
                com.google.ar.core.TrackingFailureReason.CAMERA_UNAVAILABLE -> "camera busy"
                else -> "move slowly and aim at a still, lit, textured scene"
            }
            if (tracking) {
                val now = SystemClock.elapsedRealtimeNanos()
                if (frameClockIsBoot == null && f.timestamp != 0L) frameClockIsBoot = abs(f.timestamp - now) < 1_000_000_000L
                val t = if (frameClockIsBoot == true) f.timestamp else now
                val cp = cam.pose; val sp = f.androidSensorPose
                val ax = FloatArray(3); val dn = FloatArray(3)
                sp.rotateVector(floatArrayOf(axisDevice[0].toFloat(), axisDevice[1].toFloat(), axisDevice[2].toFloat()), 0, ax, 0)  // channel 0 mic -> channel 1 mic
                sp.rotateVector(floatArrayOf(0f, -0.06f, 0f), 0, dn, 0)   // the mics' midpoint sits about 6 cm below the camera
                val pose = Pose(t, doubleArrayOf((cp.tx() + dn[0]).toDouble(), (cp.ty() + dn[1]).toDouble(), (cp.tz() + dn[2]).toDouble()),
                    doubleArrayOf(ax[0].toDouble(), ax[1].toDouble(), ax[2].toDouble()),
                    doubleArrayOf(cp.tx().toDouble(), cp.ty().toDouble(), cp.tz().toDouble()), floatArrayOf(sp.qx(), sp.qy(), sp.qz(), sp.qw()))
                synchronized(poses) { poses.add(pose); if (poses.size > 3000) poses.subList(0, 1000).clear() }
                // the sweep's own poses, kept with its sound for Save raw data (the ring above only holds the last minute or two)
                if (audio.rawOn) synchronized(sweepPoses) { if (sweepPoses.size < 20000) sweepPoses.add(pose) }
                run {
                    val proj = FloatArray(16); val view = FloatArray(16); val vp = FloatArray(16)
                    cam.getProjectionMatrix(proj, 0, 0.05f, 100f); cam.getViewMatrix(view, 0); Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
                    vpSnap = vp; camSnap = doubleArrayOf(cp.tx().toDouble(), cp.ty().toDouble(), cp.tz().toDouble())
                }
                result?.let { r -> project(cam, r, pose.pos) }
                val camPos = doubleArrayOf(cp.tx().toDouble(), cp.ty().toDouble(), cp.tz().toDouble())
                lastCam?.let { lc -> val dt = (now - lastCamT) / 1e9; if (dt in 0.001..0.5 && SweepMath.norm(SweepMath.sub(camPos, lc)) / dt > 3.0 && st == St.SWEEP) jumps++ }
                lastCam = camPos; lastCamT = now
                camFwdSnap = doubleArrayOf(-cp.zAxis[0].toDouble(), -cp.zAxis[1].toDouble(), -cp.zAxis[2].toDouble())
                if (st == St.SWEEP && sweepStartCam == null) sweepStartCam = camPos
                sweepStartCam?.let { if ((st == St.SWEEP || st == St.RESULT) && SweepMath.norm(SweepMath.sub(camPos, it)) > 4.0) movedFar = true }
                if (now - lastPlanes > 1_000_000_000L) {
                    lastPlanes = now
                    planesSnap = s.getAllTrackables(com.google.ar.core.Plane::class.java).filter { it.trackingState == TrackingState.TRACKING && it.subsumedBy == null }.map { pl ->
                        val b = pl.polygon; b.rewind(); val pts = ArrayList<DoubleArray>()
                        while (b.remaining() >= 2) { val w = pl.centerPose.transformPoint(floatArrayOf(b.get(), 0f, b.get())); pts.add(doubleArrayOf(w[0].toDouble(), w[1].toDouble(), w[2].toDouble())) }
                        Pair(pl.type == com.google.ar.core.Plane.Type.VERTICAL, pts as List<DoubleArray>)
                    }
                }
                drawGuide(camPos, cp.zAxis, pose.axis)
            }
            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - lastUi > 150) { lastUi = nowMs; runOnUiThread { if (st == St.SWEEP) sweepUi() } }
        } catch (e: Exception) { }
    }

    /** The 3D guide over the camera image (GL thread). */
    private fun drawGuide(cam: DoubleArray, camZ: FloatArray, axis: DoubleArray) {
        val vp = vpSnap ?: return
        if (st == St.SWEEP || following) {
            // the sweep guide is the 2D panel (lines drawn around the camera itself are hard to follow)
            val F = guideFrame ?: GuideGeometry.frame(cam, doubleArrayOf(camZ[0].toDouble(), camZ[1].toDouble(), camZ[2].toDouble())).also { guideFrame = it }
            live.add(GuideGeometry.planar(F, cam, axis))
        }
        val bc = benchCase
        if (bc != null && (st == St.MARK || st == St.SWEEP || st == St.RESULT)) {
            for (t in benchTruths) {
                lines.draw(vp, GuideGeometry.cross(t, 0.2), GLES20.GL_LINES, floatArrayOf(0.37f, 0.83f, 0.6f, 1f), 14f)
                if (bc.distance >= 0.9) lines.draw(vp, GuideGeometry.ring(t, bc.distance), GLES20.GL_LINES, floatArrayOf(0.37f, 0.83f, 0.6f, 0.9f), 12f)
            }
        }
    }

    private fun project(cam: com.google.ar.core.Camera, r: SweepMath.Result, at: DoubleArray) {
        val proj = FloatArray(16); val view = FloatArray(16); val vp = FloatArray(16)
        cam.getProjectionMatrix(proj, 0, 0.05f, 100f); cam.getViewMatrix(view, 0); Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
        val x = floatArrayOf(r.point[0].toFloat(), r.point[1].toFloat(), r.point[2].toFloat(), 1f); val c = FloatArray(4)
        Matrix.multiplyMV(c, 0, vp, 0, x, 0)
        val d = SweepMath.norm(SweepMath.sub(r.point, at))
        val lab = if (d < 1) "${(d * 100).roundToInt()} cm" else "%.1f m".format(d)
        val onScreen = c[3] > 0 && abs(c[0] / c[3]) < 0.95 && abs(c[1] / c[3]) < 0.95
        val sx: Float; val sy: Float; val arrow: String
        if (onScreen) { sx = (c[0] / c[3] + 1) / 2 * vw; sy = (1 - c[1] / c[3]) / 2 * vh; arrow = "" }
        else {
            // clip x and y already carry the side, also for a point behind the camera (dividing by the negative w is what
            // flips it); behind you: turn left or right, so the arrow is sideways
            val dx = c[0]; val dy = if (c[3] < 0) 0f else c[1]
            val a = Math.atan2(dy.toDouble(), dx.toDouble())
            sx = (vw / 2 + Math.cos(a) * (vw / 2 - dp(80f))).toFloat(); sy = (vh / 2 - Math.sin(a) * (vh / 2 - dp(160f))).toFloat()
            arrow = when { Math.cos(a) > 0.5 -> "→ "; Math.cos(a) < -0.5 -> "← "; Math.sin(a) > 0 -> "↑ "; else -> "↓ " }
        }
        // the other sources: shown only when on screen
        val srcs = sources; val extra = ArrayList<Triple<Int, Float, Float>>(); val extraLab = ArrayList<String>()
        for (k in 1 until min(srcs.size, 5)) {
            val q = floatArrayOf(srcs[k].point[0].toFloat(), srcs[k].point[1].toFloat(), srcs[k].point[2].toFloat(), 1f); val cc = FloatArray(4)
            Matrix.multiplyMV(cc, 0, vp, 0, q, 0)
            if (cc[3] > 0 && abs(cc[0] / cc[3]) < 0.95 && abs(cc[1] / cc[3]) < 0.95) {
                extra.add(Triple(k - 1, (cc[0] / cc[3] + 1) / 2 * vw, (1 - cc[1] / cc[3]) / 2 * vh))
                val dk = SweepMath.norm(SweepMath.sub(srcs[k].point, at))
                extraLab.add("${k + 1} · " + (if (dk < 1) "${(dk * 100).roundToInt()} cm" else "%.1f m".format(dk)))
            }
        }
        val first = if (srcs.size > 1) "1 · " else ""
        runOnUiThread {
            if (st != St.RESULT) return@runOnUiThread
            marker.set(arrow + first + lab, onScreen); marker.visibility = View.VISIBLE
            marker.translationX = sx - marker.width / 2f; marker.translationY = sy - 70f
            val shown = HashSet<Int>()
            for ((n, e) in extra.withIndex()) { val o = others[e.first]; shown.add(e.first)
                o.set(extraLab[n], true); o.visibility = View.VISIBLE; o.translationX = e.second - o.width / 2f; o.translationY = e.third - 70f }
            for (k in others.indices) if (k !in shown) others[k].visibility = View.GONE
        }
    }
}

/** The orange ring and its distance label, or an edge arrow when the sound is off screen. */
class MarkerView(c: Context, col: Int = Color.rgb(255, 138, 76)) : View(c) {
    private var label = ""; private var ring = true
    private val pr = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 8f; color = col }
    private val pf = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(90, Color.red(col), Color.green(col), Color.blue(col)) }
    private val pt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 44f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
    private val pb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 0, 0, 0) }
    fun set(l: String, r: Boolean) { if (l != label || r != ring) { label = l; ring = r; invalidate() } }
    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        if (ring) { c.drawCircle(cx, 70f, 44f, pf); c.drawCircle(cx, 70f, 44f, pr) }
        val tw = pt.measureText(label) / 2 + 18
        val ty = if (ring) 170f else 90f
        c.drawRoundRect(cx - tw, ty - 46, cx + tw, ty + 14, 16f, 16f, pb); c.drawText(label, cx, ty, pt)
    }
}

/** Live spectrum strip: tap a band to focus on one sound, long-press to listen to everything again. */
class SpectrumView(c: Context, private val onPick: (Double, Double) -> Unit) : View(c) {
    var label = ""
        set(v) { field = v; invalidate() }
    private var db = FloatArray(SPEC_BANDS) { -120f }; private var fs = 48000
    private var sel = -1
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(89, 182, 255) }
    private val hot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 138, 76) }
    private val bg = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 30f }
    private fun edge(i: Int) = 100.0 * Math.pow((fs / 2.0) / 100.0, i.toDouble() / SPEC_BANDS)
    fun update(d: FloatArray, rate: Int) { for (i in d.indices) db[i] = 0.6f * db[i] + 0.4f * d[i]; fs = rate; invalidate() }
    private var downAt = 0L
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> downAt = e.eventTime
            MotionEvent.ACTION_UP -> {
                if (e.eventTime - downAt > 600) { sel = -1; onPick(200.0, 8000.0) }
                else { sel = (e.x / width * SPEC_BANDS).toInt().coerceIn(0, SPEC_BANDS - 1)
                    onPick(edge(max(0, sel - 1)), edge(min(SPEC_BANDS, sel + 2))) }
                invalidate()
            }
        }
        return true
    }
    override fun onDraw(c: Canvas) {
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 16f, 16f, bg)
        val top = db.maxOrNull() ?: 0f; val h = height - 44f; val bw = width.toFloat() / SPEC_BANDS
        for (i in 0 until SPEC_BANDS) {
            val v = ((db[i] - (top - 50f)) / 50f).coerceIn(0.02f, 1f)
            val p = if (sel >= 0 && i in sel - 1..sel + 1) hot else bar
            c.drawRect(i * bw + 2, 44f + h * (1 - v), (i + 1) * bw - 2, height.toFloat() - 4, p)
        }
        c.drawText(label, 16f, 34f, tp)
    }
}

/** The acoustic-camera layer: each cell's colour is how well a source in that direction explains the sweep. */
class HeatView(c: Context) : View(c) {
    // updated about 12 times a second: a short fade is enough to hide every step
    private val h = SmoothHeat(durMs = 250)
    private val r = android.graphics.RectF()
    fun set(values: FloatArray, c: Int, r: Int) { h.set(values, c, r); postInvalidateOnAnimation() }
    /** Live sources: (x, y) in 0..1 of the view and a label. */
    var marks: List<Pair<FloatArray, String>> = emptyList()
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 7f; color = Color.rgb(255, 80, 60) }
    private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 11, 15, 20) }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 34f }
    override fun onDraw(c: Canvas) {
        r.set(0f, 0f, width.toFloat(), height.toFloat())
        if (h.draw(c, r)) postInvalidateOnAnimation()
        for ((p, l) in marks) {
            val x = p[0] * width; val y = p[1] * height
            c.drawCircle(x, y, 44f, ring)
            val w = txt.measureText(l); val lx = (x - w / 2).coerceIn(8f, width - w - 8f)
            c.drawRoundRect(lx - 12, y + 56, lx + w + 12, y + 104, 14f, 14f, box); c.drawText(l, lx, y + 92, txt)
        }
    }
}

