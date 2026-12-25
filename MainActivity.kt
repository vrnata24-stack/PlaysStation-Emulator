package com.example.ps1hd

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object NativeEmulator {
    init {
        System.loadLibrary("ps1bridge")
    }
    external fun startGame(
        corePath: String, gamePath: String, sysDir: String, saveDir: String,
        resScale: Int, pgxp: Boolean, smoothTex: Boolean, widescreen: Boolean, analogPad: Boolean
    ): Boolean
    external fun onSurfaceChangedNative(w: Int, h: Int)
    external fun setDisplayAdjust(offsetX: Float, offsetY: Float, zoom: Float)
    external fun stepFrame()
    external fun stopGame()
    external fun setButton(id: Int, pressed: Boolean)
    external fun setAnalog(stick: Int, axis: Int, value: Short)
}

class MainActivity : AppCompatActivity() {

    private lateinit var sysDir: File
    private lateinit var saveDir: File
    private lateinit var romDir: File

    private lateinit var menuLayout: ScrollView
    private lateinit var statusText: TextView
    private lateinit var diagText: TextView
    private var glView: GLSurfaceView? = null
    private var touchOverlay: TouchGamepadOverlay? = null
    private var isPlaying = false
    private var currentGamePath: String? = null

    private var surfaceW = 0
    private var surfaceH = 0

    // Bezpecne okraje displeje (vyrezy pro kameru, zaoblene rohy, gesta)
    private var safeLeft = 0f
    private var safeTop = 0f
    private var safeRight = 0f
    private var safeBottom = 0f

    // Volby vylepseni grafiky a ovladani
    private var resolutionScale = 3 // 3x = 720p HD
    private var enablePgxp = true
    private var enableSmoothTex = true
    private var enableWidescreen = false
    private var enableAnalogPad = true
    private var showTouchControls = true

    // Kalibrace obrazu
    private var displayOffsetX = 0f // -0.25 .. +0.25
    private var displayOffsetY = 0f // -0.25 .. +0.25
    private var displayZoom = 1.0f  // 0.70 .. 1.20

    // Oddelene stavy pro fyzicky ovladac (DualShock 4) a dotykove ovladani na displeji
    private val padButtons = BooleanArray(16)
    private val touchButtons = BooleanArray(16)
    private val padAnalog = Array(2) { FloatArray(2) }
    private val touchAnalog = Array(2) { FloatArray(2) }

    private var l3Down = false
    private var r3Down = false
    private val dpadKey = BooleanArray(4)
    private val dpadHat = BooleanArray(4)
    private val dpadStick = BooleanArray(4)
    private var l2Key = false
    private var r2Key = false
    private var l2Axis = false
    private var r2Axis = false

