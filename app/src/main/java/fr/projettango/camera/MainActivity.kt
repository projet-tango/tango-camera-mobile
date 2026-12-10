package fr.projettango.camera

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.text.Editable
import android.text.TextWatcher
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var state: TextView
    private lateinit var detail: TextView
    private lateinit var dot: View
    private lateinit var preview: ImageView
    private lateinit var previewEmpty: TextView
    private lateinit var live: TextView
    private lateinit var code: EditText
    private lateinit var server: EditText
    private lateinit var startStop: Button
    private lateinit var pairedRow: View
    private lateinit var pairedText: TextView
    private lateinit var pairForm: View
    private lateinit var overlayBtn: View
    private lateinit var batteryBtn: View
    private var lastPreview: ByteArray? = null
    /** The pairing form stays open while the user is changing it, even once connected. */
    private var editingPairing = false
    private var wasConnected = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // No FLAG_KEEP_SCREEN_ON: the screen times out / locks normally to save battery, the
        // foreground service keeps streaming. Opened at boot: show above the lock screen, because
        // Android only lets the service open the camera while the app is visible.
        if (intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) == true && Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        prefs = Prefs(this)
        state = findViewById(R.id.state)
        detail = findViewById(R.id.detail)
        dot = findViewById(R.id.dot)
        preview = findViewById(R.id.preview)
        previewEmpty = findViewById(R.id.previewEmpty)
        live = findViewById(R.id.live)
        code = findViewById(R.id.code)
        server = findViewById(R.id.server)
        startStop = findViewById(R.id.startStop)
        pairedRow = findViewById(R.id.pairedRow)
        pairedText = findViewById(R.id.pairedText)
        pairForm = findViewById(R.id.pairForm)
        overlayBtn = findViewById(R.id.overlayPermission)
        batteryBtn = findViewById(R.id.batteryOptim)

        code.setText(prefs.code)
        server.setText(prefs.server)
        if (prefs.server.isNotEmpty()) server.visibility = View.VISIBLE
        editingPairing = prefs.code.isEmpty()

        // No Save button: a full code applies itself; Done or leaving a field applies it too.
        code.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) {
                val t = e?.toString()?.trim() ?: ""
                if (t.length == CODE_LENGTH && t != prefs.code) applyConnectionFields()
            }
        })
        val applyOnDone = TextView.OnEditorActionListener { v, id, _ ->
            if (id == EditorInfo.IME_ACTION_DONE) { applyConnectionFields(); hideKeyboard(v) }
            false
        }
        code.setOnEditorActionListener(applyOnDone)
        server.setOnEditorActionListener(applyOnDone)
        val applyOnLeave = View.OnFocusChangeListener { _, has -> if (!has) applyConnectionFields() }
        code.onFocusChangeListener = applyOnLeave
        server.onFocusChangeListener = applyOnLeave

        findViewById<Button>(R.id.scan).setOnClickListener { scanQr() }
        findViewById<View>(R.id.advancedToggle).setOnClickListener {
            server.visibility = View.VISIBLE
            server.requestFocus()
        }
        pairedRow.setOnClickListener { editingPairing = true; render() }
        startStop.setOnClickListener {
            if (StreamService.status.running) StreamService.stop(this) else ensurePermissionsThenStart()
        }

        val dedicated = findViewById<View>(R.id.dedicated)
        val chevron = findViewById<View>(R.id.dedicatedChevron)
        findViewById<View>(R.id.dedicatedToggle).setOnClickListener {
            val open = dedicated.visibility != View.VISIBLE
            dedicated.visibility = if (open) View.VISIBLE else View.GONE
            chevron.animate().rotation(if (open) 90f else 0f).setDuration(150).start()
        }
        findViewById<CheckBox>(R.id.bootStart).apply {
            isChecked = prefs.startOnBoot
            setOnCheckedChangeListener { _, c -> prefs.startOnBoot = c }
        }
        findViewById<CheckBox>(R.id.launcherMode).apply {
            isChecked = isLauncherAliasEnabled()
            setOnCheckedChangeListener { _, c -> setLauncherMode(c) }
        }
        overlayBtn.setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        batteryBtn.setOnClickListener {
            @Suppress("BatteryLife")
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }

        handleIntent(intent)
        // Streaming is the default: opening the app (or a reboot) resumes it unless the user pressed Stop.
        if (prefs.streaming) ensurePermissionsThenStart()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** tango-cam://pair?... or the https pairing link opened from another QR scanner app. */
    private fun handleIntent(intent: Intent?) {
        val data = intent?.data ?: return
        applyPairingLink(data.toString())
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 500)
        }
    }

    private fun render() {
        val s = StreamService.status
        val streaming = s.running && s.state == Connection.State.CONNECTED && s.cameraError == null
        startStop.text = getString(if (s.running) R.string.stop else R.string.start)
        if (startStop.tag != s.running) {  // restyle only on change, so the ripple is not reset every refresh
            startStop.tag = s.running
            startStop.setBackgroundResource(if (s.running) R.drawable.btn_outline else R.drawable.btn_primary)
            startStop.setTextColor(getColor(if (s.running) R.color.bone else R.color.ink))
        }

        val where = s.message.ifEmpty { prefs.lastServer }
        val (title, sub, color) = when {
            !s.running -> Triple(getString(R.string.state_stopped), getString(R.string.detail_stopped), R.color.graphite)
            s.cameraError != null -> Triple(getString(R.string.state_camera_error), s.cameraError, R.color.bad)
            s.state == Connection.State.CONNECTED -> Triple(getString(R.string.state_connected), getString(R.string.detail_connected, where), R.color.ok)
            s.state == Connection.State.BAD_CODE -> Triple(getString(R.string.state_bad_code), getString(R.string.detail_bad_code), R.color.bad)
            s.state == Connection.State.BUSY -> Triple(getString(R.string.state_busy), getString(R.string.detail_busy), R.color.warn)
            s.state == Connection.State.CONNECTING -> Triple(getString(R.string.state_connecting, where), "", R.color.warn)
            else -> Triple(getString(R.string.state_searching), getString(R.string.detail_searching), R.color.warn)
        }
        state.text = title
        detail.text = sub
        detail.visibility = if (sub.isNullOrEmpty()) View.GONE else View.VISIBLE
        dot.background.mutate().setTint(getColor(color))

        // preview: only while the camera runs, so a stale frame never passes for a live one
        val jpeg = StreamService.lastJpeg
        if (s.running && jpeg != null && jpeg !== lastPreview) {
            lastPreview = jpeg
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)?.let { preview.setImageBitmap(it) }
        }
        val showImage = s.running && lastPreview != null
        preview.visibility = if (showImage) View.VISIBLE else View.INVISIBLE
        previewEmpty.visibility = if (showImage) View.GONE else View.VISIBLE
        live.visibility = if (streaming && s.width > 0) View.VISIBLE else View.GONE
        if (streaming) live.text = getString(R.string.live_chip, s.width, s.height, s.fps)

        // pairing: a summary line once it works, the form when it is missing, wrong or being changed
        val badCode = s.running && s.state == Connection.State.BAD_CODE
        if (badCode) editingPairing = true
        // the moment pairing starts working, fold the form (unless the user is typing in it)
        val connected = s.state == Connection.State.CONNECTED
        if (connected && !wasConnected && prefs.code.isNotEmpty() && !code.hasFocus() && !server.hasFocus()) editingPairing = false
        wasConnected = connected
        val showForm = editingPairing || prefs.code.isEmpty()
        pairForm.visibility = if (showForm) View.VISIBLE else View.GONE
        pairedRow.visibility = if (showForm) View.GONE else View.VISIBLE
        pairedText.text = if (prefs.server.isNotEmpty() || prefs.lastServer.isNotEmpty())
            getString(R.string.paired_summary, prefs.server.ifEmpty { prefs.lastServer })
        else getString(R.string.paired_auto)
        code.error = if (badCode && !code.hasFocus()) getString(R.string.state_bad_code) else null

        val needOverlay = prefs.startOnBoot && Build.VERSION.SDK_INT >= 29 && !Settings.canDrawOverlays(this)
        overlayBtn.visibility = if (needOverlay) View.VISIBLE else View.GONE
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        batteryBtn.visibility = if (pm.isIgnoringBatteryOptimizations(packageName)) View.GONE else View.VISIBLE
    }

    private fun applyConnectionFields() {
        val c = code.text.toString().trim()
        val srv = server.text.toString().trim()
        if (c == prefs.code && srv == prefs.server) return
        prefs.code = c
        prefs.server = srv
        code.error = null
        if (StreamService.status.running) StreamService.start(this)  // wakes the connection up
        else ensurePermissionsThenStart()
    }

    private fun hideKeyboard(v: View) {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
        v.clearFocus()
    }

    private fun applyPairingLink(raw: String) {
        val (srv, c) = Prefs.parsePairingLink(raw) ?: run {
            Toast.makeText(this, R.string.qr_invalid, Toast.LENGTH_LONG).show(); return
        }
        server.setText(srv)
        if (c.isNotEmpty()) code.setText(c)
        applyConnectionFields()
        editingPairing = false
        Toast.makeText(this, getString(R.string.paired_with, srv), Toast.LENGTH_SHORT).show()
    }

    private fun scanQr() {
        val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, opts).startScan()
            .addOnSuccessListener { b -> b.rawValue?.let(::applyPairingLink) }
            .addOnFailureListener { Toast.makeText(this, getString(R.string.qr_unavailable), Toast.LENGTH_LONG).show() }
    }

    // ------------------------------------------------------------------ permissions

    private fun ensurePermissionsThenStart() {
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) StreamService.start(this) else requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            StreamService.start(this)
        } else {
            Toast.makeText(this, R.string.camera_permission_needed, Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------ launcher (kiosk) mode

    private val launcherAlias get() = ComponentName(this, "$packageName.LauncherAlias")

    private fun isLauncherAliasEnabled() =
        packageManager.getComponentEnabledSetting(launcherAlias) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    private fun setLauncherMode(on: Boolean) {
        packageManager.setComponentEnabledSetting(launcherAlias,
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP)
        if (on) {
            Toast.makeText(this, R.string.launcher_choose, Toast.LENGTH_LONG).show()
            runCatching { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
                .onFailure { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)) }
        }
    }


    companion object {
        const val EXTRA_FROM_BOOT = "from_boot"
        private const val REQ_PERMS = 1
        private const val CODE_LENGTH = 6
    }
}
