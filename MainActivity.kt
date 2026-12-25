package com.example.ps1hd

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.opengl.GLSurfaceView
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
import kotlin.math.min

object NativeEmulator {
    init {
        System.loadLibrary("ps1bridge")
    }
    external fun startGame(
        corePath: String, gamePath: String, sysDir: String, saveDir: String,
        resScale: Int, pgxp: Boolean, smoothTex: Boolean, widescreen: Boolean, analogPad: Boolean
    ): Boolean
    external fun onSurfaceChangedNative(w: Int, h: Int)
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
    private var glView: GLSurfaceView? = null
    private var isPlaying = false

    // Volby vylepseni grafiky a ovladani
    private var resolutionScale = 3 // 3x = 720p HD
    private var enablePgxp = true
    private var enableSmoothTex = true
    private var enableWidescreen = false
    private var enableAnalogPad = true
    private var showTouchControls = true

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

        sysDir = File(filesDir, "system").apply { mkdirs() }
        saveDir = File(filesDir, "saves").apply { mkdirs() }
        romDir = File(getExternalFilesDir(null) ?: filesDir, "roms").apply { mkdirs() }

        buildMenuUi()
        updateBiosStatus()
    }

    private fun buildMenuUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 36, 48, 36)
            setBackgroundColor(Color.parseColor("#12151C"))
        }

        val title = TextView(this).apply {
            text = "PS1 HD Emulátor (Touch + DualShock 4)"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }
        root.addView(title)

        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#90CAF9"))
            setPadding(0, 0, 0, 20)
        }
        root.addView(statusText)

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
            setSelection(2)
            setBackgroundColor(Color.parseColor("#262B36"))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    (view as? TextView)?.setTextColor(Color.WHITE)
                    resolutionScale = pos + 1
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
                setPadding(12, 14, 12, 14)
                setOnCheckedChangeListener { _, checked -> onChange(checked) }
            }
            root.addView(cb)
        }

        addToggle("Zobrazit dotykové ovládání na displeji (lze skrýt i ve hře)", showTouchControls) { showTouchControls = it }
        addToggle("PGXP korekce geometrie (odstraní třesení 3D polygonů)", enablePgxp) { enablePgxp = it }
        addToggle("Bilineární vyhlazování textur", enableSmoothTex) { enableSmoothTex = it }
        addToggle("Širokoúhlý režim 16:9 (Widescreen hack)", enableWidescreen) { enableWidescreen = it }
        addToggle("Analogový režim DualShock (vypněte u nejstarších PS1 her jako Crash 1)", enableAnalogPad) { enableAnalogPad = it }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 20, 0, 12)
        }

        val biosBtn = Button(this).apply {
            text = "1. Nahrát PS1 BIOS (.bin)"
            setOnClickListener { pickBiosLauncher.launch(arrayOf("*/*")) }
        }
        val gameBtn = Button(this).apply {
            text = "2. Vybrat a spustit hru (.chd / .pbp / .bin)"
            setOnClickListener { pickGameLauncher.launch(arrayOf("*/*")) }
        }
        btnRow.addView(biosBtn)
        btnRow.addView(Space(this).apply { minimumWidth = 24 })
        btnRow.addView(gameBtn)
        root.addView(btnRow)

        val hint = TextView(this).apply {
            text = "Ovládání: Hrát můžete přímo na dotykovém displeji (podporuje více prstů najednou i virtuální páčky) " +
                   "nebo přes Bluetooth ovladač DualShock 4. Do menu se vrátíte tlačítkem MENU nahoře na displeji nebo stiskem L3 + R3."
            textSize = 13f
            setTextColor(Color.GRAY)
            setPadding(0, 12, 0, 0)
        }
        root.addView(hint)

        menuLayout = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#12151C"))
            addView(root)
        }
        setContentView(menuLayout)
    }

    private fun setImmersiveFullscreen(enabled: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, !enabled)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (enabled) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun updateBiosStatus() {
        val biosReady = File(sysDir, "scph5501.bin").exists()
        val padName = findConnectedGamepadName()
        val biosMsg = if (biosReady) "BIOS: Nahrán a připraven" else "BIOS: Chybí (nahrajte např. scph5501.bin)"
        val padMsg = if (padName != null) "Ovladač: $padName + Dotyk" else "Ovládání: Dotykový displej (DualShock 4 nepřipojen)"
        statusText.text = "$biosMsg   |   $padMsg"
    }

    private fun findConnectedGamepadName(): String? {
        for (id in InputDevice.getDeviceIds()) {
            val dev = InputDevice.getDevice(id) ?: continue
            val src = dev.sources
            if ((src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
                return dev.name
            }
        }
        return null
    }

    private fun getFileName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx)
        }
        return "game.bin"
    }

    private fun copyBiosFile(uri: Uri) {
        try {
            val origName = getFileName(uri).lowercase()
            val mainBios = File(sysDir, "scph5501.bin")
            contentResolver.openInputStream(uri)?.use { input ->
                mainBios.outputStream().use { output -> input.copyTo(output) }
            }
            if (origName.endsWith(".bin") && origName != "scph5501.bin") {
                mainBios.copyTo(File(sysDir, origName), overwrite = true)
            }
            updateBiosStatus()
            Toast.makeText(this, "BIOS úspěšně uložen.", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Chyba při kopírování BIOSu: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun prepareAndStartGame(uri: Uri) {
        if (!File(sysDir, "scph5501.bin").exists()) {
            Toast.makeText(this, "Nejprve nahrajte PS1 BIOS (tlačítko 1).", Toast.LENGTH_LONG).show()
            return
        }

        val fileName = getFileName(uri)
        statusText.text = "Kopíruji hru $fileName do rychlého úložiště..."

        Thread {
            try {
                romDir.listFiles()?.forEach { it.delete() }

                val targetFile = File(romDir, fileName)
                contentResolver.openInputStream(uri)?.use { input ->
                    targetFile.outputStream().use { output -> input.copyTo(output) }
                }

                var launchFile = targetFile
                if (fileName.lowercase().endsWith(".bin")) {
                    val cueFile = File(romDir, fileName.substringBeforeLast('.') + ".cue")
                    cueFile.writeText(
                        "FILE \"${targetFile.name}\" BINARY\n" +
                        "  TRACK 01 MODE2/2352\n" +
                        "    INDEX 01 00:00:00\n"
                    )
                    launchFile = cueFile
                }

                runOnUiThread { launchEmulationSurface(launchFile.absolutePath) }
            } catch (e: Exception) {
                runOnUiThread {
                    updateBiosStatus()
                    Toast.makeText(this, "Chyba načtení hry: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun resetAllInputs() {
        padButtons.fill(false)
        touchButtons.fill(false)
        dpadKey.fill(false)
        dpadHat.fill(false)
        dpadStick.fill(false)
        l2Key = false; r2Key = false; l2Axis = false; r2Axis = false
        l3Down = false; r3Down = false
        for (s in 0..1) {
            for (a in 0..1) {
                padAnalog[s][a] = 0f
                touchAnalog[s][a] = 0f
            }
        }
        syncInputsToNative()
    }

    fun updateTouchState(newButtons: BooleanArray, lx: Float, ly: Float, rx: Float, ry: Float) {
        for (i in 0..15) {
            touchButtons[i] = newButtons[i]
        }
        touchAnalog[0][0] = lx
        touchAnalog[0][1] = ly
        touchAnalog[1][0] = rx
        touchAnalog[1][1] = ry
        syncInputsToNative()
    }

    private fun syncInputsToNative() {
        for (i in 0..15) {
            NativeEmulator.setButton(i, padButtons[i] || touchButtons[i])
        }
        for (s in 0..1) {
            for (a in 0..1) {
                val pVal = padAnalog[s][a]
                val tVal = touchAnalog[s][a]
                val chosen = if (abs(tVal) >= abs(pVal)) tVal else pVal
                val shortVal = (chosen * 32767f).toInt().coerceIn(-32767, 32767).toShort()
                NativeEmulator.setAnalog(s, a, shortVal)
            }
        }
    }

    private fun launchEmulationSurface(gamePath: String) {
        val corePath = File(applicationInfo.nativeLibraryDir, "libswanstation.so").absolutePath
        resetAllInputs()
        isPlaying = true
        setImmersiveFullscreen(true)

        val surface = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            setEGLConfigChooser(8, 8, 8, 8, 16, 8)
            isFocusable = true
            isFocusableInTouchMode = true

            setRenderer(object : GLSurfaceView.Renderer {
                override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
                    val ok = NativeEmulator.startGame(
                        corePath, gamePath, sysDir.absolutePath, saveDir.absolutePath,
                        resolutionScale, enablePgxp, enableSmoothTex, enableWidescreen, enableAnalogPad
                    )
                    if (!ok) {
                        runOnUiThread {
                            Toast.makeText(
                                this@MainActivity,
                                "Hru se nepodařilo spustit (ověřte BIOS nebo zkuste formát .chd / .pbp).",
                                Toast.LENGTH_LONG
                            ).show()
                            exitGameToMenu()
                        }
                    }
                }

                override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
                    NativeEmulator.onSurfaceChangedNative(width, height)
                }

                override fun onDrawFrame(gl: GL10?) {
                    NativeEmulator.stepFrame()
                }
            })
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }

        val touchOverlay = TouchGamepadOverlay(
            context = this,
            analogEnabled = enableAnalogPad,
            initiallyVisible = showTouchControls,
            onInputUpdate = { btns, lx, ly, rx, ry -> updateTouchState(btns, lx, ly, rx, ry) },
            onExitRequested = { exitGameToMenu() }
        )

        val container = FrameLayout(this).apply {
            val match = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            addView(surface, match)
            addView(touchOverlay, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }

        glView = surface
        setContentView(container)
        surface.requestFocus()
    }

    private fun exitGameToMenu() {
        if (!isPlaying) return
        isPlaying = false
        resetAllInputs()
        setImmersiveFullscreen(false)

        glView?.let { view ->
            val latch = CountDownLatch(1)
            view.queueEvent {
                NativeEmulator.stopGame()
                latch.countDown()
            }
            latch.await(1500, TimeUnit.MILLISECONDS)
            view.onPause()
        }
        glView = null
        setContentView(menuLayout)
        updateBiosStatus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!isPlaying) return super.dispatchKeyEvent(event)

        val src = event.source
        val isPad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                    (src and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD ||
                    (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

        if (!isPad) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                exitGameToMenu()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        if (event.repeatCount > 0) return true
        val down = event.action == KeyEvent.ACTION_DOWN

        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE && down) {
            exitGameToMenu()
            return true
        }

        when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> padButtons[0] = down       // Krizek (Cross)
            KeyEvent.KEYCODE_BUTTON_B -> padButtons[8] = down       // Kolecko (Circle)
            KeyEvent.KEYCODE_BUTTON_X -> padButtons[1] = down       // Ctverecek (Square)
            KeyEvent.KEYCODE_BUTTON_Y -> padButtons[9] = down       // Trojuhelnik (Triangle)
            KeyEvent.KEYCODE_BUTTON_SELECT -> padButtons[2] = down  // Share -> Select
            KeyEvent.KEYCODE_BUTTON_START -> padButtons[3] = down   // Options -> Start
            KeyEvent.KEYCODE_BUTTON_L1 -> padButtons[10] = down     // L1
            KeyEvent.KEYCODE_BUTTON_R1 -> padButtons[11] = down     // R1
            KeyEvent.KEYCODE_BUTTON_L2 -> { l2Key = down; syncPadTriggers() }
            KeyEvent.KEYCODE_BUTTON_R2 -> { r2Key = down; syncPadTriggers() }
            KeyEvent.KEYCODE_BUTTON_THUMBL -> {
                l3Down = down
                padButtons[14] = down
                if (l3Down && r3Down) { exitGameToMenu(); return true }
            }
            KeyEvent.KEYCODE_BUTTON_THUMBR -> {
                r3Down = down
                padButtons[15] = down
                if (l3Down && r3Down) { exitGameToMenu(); return true }
            }
            KeyEvent.KEYCODE_DPAD_UP -> { dpadKey[0] = down; syncPadDpad() }
            KeyEvent.KEYCODE_DPAD_DOWN -> { dpadKey[1] = down; syncPadDpad() }
            KeyEvent.KEYCODE_DPAD_LEFT -> { dpadKey[2] = down; syncPadDpad() }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { dpadKey[3] = down; syncPadDpad() }
            else -> return true
        }
        syncInputsToNative()
        return true
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (!isPlaying) return super.dispatchGenericMotionEvent(event)
        val isJoy = (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (!isJoy || event.action != MotionEvent.ACTION_MOVE) {
            return super.dispatchGenericMotionEvent(event)
        }

        val lx = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X))
        val ly = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y))
        val rx = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Z))
        val ry = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_RZ))

        padAnalog[0][0] = lx
        padAnalog[0][1] = ly
        padAnalog[1][0] = rx
        padAnalog[1][1] = ry

        if (!enableAnalogPad) {
            dpadStick[0] = ly < -0.45f
            dpadStick[1] = ly > 0.45f
            dpadStick[2] = lx < -0.45f
            dpadStick[3] = lx > 0.45f
        } else {
            dpadStick.fill(false)
        }

        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        dpadHat[0] = hatY < -0.5f
        dpadHat[1] = hatY > 0.5f
        dpadHat[2] = hatX < -0.5f
        dpadHat[3] = hatX > 0.5f
        syncPadDpad()

        val lTrig = maxOf(
            event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE)
        )
        val rTrig = maxOf(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS)
        )
        l2Axis = lTrig > 0.35f
        r2Axis = rTrig > 0.35f
        syncPadTriggers()

        syncInputsToNative()
        return true
    }

    private fun syncPadDpad() {
        padButtons[4] = dpadKey[0] || dpadHat[0] || dpadStick[0] // Nahoru
        padButtons[5] = dpadKey[1] || dpadHat[1] || dpadStick[1] // Dolu
        padButtons[6] = dpadKey[2] || dpadHat[2] || dpadStick[2] // Doleva
        padButtons[7] = dpadKey[3] || dpadHat[3] || dpadStick[3] // Doprava
    }

    private fun syncPadTriggers() {
        padButtons[12] = l2Key || l2Axis
        padButtons[13] = r2Key || r2Axis
    }

    private fun applyDeadzone(v: Float, dz: Float = 0.12f): Float = if (abs(v) < dz) 0f else v

    override fun onDestroy() {
        if (isPlaying) exitGameToMenu()
        super.onDestroy()
    }
}

