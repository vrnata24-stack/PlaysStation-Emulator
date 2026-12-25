package com.example.ps1hd

import android.graphics.Color
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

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

    // Volby vylepseni grafiky a ovladace
    private var resolutionScale = 3 // 3x = 720p HD
    private var enablePgxp = true
    private var enableSmoothTex = true
    private var enableWidescreen = false
    private var enableAnalogPad = true

    // Stav DualShock 4 pro kombinaci L3 + R3 (navrat do menu) a slouceni vstupu
    private var l3Down = false
    private var r3Down = false
    private var dpadKey = BooleanArray(4)
    private var dpadHat = BooleanArray(4)
    private var dpadStick = BooleanArray(4)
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
            text = "PS1 HD Emulátor (DualShock 4 Edition)"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }
        root.addView(title)

        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#90CAF9"))
            setPadding(0, 0, 0, 24)
        }
        root.addView(statusText)

        // Vyber rozliseni 1x az 5x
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
                setPadding(12, 16, 12, 16)
                setOnCheckedChangeListener { _, checked -> onChange(checked) }
            }
            root.addView(cb)
        }

        addToggle("PGXP korekce geometrie (odstraní třesení 3D polygonů)", enablePgxp) { enablePgxp = it }
        addToggle("Bilineární vyhlazování textur", enableSmoothTex) { enableSmoothTex = it }
        addToggle("Širokoúhlý režim 16:9 (Widescreen hack)", enableWidescreen) { enableWidescreen = it }
        addToggle("Analogový režim DualShock (vypněte jen u nejstarších PS1 her)", enableAnalogPad) { enableAnalogPad = it }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 24, 0, 12)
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
            text = "Tip pro ovladač z PS4: Spárujte DualShock 4 přes Bluetooth (podržte Share + PS tlačítko). " +
                   "Během hraní se do tohoto menu vrátíte současným stiskem páček L3 + R3 nebo tlačítka PS."
            textSize = 13f
            setTextColor(Color.GRAY)
            setPadding(0, 16, 0, 0)
        }
        root.addView(hint)

        menuLayout = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#12151C"))
            addView(root)
        }
        setContentView(menuLayout)
    }

    private fun updateBiosStatus() {
        val biosReady = File(sysDir, "scph5501.bin").exists()
        val padName = findConnectedGamepadName()
        val biosMsg = if (biosReady) "BIOS: Nahrán a připraven" else "BIOS: Chybí (nahrajte např. scph5501.bin)"
        val padMsg = if (padName != null) "Ovladač: Připojen ($padName)" else "Ovladač: Nepřipojen (připojte DualShock 4)"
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
                // Vycisteni predchozi docasne hry pro usporu mista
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

    private fun launchEmulationSurface(gamePath: String) {
        val corePath = File(applicationInfo.nativeLibraryDir, "libswanstation.so").absolutePath
        isPlaying = true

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

        glView = surface
        setContentView(surface)
        surface.requestFocus()
    }

    private fun exitGameToMenu() {
        if (!isPlaying) return
        isPlaying = false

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
            KeyEvent.KEYCODE_BUTTON_A -> NativeEmulator.setButton(0, down)       // Krizek (Cross)
            KeyEvent.KEYCODE_BUTTON_B -> NativeEmulator.setButton(8, down)       // Kolecko (Circle)
            KeyEvent.KEYCODE_BUTTON_X -> NativeEmulator.setButton(1, down)       // Ctverecek (Square)
            KeyEvent.KEYCODE_BUTTON_Y -> NativeEmulator.setButton(9, down)       // Trojuhelnik (Triangle)
            KeyEvent.KEYCODE_BUTTON_SELECT -> NativeEmulator.setButton(2, down)  // Share -> Select
            KeyEvent.KEYCODE_BUTTON_START -> NativeEmulator.setButton(3, down)   // Options -> Start
            KeyEvent.KEYCODE_BUTTON_L1 -> NativeEmulator.setButton(10, down)     // L1
            KeyEvent.KEYCODE_BUTTON_R1 -> NativeEmulator.setButton(11, down)     // R1
            KeyEvent.KEYCODE_BUTTON_L2 -> { l2Key = down; syncTriggers() }
            KeyEvent.KEYCODE_BUTTON_R2 -> { r2Key = down; syncTriggers() }
            KeyEvent.KEYCODE_BUTTON_THUMBL -> {
                l3Down = down
                NativeEmulator.setButton(14, down)
                if (l3Down && r3Down) exitGameToMenu()
            }
            KeyEvent.KEYCODE_BUTTON_THUMBR -> {
                r3Down = down
                NativeEmulator.setButton(15, down)
                if (l3Down && r3Down) exitGameToMenu()
            }
            KeyEvent.KEYCODE_DPAD_UP -> { dpadKey[0] = down; syncDpad() }
            KeyEvent.KEYCODE_DPAD_DOWN -> { dpadKey[1] = down; syncDpad() }
            KeyEvent.KEYCODE_DPAD_LEFT -> { dpadKey[2] = down; syncDpad() }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { dpadKey[3] = down; syncDpad() }
            else -> return true
        }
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

        NativeEmulator.setAnalog(0, 0, (lx * 32767f).toInt().toShort())
        NativeEmulator.setAnalog(0, 1, (ly * 32767f).toInt().toShort())
        NativeEmulator.setAnalog(1, 0, (rx * 32767f).toInt().toShort())
        NativeEmulator.setAnalog(1, 1, (ry * 32767f).toInt().toShort())

        // V digitalnim rezimu funguje leva packa zaroven jako smerovy kriz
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
        syncDpad()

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
        syncTriggers()

        return true
    }

    private fun syncDpad() {
        NativeEmulator.setButton(4, dpadKey[0] || dpadHat[0] || dpadStick[0]) // Nahoru
        NativeEmulator.setButton(5, dpadKey[1] || dpadHat[1] || dpadStick[1]) // Dolu
        NativeEmulator.setButton(6, dpadKey[2] || dpadHat[2] || dpadStick[2]) // Doleva
        NativeEmulator.setButton(7, dpadKey[3] || dpadHat[3] || dpadStick[3]) // Doprava
    }

    private fun syncTriggers() {
        NativeEmulator.setButton(12, l2Key || l2Axis)
        NativeEmulator.setButton(13, r2Key || r2Axis)
    }

    private fun applyDeadzone(v: Float, dz: Float = 0.12f): Float = if (abs(v) < dz) 0f else v

    override fun onDestroy() {
        if (isPlaying) exitGameToMenu()
        super.onDestroy()
    }
}
