package com.harkphone.app

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * HarkPhone ki mukhya screen — gehra kaala canvas, ek neela accent,
 * gol kone wale card (Design.kt ke tokens; floating button aur glow
 * kinara bhi yahi pehchan rakhte hain).
 * - Jodi-code bade aksharon me + Copy button (Elon ko batana hai, ek baar)
 * - Phone ka naam, "Jodo" button, judne ke baad "Jud gaya" + jodi todna
 * - Pause/Resume, floating button toggle, permission ki haalat
 * - Setup Health, Update (load par skeleton patti)
 * Koi tracker nahi, koi bahari server nahi — sirf apna relay.
 */
class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var codeText: TextView
    private lateinit var copyButton: Button
    private lateinit var nameInput: EditText
    private lateinit var pairButton: Button
    private lateinit var unpairButton: Button
    private lateinit var pauseButton: Button
    private lateinit var floatingButton: Button
    private lateinit var accessButton: Button
    private lateinit var notifButton: Button
    private lateinit var guideText: TextView
    private lateinit var healthText: TextView
    private lateinit var batteryButton: Button
    private lateinit var mediaButton: Button
    private lateinit var updateButton: Button
    private lateinit var updateText: TextView
    private lateinit var skeletonBar: View
    private var skeletonAnimator: ValueAnimator? = null
    private var updateChalRaha = false

    private val listener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeviceStore.ensureIdentity(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Design.Canvas)
            val side = Design.dp(this@MainActivity, 20)
            setPadding(side, Design.dp(this@MainActivity, 28), side, Design.dp(this@MainActivity, 36))
        }

        // Header: chhoti pehchan-patti + bada naam + ek line me kaam.
        root.addView(TextView(this).apply {
            text = "●  APNA PHONE, APNA SAHAYAK"
            textSize = 11f
            letterSpacing = 0.18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Design.AccentBright)
        })
        root.addView(TextView(this).apply {
            text = "HarkPhone"
            textSize = 34f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Design.Text)
            setPadding(0, Design.dp(this@MainActivity, 6), 0, 0)
        })
        root.addView(TextView(this).apply {
            text = "Apna phone Elon se jodo. Koi tracker nahi, sirf hamara relay."
            textSize = 15f
            setTextColor(Design.Muted)
            setPadding(0, Design.dp(this@MainActivity, 4), 0, Design.dp(this@MainActivity, 20))
        })

        // Jodi card: haalat, bada code, Copy, naam, Jodo/Jodi todo.
        val jodiCard = card()
        statusText = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Design.AccentBright)
        }
        jodiCard.addView(statusText)
        codeText = TextView(this).apply {
            textSize = 52f
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.12f
            setTextColor(Design.Text)
            setPadding(0, Design.dp(this@MainActivity, 18), 0, Design.dp(this@MainActivity, 6))
        }
        jodiCard.addView(codeText)
        copyButton = secondaryButton("Code copy karo").apply {
            setOnClickListener { codeCopyKaro() }
        }
        jodiCard.addView(copyButton)
        nameInput = EditText(this).apply {
            hint = "Phone ka naam (jaise: Mera Phone)"
            setText(DeviceStore.name(this@MainActivity))
            textSize = 16f
            setTextColor(Design.Text)
            setHintTextColor(Design.Muted)
            background = Design.rounded(
                this@MainActivity, Design.Surface2, Design.Border, radiusDp = 14
            )
            val pad = Design.dp(this@MainActivity, 16)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Design.dp(this@MainActivity, 14) }
        }
        jodiCard.addView(nameInput)
        pairButton = primaryButton("Jodo").apply {
            setOnClickListener {
                RelayClient.pair(this@MainActivity, nameInput.text.toString())
            }
        }
        jodiCard.addView(pairButton)
        unpairButton = secondaryButton("Jodi todo").apply {
            setTextColor(Design.Danger)
            setOnClickListener { RelayClient.unpair(this@MainActivity) }
        }
        jodiCard.addView(unpairButton)
        root.addView(jodiCard)

        // Setup guide card: kadam-dar-kadam checklist, haalat ke saath.
        val guideCard = card()
        guideCard.addView(sectionTitle("SETUP GUIDE — KADAM-DAR-KADAM"))
        guideText = TextView(this).apply {
            textSize = 15f
            setLineSpacing(0f, 1.45f)
            setTextColor(Design.Text)
            setPadding(0, Design.dp(this@MainActivity, 10), 0, 0)
        }
        guideCard.addView(guideText)
        root.addView(guideCard)

        // Niyantran card: Pause, floating button, permission.
        val niyantranCard = card()
        niyantranCard.addView(sectionTitle("NIYANTRAN"))
        pauseButton = primaryButton("Pause karo").apply {
            setOnClickListener {
                val now = !DeviceStore.isPaused(this@MainActivity)
                DeviceStore.setPaused(this@MainActivity, now)
                RelayService.start(this@MainActivity)
                refresh()
            }
        }
        niyantranCard.addView(pauseButton)
        floatingButton = secondaryButton("Floating button").apply {
            setOnClickListener {
                val now = !DeviceStore.isFloatingEnabled(this@MainActivity)
                DeviceStore.setFloatingEnabled(this@MainActivity, now)
                refresh()
            }
        }
        niyantranCard.addView(floatingButton)
        niyantranCard.addView(TextView(this).apply {
            text = "Floating button screen par tairta hai: tap = Pause on/off, " +
                "lamba dabaye = ye app khule, ghaseet kar jagah badlo. " +
                "Alag permission nahi chahiye — Accessibility ON hote hi dikhega."
            textSize = 13f
            setTextColor(Design.Muted)
            setPadding(0, Design.dp(this@MainActivity, 10), 0, 0)
        })
        accessButton = secondaryButton("Screen padhna").apply {
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        niyantranCard.addView(accessButton)
        notifButton = secondaryButton("Notification padhna").apply {
            setOnClickListener {
                startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
            }
        }
        niyantranCard.addView(notifButton)
        root.addView(niyantranCard)

        // Setup Health card.
        val healthCard = card()
        healthCard.addView(sectionTitle("SETUP HEALTH"))
        healthText = TextView(this).apply {
            textSize = 15f
            setLineSpacing(0f, 1.35f)
            setTextColor(Design.Text)
            setPadding(0, Design.dp(this@MainActivity, 10), 0, 0)
        }
        healthCard.addView(healthText)
        batteryButton = secondaryButton("Battery chhoot").apply {
            setOnClickListener { batteryWhitelistMaango() }
        }
        healthCard.addView(batteryButton)
        mediaButton = secondaryButton("Photo/video padhna").apply {
            setOnClickListener { mediaPermissionMaango() }
        }
        healthCard.addView(mediaButton)
        root.addView(healthCard)

        // Update card: load ke samay skeleton patti (dheemi pulse),
        // download par wahi patti pragati dikhati hai.
        val updateCard = card()
        updateCard.addView(sectionTitle("UPDATE"))
        updateText = TextView(this).apply {
            text = "Abhi ka version: ${UpdateChecker.currentVersion(this@MainActivity)}"
            textSize = 15f
            setTextColor(Design.Muted)
            setPadding(0, Design.dp(this@MainActivity, 10), 0, 0)
        }
        updateCard.addView(updateText)
        skeletonBar = View(this).apply {
            background = Design.rounded(this@MainActivity, Design.Accent, radiusDp = 6)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(this@MainActivity, 8)
            ).apply { topMargin = Design.dp(this@MainActivity, 14) }
        }
        updateCard.addView(skeletonBar)
        updateButton = primaryButton("Update check karo").apply {
            setOnClickListener { updateCheckKaro() }
        }
        updateCard.addView(updateButton)
        root.addView(updateCard)

        root.addView(TextView(this).apply {
            text = "Banking, payment aur password-manager app par Elon ka haath band rahega. " +
                "Pause dabate hi sab command ruk jayenge. Kaam chalte samay screen ke " +
                "kinaare neeli roshni dikhegi."
            textSize = 13f
            setLineSpacing(0f, 1.35f)
            setTextColor(Design.Muted)
            setPadding(
                Design.dp(this@MainActivity, 4), Design.dp(this@MainActivity, 18),
                Design.dp(this@MainActivity, 4), 0
            )
        })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Design.Canvas)
            addView(root)
        })

        if (DeviceStore.isPaired(this)) RelayService.start(this)
    }

    // ------------------------------------------------------------- sajawat

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Design.rounded(this@MainActivity, Design.Surface, Design.Border, radiusDp = 20)
        val pad = Design.dp(this@MainActivity, 18)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = Design.dp(this@MainActivity, 16) }
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        letterSpacing = 0.16f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(Design.Muted)
    }

    private fun baseButton(text: String): Button = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        minHeight = Design.dp(this@MainActivity, 52)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = Design.dp(this@MainActivity, 12) }
    }

    private fun primaryButton(text: String): Button = baseButton(text).apply {
        background = Design.buttonSurface(this@MainActivity, Design.Accent)
        setTextColor(android.graphics.Color.WHITE)
    }

    private fun secondaryButton(text: String): Button = baseButton(text).apply {
        background = Design.buttonSurface(this@MainActivity, Design.Surface2, Design.Border)
        setTextColor(Design.Text)
    }

    /** Button ko primary/secondary roop do (haalat ke hisaab se). */
    private fun styleButton(button: Button, primary: Boolean) {
        if (primary) {
            button.background = Design.buttonSurface(this, Design.Accent)
            button.setTextColor(android.graphics.Color.WHITE)
        } else {
            button.background = Design.buttonSurface(this, Design.Surface2, Design.Border)
            button.setTextColor(Design.Text)
        }
    }

    // -------------------------------------------------------------- jeevan

    override fun onResume() {
        super.onResume()
        RelayClient.addListener(listener)
        refresh()
    }

    override fun onPause() {
        RelayClient.removeListener(listener)
        super.onPause()
    }

    private fun codeCopyKaro() {
        val code = DeviceStore.pairCode(this)
        if (code.isBlank()) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("HarkPhone jodi-code", code))
        Toast.makeText(this, "Code copy ho gaya: $code", Toast.LENGTH_SHORT).show()
    }

    private fun refresh() {
        val paired = DeviceStore.isPaired(this)
        val state = RelayClient.state
        val err = RelayClient.lastError
        val paused = DeviceStore.isPaused(this)
        statusText.text = when {
            !RelayClient.urlTaiyaar() -> "Relay ka pata abhi bhara nahi gaya."
            paused && paired -> "Pause hai — sab command band hain."
            paired && state == RelayClient.State.JUDA -> "Jud gaya — Elon phone se jud sakta hai."
            paired -> "Jodi pakki hai, judav ban raha hai…"
            state == RelayClient.State.JODI_CHAL_RAHI ->
                "Jodi ka intezaar hai — ye code Elon ko batao."
            else -> "Abhi juda nahi hai. Naam likho, Jodo dabao, code Elon ko batao."
        } + if (err.isNullOrBlank()) "" else "\n$err"
        statusText.setTextColor(
            when {
                paused && paired -> Design.Amber
                paired && state == RelayClient.State.JUDA -> Design.AccentBright
                else -> Design.Muted
            }
        )

        codeText.text = if (paired) "✓" else DeviceStore.pairCode(this)
        codeText.setTextColor(if (paired) Design.AccentBright else Design.Text)
        copyButton.visibility = if (paired) Button.GONE else Button.VISIBLE
        pairButton.visibility = if (paired) Button.GONE else Button.VISIBLE
        unpairButton.visibility = if (paired) Button.VISIBLE else Button.GONE
        nameInput.isEnabled = !paired

        pauseButton.text = if (paused) "Resume karo" else "Pause karo"
        styleButton(pauseButton, primary = paused)

        val accessOn = HarkAccessibilityService.instance != null
        val floatingOn = DeviceStore.isFloatingEnabled(this)
        floatingButton.text = when {
            floatingOn && accessOn -> "Floating button: ON ✓"
            floatingOn -> "Floating button: ON (Accessibility ON hote hi dikhega)"
            else -> "Floating button: OFF"
        }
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
        val online = state == RelayClient.State.JUDA
        guideText.text = buildString {
            append(if (paired) "✓" else "1.").append(" Naam likhkar Jodo dabao")
            if (paired) append(" — ho gaya") else append(", code Elon/agent ko batao")
            append("\n")
            append(if (paired) "✓" else "2.").append(" Agent code claim kare — jodi pakki hogi\n")
            append(if (accessOn) "✓" else "3.").append(" Screen padhna (Accessibility) ON karo\n")
            append(if (notifOn) "✓" else "4.").append(" Notification padhna ON karo\n")
            append(if (batteryOk) "✓" else "5.").append(" Battery chhoot do (judav band na ho)\n")
            append(if (floatingOn && accessOn) "✓" else "6.")
                .append(" Floating button screen par dikhe (tap = Pause)\n")
            append(if (paired && online && accessOn) "✓" else "7.")
                .append(" Pehla test: agent screen padhkar dikhaye")
            if (paired && online && accessOn) append(" — sab taiyaar hai!")
        }
        healthText.text = buildString {
            append(if (accessOn) "✓" else "✗").append(" Screen padhna (Accessibility)\n")
            append(if (notifOn) "✓" else "✗").append(" Notification padhna\n")
            append(if (batteryOk) "✓" else "✗").append(" Battery chhoot (whitelist)\n")
            append(if (mediaOk) "✓" else "✗").append(" Photo/video padhna (file transfer)\n")
            append("Salah: ").append(brandSalah())
        }
    }

    // --------------------------------------------------------------- update

    /** Load ki skeleton patti: jaanch me dheemi pulse, download me pragati. */
    private fun skeletonDikhao(pulse: Boolean) {
        skeletonBar.visibility = View.VISIBLE
        skeletonBar.pivotX = 0f
        skeletonAnimator?.cancel()
        skeletonAnimator = null
        if (pulse) {
            skeletonBar.scaleX = 1f
            skeletonAnimator = ValueAnimator.ofFloat(0.25f, 0.9f).apply {
                duration = 900L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { skeletonBar.alpha = it.animatedValue as Float }
                start()
            }
        } else {
            skeletonBar.alpha = 1f
        }
    }

    private fun skeletonPragati(percent: Int) {
        skeletonAnimator?.cancel()
        skeletonAnimator = null
        skeletonBar.visibility = View.VISIBLE
        skeletonBar.alpha = 1f
        skeletonBar.pivotX = 0f
        skeletonBar.scaleX = if (percent >= 0) {
            (percent.coerceIn(2, 100)) / 100f
        } else {
            1f
        }
    }

    private fun skeletonChhupao() {
        skeletonAnimator?.cancel()
        skeletonAnimator = null
        skeletonBar.visibility = View.GONE
        skeletonBar.alpha = 1f
        skeletonBar.scaleX = 1f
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
        skeletonDikhao(pulse = true)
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
                        skeletonPragati(-1)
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
                    skeletonPragati(percent)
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
        skeletonChhupao()
    }

    // ----------------------------------------------------------- permission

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