/**
 * Polopruhledny vicedotykovy (multi-touch) PlayStation ovladac primo na displeji telefonu.
 */
class TouchGamepadOverlay(
    context: Context,
    private val analogEnabled: Boolean,
    initiallyVisible: Boolean,
    private val onInputUpdate: (BooleanArray, Float, Float, Float, Float) -> Unit,
    private val onExitRequested: () -> Unit
) : View(context) {

    private var controlsVisible = initiallyVisible
    private val activeButtons = BooleanArray(16)

    // Sledovani prstu na levem a pravem analogovem joysticku
    private var leftStickPointerId = -1
    private var rightStickPointerId = -1
    private var leftStickX = 0f
    private var leftStickY = 0f
    private var rightStickX = 0f
    private var rightStickY = 0f

    // Geometrie rozlozeni podle velikosti obrazovky
    private val rectL2 = RectF()
    private val rectL1 = RectF()
    private val rectR1 = RectF()
    private val rectR2 = RectF()
    private val rectSelect = RectF()
    private val rectMenu = RectF()
    private val rectToggle = RectF()
    private val rectStart = RectF()
    private val rectL3 = RectF()
    private val rectR3 = RectF()

    private var dpadCx = 0f
    private var dpadCy = 0f
    private var dpadRadius = 0f

    private var abCx = 0f
    private var abCy = 0f
    private var abOffset = 0f
    private var faceBtnRadius = 0f

    private var laCx = 0f
    private var laCy = 0f
    private var raCx = 0f
    private var raCy = 0f
    private var stickRadius = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val symbolPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 240, 244, 255)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val triPath = Path()
    private val dpadArmRect = RectF()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val base = min(wf, hf)

        // Horni ramenni tlacitka L2, L1, R1, R2
        val topY = hf * 0.035f
        val shH = hf * 0.115f
        val shW = base * 0.18f
        val padEdge = base * 0.04f
        val gap = base * 0.022f

        rectL2.set(padEdge, topY, padEdge + shW, topY + shH)
        rectL1.set(padEdge + shW + gap, topY, padEdge + shW * 2f + gap, topY + shH)

        rectR2.set(wf - padEdge - shW, topY, wf - padEdge, topY + shH)
        rectR1.set(wf - padEdge - shW * 2f - gap, topY, wf - padEdge - shW - gap, topY + shH)

        // Stredova horni lista: SELECT | MENU | DOTYK | START
        val pillH = hf * 0.082f
        val pillW = base * 0.145f
        val pillGap = base * 0.016f
        val centerX = wf * 0.5f

        rectMenu.set(centerX - pillW - pillGap * 0.5f, topY, centerX - pillGap * 0.5f, topY + pillH)
        rectToggle.set(centerX + pillGap * 0.5f, topY, centerX + pillW + pillGap * 0.5f, topY + pillH)
        rectSelect.set(rectMenu.left - pillW - pillGap, topY, rectMenu.left - pillGap, topY + pillH)
        rectStart.set(rectToggle.right + pillGap, topY, rectToggle.right + pillW + pillGap, topY + pillH)

        // D-Pad vlevo a akcni PS1 tlacitka vpravo (kotveno od okraju pro pohodlny dosah palcu)
        dpadCx = base * 0.22f
        dpadCy = hf * 0.52f
        dpadRadius = base * 0.165f

        abCx = wf - base * 0.22f
        abCy = hf * 0.52f
        abOffset = base * 0.12f
        faceBtnRadius = base * 0.068f

        // Virtualni analogove packy dole blize ke stredu
        stickRadius = base * 0.115f
        laCx = base * 0.44f
        laCy = hf * 0.79f
        raCx = wf - base * 0.44f
        raCy = hf * 0.79f

        // Mala tlacitka L3 a R3 v analogovem rezimu
        val l3W = base * 0.10f
        val l3H = hf * 0.075f
        rectL3.set(laCx + stickRadius + gap, hf * 0.85f, laCx + stickRadius + gap + l3W, hf * 0.85f + l3H)
        rectR3.set(raCx - stickRadius - gap - l3W, hf * 0.85f, raCx - stickRadius - gap, hf * 0.85f + l3H)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Horni tlacitka MENU a DOTYK kreslime vzdy (aby slo ovladani kdykoliv znovu zapnout)
        drawRectButton(canvas, rectMenu, "MENU", false, smallText = true)
        drawRectButton(canvas, rectToggle, if (controlsVisible) "SKRÝT" else "DOTYK", !controlsVisible, smallText = true)

        if (!controlsVisible) return

        // Select, Start a ramenni tlacitka L1/L2/R1/R2
        drawRectButton(canvas, rectSelect, "SELECT", activeButtons[2], smallText = true)
        drawRectButton(canvas, rectStart, "START", activeButtons[3], smallText = true)
        drawRectButton(canvas, rectL2, "L2", activeButtons[12], smallText = false)
        drawRectButton(canvas, rectL1, "L1", activeButtons[10], smallText = false)
        drawRectButton(canvas, rectR1, "R1", activeButtons[11], smallText = false)
        drawRectButton(canvas, rectR2, "R2", activeButtons[13], smallText = false)

        // 8-smerovy D-Pad
        drawDpad(canvas)

        // 4 akcni tlacitka PlayStation: Trojuhelnik (9), Kolecko (8), Krizek (0), Ctverecek (1)
        drawFaceButton(canvas, abCx, abCy - abOffset, 9, Color.rgb(64, 224, 160))   // Trojuhelnik
        drawFaceButton(canvas, abCx + abOffset, abCy, 8, Color.rgb(255, 105, 105)) // Kolecko
        drawFaceButton(canvas, abCx, abCy + abOffset, 0, Color.rgb(105, 180, 255)) // Krizek
        drawFaceButton(canvas, abCx - abOffset, abCy, 1, Color.rgb(245, 135, 220)) // Ctverecek

        // Leva analogova packa je k dispozici vzdy (v digitalnim rezimu ovlada kříž)
        drawAnalogStick(canvas, laCx, laCy, leftStickX, leftStickY, leftStickPointerId != -1)

        // Prava analogova packa a L3/R3 v rezimu DualShock
        if (analogEnabled) {
            drawAnalogStick(canvas, raCx, raCy, rightStickX, rightStickY, rightStickPointerId != -1)
            drawRectButton(canvas, rectL3, "L3", activeButtons[14], smallText = true)
            drawRectButton(canvas, rectR3, "R3", activeButtons[15], smallText = true)
        }
    }

    private fun drawRectButton(canvas: Canvas, rect: RectF, label: String, pressed: Boolean, smallText: Boolean) {
        fillPaint.color = if (pressed) Color.argb(185, 65, 130, 235) else Color.argb(90, 20, 24, 34)
        strokePaint.color = if (pressed) Color.argb(235, 170, 215, 255) else Color.argb(140, 210, 220, 235)
        val corner = rect.height() * 0.32f
        canvas.drawRoundRect(rect, corner, corner, fillPaint)
        canvas.drawRoundRect(rect, corner, corner, strokePaint)

        textPaint.textSize = if (smallText) rect.height() * 0.36f else rect.height() * 0.42f
        val textY = rect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(label, rect.centerX(), textY, textPaint)
    }

    private fun drawDpad(canvas: Canvas) {
        // Jemny podkladovy kruh pro snadne trefeni diagonal
        fillPaint.color = Color.argb(45, 15, 18, 26)
        canvas.drawCircle(dpadCx, dpadCy, dpadRadius, fillPaint)

        val armThick = dpadRadius * 0.52f
        val armLen = dpadRadius * 0.92f
        val gap = dpadRadius * 0.14f
        val r = armThick * 0.22f

        fun drawArm(left: Float, top: Float, right: Float, bottom: Float, pressed: Boolean) {
            dpadArmRect.set(left, top, right, bottom)
            fillPaint.color = if (pressed) Color.argb(195, 65, 130, 235) else Color.argb(105, 24, 28, 40)
            strokePaint.color = if (pressed) Color.argb(235, 175, 220, 255) else Color.argb(145, 210, 220, 235)
            canvas.drawRoundRect(dpadArmRect, r, r, fillPaint)
            canvas.drawRoundRect(dpadArmRect, r, r, strokePaint)
        }

        // Nahoru (4), Dolu (5), Doleva (6), Doprava (7)
        drawArm(dpadCx - armThick * 0.5f, dpadCy - armLen, dpadCx + armThick * 0.5f, dpadCy - gap, activeButtons[4])
        drawArm(dpadCx - armThick * 0.5f, dpadCy + gap, dpadCx + armThick * 0.5f, dpadCy + armLen, activeButtons[5])
        drawArm(dpadCx - armLen, dpadCy - armThick * 0.5f, dpadCx - gap, dpadCy + armThick * 0.5f, activeButtons[6])
        drawArm(dpadCx + gap, dpadCy - armThick * 0.5f, dpadCx + armLen, dpadCy + armThick * 0.5f, activeButtons[7])
    }

    private fun drawFaceButton(canvas: Canvas, cx: Float, cy: Float, btnId: Int, accentColor: Int) {
        val pressed = activeButtons[btnId]
        fillPaint.color = if (pressed) Color.argb(195, 65, 130, 235) else Color.argb(105, 20, 24, 34)
        strokePaint.color = Color.argb(if (pressed) 245 else 175, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))

        canvas.drawCircle(cx, cy, faceBtnRadius, fillPaint)
        canvas.drawCircle(cx, cy, faceBtnRadius, strokePaint)

        symbolPaint.color = strokePaint.color
        val s = faceBtnRadius * 0.42f
        when (btnId) {
            9 -> { // Trojuhelnik
                triPath.reset()
                triPath.moveTo(cx, cy - s)
                triPath.lineTo(cx - s * 0.95f, cy + s * 0.78f)
                triPath.lineTo(cx + s * 0.95f, cy + s * 0.78f)
                triPath.close()
                canvas.drawPath(triPath, symbolPaint)
            }
            8 -> { // Kolecko
                canvas.drawCircle(cx, cy, s * 0.88f, symbolPaint)
            }
            0 -> { // Krizek
                val k = s * 0.78f
                canvas.drawLine(cx - k, cy - k, cx + k, cy + k, symbolPaint)
                canvas.drawLine(cx + k, cy - k, cx - k, cy + k, symbolPaint)
            }
            1 -> { // Ctverecek
                val q = s * 0.78f
                canvas.drawRect(cx - q, cy - q, cx + q, cy + q, symbolPaint)
            }
        }
    }

    private fun drawAnalogStick(canvas: Canvas, cx: Float, cy: Float, normX: Float, normY: Float, active: Boolean) {
        fillPaint.color = Color.argb(65, 18, 22, 32)
        strokePaint.color = if (active) Color.argb(210, 130, 195, 255) else Color.argb(120, 200, 210, 225)
        canvas.drawCircle(cx, cy, stickRadius, fillPaint)
        canvas.drawCircle(cx, cy, stickRadius, strokePaint)

        val knobCx = cx + normX * (stickRadius * 0.58f)
        val knobCy = cy + normY * (stickRadius * 0.58f)
        val knobR = stickRadius * 0.46f
        fillPaint.color = if (active) Color.argb(200, 80, 150, 245) else Color.argb(135, 210, 220, 235)
        canvas.drawCircle(knobCx, knobCy, knobR, fillPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val actionIdx = event.actionIndex

        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            val px = event.getX(actionIdx)
            val py = event.getY(actionIdx)
            val pid = event.getPointerId(actionIdx)

            // Horni tlacitka MENU a SKRYT/DOTYK reaguji na klepnuti okamzite
            if (rectMenu.contains(px, py)) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                releaseAllTouchInputs()
                onExitRequested()
                return true
            }
            if (rectToggle.contains(px, py)) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                controlsVisible = !controlsVisible
                if (!controlsVisible) releaseAllTouchInputs()
                invalidate()
                return true
            }

            if (controlsVisible) {
                if (leftStickPointerId == -1 && hypot(px - laCx, py - laCy) <= stickRadius * 1.15f) {
                    leftStickPointerId = pid
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                } else if (analogEnabled && rightStickPointerId == -1 && hypot(px - raCx, py - raCy) <= stickRadius * 1.15f) {
                    rightStickPointerId = pid
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
            }
        }

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            releaseAllTouchInputs()
            invalidate()
            return true
        }

        if (action == MotionEvent.ACTION_POINTER_UP) {
            val liftedId = event.getPointerId(actionIdx)
            if (liftedId == leftStickPointerId) leftStickPointerId = -1
            if (liftedId == rightStickPointerId) rightStickPointerId = -1
        }

        if (!controlsVisible) return false

        val nextButtons = BooleanArray(16)
        var nextLx = 0f
        var nextLy = 0f
        var nextRx = 0f
        var nextRy = 0f

        for (i in 0 until event.pointerCount) {
            if (action == MotionEvent.ACTION_POINTER_UP && i == actionIdx) continue

            val pid = event.getPointerId(i)
            val px = event.getX(i)
            val py = event.getY(i)

            // 1. Sledovani prstu na levem joysticku
            if (pid == leftStickPointerId) {
                val dx = px - laCx
                val dy = py - laCy
                val dist = hypot(dx, dy)
                val maxDist = stickRadius * 0.85f
                if (dist > 0.001f) {
                    val clamped = min(dist, maxDist) / maxDist
                    nextLx = (dx / dist) * clamped
                    nextLy = (dy / dist) * clamped
                }
                // V digitalnim rezimu (napr. Crash Bandicoot 1) leva packa automaticky spousti smerovy kriz
                if (!analogEnabled) {
                    if (nextLy < -0.35f) nextButtons[4] = true
                    if (nextLy > 0.35f) nextButtons[5] = true
                    if (nextLx < -0.35f) nextButtons[6] = true
                    if (nextLx > 0.35f) nextButtons[7] = true
                    nextLx = 0f
                    nextLy = 0f
                }
                continue
            }

            // 2. Sledovani prstu na pravem joysticku
            if (analogEnabled && pid == rightStickPointerId) {
                val dx = px - raCx
                val dy = py - raCy
                val dist = hypot(dx, dy)
                val maxDist = stickRadius * 0.85f
                if (dist > 0.001f) {
                    val clamped = min(dist, maxDist) / maxDist
                    nextRx = (dx / dist) * clamped
                    nextRy = (dy / dist) * clamped
                }
                continue
            }

            // 3. 8-smerovy D-Pad
            val dpadDx = px - dpadCx
            val dpadDy = py - dpadCy
            val dpadDist = hypot(dpadDx, dpadDy)
            if (dpadDist <= dpadRadius * 1.18f && dpadDist >= dpadRadius * 0.20f) {
                val nx = dpadDx / dpadDist
                val ny = dpadDy / dpadDist
                if (ny < -0.38f) nextButtons[4] = true // Nahoru
                if (ny > 0.38f) nextButtons[5] = true  // Dolu
                if (nx < -0.38f) nextButtons[6] = true // Doleva
                if (nx > 0.38f) nextButtons[7] = true  // Doprava
                continue
            }

            // 4. Akcni tlacitka (mirne rozsireny dosah 1.22x dovoluje stisknout 2 sousedni tlacitka jednim palcem)
            val hitR = faceBtnRadius * 1.22f
            var hitFace = false
            if (hypot(px - abCx, py - (abCy - abOffset)) <= hitR) { nextButtons[9] = true; hitFace = true }
            if (hypot(px - (abCx + abOffset), py - abCy) <= hitR) { nextButtons[8] = true; hitFace = true }
            if (hypot(px - abCx, py - (abCy + abOffset)) <= hitR) { nextButtons[0] = true; hitFace = true }
            if (hypot(px - (abCx - abOffset), py - abCy) <= hitR) { nextButtons[1] = true; hitFace = true }
            if (hitFace) continue

            // 5. Ramenni a systemova tlacitka
            if (rectL1.contains(px, py)) nextButtons[10] = true
            else if (rectL2.contains(px, py)) nextButtons[12] = true
            else if (rectR1.contains(px, py)) nextButtons[11] = true
            else if (rectR2.contains(px, py)) nextButtons[13] = true
            else if (rectSelect.contains(px, py)) nextButtons[2] = true
            else if (rectStart.contains(px, py)) nextButtons[3] = true
            else if (analogEnabled && rectL3.contains(px, py)) nextButtons[14] = true
            else if (analogEnabled && rectR3.contains(px, py)) nextButtons[15] = true
        }

        // Jemna hapticka odezva pri novem stisku libovolneho tlacitka
        var newlyPressed = false
        for (b in 0..15) {
            if (nextButtons[b] && !activeButtons[b]) newlyPressed = true
            activeButtons[b] = nextButtons[b]
        }
        if (newlyPressed) {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }

        leftStickX = nextLx
        leftStickY = nextLy
        rightStickX = nextRx
        rightStickY = nextRy

        onInputUpdate(activeButtons, leftStickX, leftStickY, rightStickX, rightStickY)
        invalidate()
        return true
    }

    private fun releaseAllTouchInputs() {
        leftStickPointerId = -1
        rightStickPointerId = -1
        leftStickX = 0f
        leftStickY = 0f
        rightStickX = 0f
        rightStickY = 0f
        activeButtons.fill(false)
        onInputUpdate(activeButtons, 0f, 0f, 0f, 0f)
    }
}