    private val pickBiosLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { copyBiosFile(it) }
    }

    private val pickGameLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { prepareAndStartGame(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        sysDir = File(filesDir, "system").apply { mkdirs() }
        saveDir = File(filesDir, "saves").apply { mkdirs() }
        romDir = File(getExternalFilesDir(null) ?: filesDir, "roms").apply { mkdirs() }

        loadPrefs()
        buildMenuUi()
        updateBiosStatus()
        updateDiagnosticsText()

        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val minPad = (14f * resources.displayMetrics.density)
            safeLeft = max(cutout.left, bars.left).toFloat() + minPad
            safeTop = max(cutout.top, bars.top).toFloat() + minPad
            safeRight = max(cutout.right, bars.right).toFloat() + minPad
            safeBottom = max(cutout.bottom, bars.bottom).toFloat() + minPad
            touchOverlay?.setSafeInsets(safeLeft, safeTop, safeRight, safeBottom)
            updateDiagnosticsText()
            insets
        }
    }

    private fun loadPrefs() {
        val prefs = getSharedPreferences("ps1hd_prefs", Context.MODE_PRIVATE)
        resolutionScale = prefs.getInt("res", 3).coerceIn(1, 5)
        enablePgxp = prefs.getBoolean("pgxp", true)
        enableSmoothTex = prefs.getBoolean("smooth", true)
        enableWidescreen = prefs.getBoolean("widescreen", false)
        enableAnalogPad = prefs.getBoolean("analog", true)
        showTouchControls = prefs.getBoolean("touch", true)
        displayOffsetX = prefs.getFloat("offsetX", 0f).coerceIn(-0.25f, 0.25f)
        displayOffsetY = prefs.getFloat("offsetY", 0f).coerceIn(-0.25f, 0.25f)
        displayZoom = prefs.getFloat("zoom", 1.0f).coerceIn(0.70f, 1.20f)
    }

    private fun savePrefs() {
        getSharedPreferences("ps1hd_prefs", Context.MODE_PRIVATE).edit()
            .putInt("res", resolutionScale)
            .putBoolean("pgxp", enablePgxp)
            .putBoolean("smooth", enableSmoothTex)
            .putBoolean("widescreen", enableWidescreen)
            .putBoolean("analog", enableAnalogPad)
            .putBoolean("touch", showTouchControls)
            .putFloat("offsetX", displayOffsetX)
            .putFloat("offsetY", displayOffsetY)
            .putFloat("zoom", displayZoom)
            .apply()
    }

    private fun applyDisplayAdjustToNative() {
        val view = glView
        if (isPlaying && view != null) {
            view.queueEvent {
                NativeEmulator.setDisplayAdjust(displayOffsetX, displayOffsetY, displayZoom)
            }
        }
        updateDiagnosticsText()
    }

    private fun updateDiagnosticsText() {
        if (!::diagText.isInitialized) return
        val oxPct = (displayOffsetX * 100f).roundToInt()
        val oyPct = (displayOffsetY * 100f).roundToInt()
        val zoomPct = (displayZoom * 100f).roundToInt()
        diagText.text =
            "GL: ${surfaceW}x${surfaceH} | Safe: L=${safeLeft.roundToInt()} T=${safeTop.roundToInt()} " +
            "R=${safeRight.roundToInt()} B=${safeBottom.roundToInt()} \vert{} Adj: X=${oxPct}% Y=${oyPct}\% Z=${zoomPct}%"
    }

    private fun buildMenuUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 36, 48, 36)
            setBackgroundColor(Color.parseColor("#12151C"))
        }

        val title = TextView(this).apply {
            text = "PS1 HD Emulátor (Safe-Area + Kalibrace + DS4)"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 12)
        }
        root.addView(title)

        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#90CAF9"))
            setPadding(0, 0, 0, 8)
        }
        root.addView(statusText)

        diagText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#A5D6A7"))
            setPadding(0, 0, 0, 18)
        }
        root.addView(diagText)

        val resLabel = TextView(this).apply {
            text = "Vnitřní rozlišení 3D grafiky:"
            setTextColor(Color.LTGRAY)
        }
        root.addView(resLabel)

        val resOptions = arrayOf(
            "1× (Originál PS1 – 240p)",
            "2× (480p)",
            "3× (720p HD – doporučeno)",
            "4× (960p)",
            "5× (1080p+ Full HD)"
        )
        val resSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, resOptions)
            setSelection(resolutionScale - 1)
            setBackgroundColor(Color.parseColor("#262B36"))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    (view as? TextView)?.setTextColor(Color.WHITE)
                    resolutionScale = pos + 1
                    savePrefs()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        root.addView(resSpinner)

        fun addToggle(label: String, initial: Boolean, onChange: (Boolean) -> Unit) {
            val cb = CheckBox(this).apply {
                text = label
                isChecked = initial
                setTextColor(Color.WHITE)
                setPadding(12, 12, 12, 12)
                setOnCheckedChangeListener { _, checked ->
                    onChange(checked)
                    savePrefs()
                }
            }
            root.addView
