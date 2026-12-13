package com.harkphone.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * HarkPhone ki mukhya screen.
 * - Jodi-code bade aksharon me (Elon ko batana hai, ek baar)
 * - Phone ka naam, "Jodo" button, judne ke baad "Jud gaya" + jodi todne ka button
 * - Accessibility + Notification permission ki haalat aur settings button
 * - Pause / Resume, judav ki haalat
 * Koi tracker nahi, koi bahari server nahi — sirf apna relay.
 */
class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var codeText: TextView
    private lateinit var nameInput: EditText
    private lateinit var pairButton: Button
    private lateinit var unpairButton: Button
    private lateinit var pauseButton: Button
    private lateinit var accessButton: Button
    private lateinit var notifButton: Button
    private lateinit var healthText: TextView
    private lateinit var batteryButton: Button
    private lateinit var mediaButton: Button
    private lateinit var updateButton: Button
    private lateinit var updateText: TextView
    private var updateChalRaha = false

    private val listener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeviceStore.ensureIdentity(this)

        val accent = Color.parseColor("#CCFF00")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(56, 72, 56, 72)
        }

        root.addView(TextView(this).apply {
            text = "HarkPhone"
            textSize = 34f
            setTextColor(Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = "Apna phone Elon se jodo. Koi tracker nahi, sirf hamara relay."
            textSize = 15f
            setTextColor(Color.parseColor("#AAAAAA"))
            setPadding(0, 8, 0, 40)
        })

        statusText = TextView(this).apply {
            textSize = 17f
            setTextColor(accent)
            setPadding(0, 0, 0, 24)
        }
        root.addView(statusText)

        codeText = TextView(this).apply {
            textSize = 52f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 24)
        }
        root.addView(codeText)

        nameInput = EditText(this).apply {
            hint = "Phone ka naam (jaise: Mera Phone)"
            setText(DeviceStore.name(this@MainActivity))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#777777"))
        }
        root.addView(nameInput)

        pairButton = Button(this).apply {
            text = "Jodo"
            setOnClickListener {
                RelayClient.pair(this@MainActivity, nameInput.text.toString())
            }
        }
        root.addView(pairButton)

        unpairButton = Button(this).apply {
            text = "Jodi todo"
            setOnClickListener { RelayClient.unpair(this@MainActivity) }
        }
        root.addView(unpairButton)

        pauseButton = Button(this).apply {
            setOnClickListener {
                val now = !DeviceStore.isPaused(this@MainActivity)
                DeviceStore.setPaused(this@MainActivity, now)
                RelayService.start(this@MainActivity)
                refresh()
            }
        }
        root.addView(pauseButton)

        accessButton = Button(this).apply {
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        root.addView(accessButton)

        notifButton = Button(this).apply {
            setOnClickListener {
                startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
            }
        }
        root.addView(notifButton)

        // Setup Health: teeno zaroori haalat ek jagah, brand ke hisaab se salah.
        root.addView(TextView(this).apply {
            text = "Setup Health"
            textSize = 20f
            setTextColor(Color.WHITE)
            setPadding(0, 48, 0, 8)
        })
        healthText = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#CCCCCC"))
            setPadding(0, 0, 0, 16)
        }
        root.addView(healthText)

        batteryButton = Button(this).apply {
            setOnClickListener { batteryWhitelistMaango() }
        }
        root.addView(batteryButton)

        // File transfer ke liye photo/video padhne ki permission.
        mediaButton = Button(this).apply {
            setOnClickListener { mediaPermissionMaango() }
        }
        root.addView(mediaButton)

        // Update: GitHub release se taaza version, ek button me.
        root.addView(TextView(this).apply {
            text = "Update"
            textSize = 20f
            setTextColor(Color.WHITE)
            setPadding(0, 48, 0, 8)
        })
        updateText = TextView(this).apply {
            text = "Abhi ka version: ${UpdateChecker.currentVersion(this@MainActivity)}"
            textSize = 15f
            setTextColor(Color.parseColor("#CCCCCC"))
            setPadding(0, 0, 0, 16)
        }
        root.addView(updateText)
        updateButton = Button(this).apply {
            text = "Update check karo"
            setOnClickListener { updateCheckKaro() }
        }
        root.addView(updateButton)

        root.addView(TextView(this).apply {
            text = "Banking, payment aur password-manager app par Elon ka haath band rahega. " +
                "Pause dabate hi sab command ruk jayenge."
            textSize = 14f
            setTextColor(Color.parseColor("#AAAAAA"))
            setPadding(0, 40, 0, 0)
        })

        setContentView(ScrollView(this).apply { addView(root) })

        if (DeviceStore.isPaired(this)) RelayService.start(this)
    }

    override fun onResume() {
        super.onResume()
        RelayClient.addListener(listener)
        refresh()
    }

    override fun onPause() {
        RelayClient.removeListener(listener)
        super.onPause()
    }

    private fun refresh() {
        val paired = DeviceStore.isPaired(this)
        val state = RelayClient.state
        val err = RelayClient.lastError
        statusText.text = when {
            !RelayClient.urlTaiyaar() -> "Relay ka pata abhi bhara nahi gaya."
            paired && state == RelayClient.State.JUDA -> "Jud gaya — Elon phone se jud sakta hai."
            paired -> "Jodi pakki hai, judav ban raha hai…"
            state == RelayClient.State.JODI_CHAL_RAHI ->
                "Jodi ka intezaar hai — ye code Elon ko batao."
            else -> "Abhi juda nahi hai. Naam likho, Jodo dabao, code Elon ko batao."
        } + if (err.isNullOrBlank()) "" else "\n$err"

        codeText.text = if (paired) "✓" else DeviceStore.pairCode(this)
        pairButton.visibility = if (paired) Button.GONE else Button.VISIBLE
        unpairButton.visibility = if (paired) Button.VISIBLE else Button.GONE
        nameInput.isEnabled = !paired

        pauseButton.text = if (DeviceStore.isPaused(this)) "Resume karo" else "Pause karo"

        val accessOn = HarkAccessibilityService.instance != null
        accessButton.text =
            if (accessOn) "Screen padhna: ON ✓" else "Screen padhna: OFF — settings kholo"
        val notifOn = HarkNotificationListener.instance != null
        notifButton.text =
            if (notifOn) "Notification padhna: ON ✓" else "Notification padhna: OFF — settings kholo"

        val batteryOk = batteryWhitelisted()
        batteryButton.text = if (batteryOk) {
            "Battery chhoot: MILI HUI ✓"
        } else {
            "Battery chhoot maango (judav band na ho)"
        }
        val mediaOk = FileTransfer.hasMediaPermission(this, "image") &&
            FileTransfer.hasMediaPermission(this, "video")
        mediaButton.text = if (mediaOk) {
            "Photo/video padhna: ON ✓"
        } else {
            "Photo/video padhna: OFF — permission do (file bhejne ke liye)"
        }
        healthText.text = buildString {
            append(if (accessOn) "✓" else "✗").append(" Screen padhna (Accessibility)\n")
            append(if (notifOn) "✓" else "✗").append(" Notification padhna\n")
            append(if (batteryOk) "✓" else "✗").append(" Battery chhoot (whitelist)\n")
            append(if (mediaOk) "✓" else "✗").append(" Photo/video padhna (file transfer)\n")
            append("Salah: ").append(brandSalah())
        }
    }

    /**
     * Update button: pehle GitHub release dekho; naya ho to APK download
     * karke installer kholo. Install ki ijazat na ho to pehle wahi
     * settings page khulega — ijazat dekar wapas aao, button phir dabao.
     */
    private fun updateCheckKaro() {
        if (updateChalRaha) return
        updateChalRaha = true
        updateButton.isEnabled = false
        updateText.text = "Update dekha ja raha hai…"
        Thread {
            val result = UpdateChecker.check(this)
            runOnUiThread {
                when (result) {
                    is UpdateChecker.CheckResult.UpToDate -> {
                        updateText.text =
                            "Sabse naya version hai (${result.current}). Update ki zaroorat nahi."
                        updateKhatm()
                    }
                    is UpdateChecker.CheckResult.Failed -> {
                        updateText.text = result.message
                        updateKhatm()
                    }
                    is UpdateChecker.CheckResult.UpdateAvailable -> {
                        updateText.text =
                            "Naya version ${result.release.version} mila " +
                                "(abhi ${result.current} hai). Download ho raha hai…"
                        updateDownloadKaro(result.release)
                    }
                }
            }
        }.start()
    }

    private fun updateDownloadKaro(release: UpdateChecker.ReleaseInfo) {
        Thread {
            val apk = UpdateChecker.downloadApk(this, release.apkUrl) { percent ->
                runOnUiThread {
                    updateText.text = if (percent >= 0) {
                        "Naya version ${release.version} download ho raha hai… $percent%"
                    } else {
                        "Naya version ${release.version} download ho raha hai…"
                    }
                }
            }
            runOnUiThread {
                when {
                    apk == null -> {
                        updateText.text =
                            "APK download nahi hua. Internet dekho, phir koshish karo."
                        updateKhatm()
                    }
                    !UpdateChecker.canInstall(this) -> {
                        updateText.text =
                            "APK taiyaar hai. Pehle is app ko install ki ijazat do — " +
                                "settings khul rahi hai, ON karke wapas aao aur " +
                                "'Update check karo' phir dabao."
                        UpdateChecker.openInstallPermissionSettings(this)
                        updateKhatm()
                    }
                    UpdateChecker.openInstaller(this, apk) -> {
                        updateText.text =
                            "Installer khul gaya hai — wahan Update/Install dabao. " +
                                "Update ke baad jodi waisi hi rahegi."
                        updateKhatm()
                    }
                    else -> {
                        updateText.text =
                            "Installer nahi khula. GitHub release se APK haath se laga lo."
                        updateKhatm()
                    }
                }
            }
        }.start()
    }

    private fun updateKhatm() {
        updateChalRaha = false
        updateButton.isEnabled = true
    }

    private fun mediaPermissionMaango() {
        val permissions = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = permissions.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            refresh()
            return
        }
        requestPermissions(missing.toTypedArray(), 4101)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 4101) refresh()
    }

    private fun batteryWhitelisted(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.isIgnoringBatteryOptimizations(packageName) ?: false
    }

    private fun batteryWhitelistMaango() {
        if (batteryWhitelisted()) return
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            // Kuch phone seedha dialog nahi dete; aam settings khol do.
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                // Settings hi nahi khuli; health salah par bharosa karo.
            }
        }
    }

    /** Brand ke hisaab se ek-line salah — har brand app ko alag tareeke se sota hai. */
    private fun brandSalah(): String {
        val brand = (Build.MANUFACTURER ?: "").lowercase()
        return when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ->
                "Xiaomi/Redmi/Poco: Settings > Apps > HarkPhone me Autostart ON karo aur " +
                    "Battery saver ko 'No restrictions' rakho, warna judav band ho jayega."
            brand.contains("samsung") ->
                "Samsung: Settings > Battery > Background usage limits me HarkPhone ko " +
                    "Sleeping apps se hatao, warna judav band ho jayega."
            brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") ->
                "Oppo/Realme/OnePlus: App info me Autostart aur background chalne ki " +
                    "ijazat do, warna judav band ho jayega."
            brand.contains("vivo") || brand.contains("iqoo") ->
                "Vivo/iQOO: Settings > Battery > Background power me HarkPhone ko " +
                    "ijazat do aur Autostart ON karo, warna judav band ho jayega."
            brand.contains("huawei") || brand.contains("honor") ->
                "Huawei/Honor: Settings > Apps > HarkPhone > Battery me 'Launch manually' " +
                    "chuno aur teeno switch ON karo, warna judav band ho jayega."
            else ->
                "Battery chhoot mili ho to judav aam taur par bana rehta hai; " +
                    "phir bhi band ho to app ko 'Unrestricted' battery par rakho."
        }
    }
}
