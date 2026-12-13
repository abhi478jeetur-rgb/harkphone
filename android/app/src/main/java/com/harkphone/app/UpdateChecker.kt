package com.harkphone.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * App ke andar update: GitHub releases se taaza version dekho, naya ho to
 * APK download karke Android ke apne installer ko kholo.
 *
 * Seema (imaandaar): update tabhi lagega jab naye APK ki signing key wahi
 * ho jo lage hue app ki hai. Abhi CI debug key se sign karta hai (har
 * runner ki debug key alag ho sakti hai), isliye asal update ke liye apni
 * keystore GitHub secrets me rakhni hogi — workflow aur README me raasta
 * taiyaar hai. Key alag nikli to Android installer khud mana kar dega;
 * tab purana app hata kar naya lagana padega (jodi dobara karni hogi).
 */
object UpdateChecker {

    private const val RELEASES_API =
        "https://api.github.com/repos/abhi478jeetur-rgb/harkphone/releases/latest"

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    data class ReleaseInfo(val version: String, val apkUrl: String, val notes: String)

    sealed class CheckResult {
        data class UpToDate(val current: String) : CheckResult()
        data class UpdateAvailable(val current: String, val release: ReleaseInfo) : CheckResult()
        data class Failed(val message: String) : CheckResult()
    }

    /** Lage hue app ka versionName, jaise "0.2.0". */
    fun currentVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
    } catch (e: Exception) {
        "0.0.0"
    }

    /** "v0.2.0" / "0.2" jaise roop ko ank-suchi me badlo. Na samjhe to khaali. */
    fun parseVersion(raw: String): List<Int> {
        val saaf = raw.trim().removePrefix("v").removePrefix("V")
            .substringBefore("-").substringBefore("+")
        if (saaf.isBlank()) return emptyList()
        return saaf.split(".").map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
    }

    /** latest > current ho to true. Barabar ya purana ho to false. */
    fun isNewer(latest: String, current: String): Boolean {
        val a = parseVersion(latest)
        val b = parseVersion(current)
        if (a.isEmpty()) return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Background thread par chalao — network kaam hai. */
    fun check(context: Context): CheckResult {
        val current = currentVersion(context)
        return try {
            val request = Request.Builder()
                .url(RELEASES_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "HarkPhone/$current")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return CheckResult.Failed(
                        "Update jaanch nahi hui (HTTP ${response.code}). Internet dekho, phir koshish karo."
                    )
                }
                val body = response.body?.string()
                    ?: return CheckResult.Failed("Update jaanch khaali jawab aaya. Phir koshish karo.")
                val json = JSONObject(body)
                val tag = json.optString("tag_name")
                if (tag.isBlank()) {
                    return CheckResult.Failed("Release ka version nahi mila. Phir koshish karo.")
                }
                if (!isNewer(tag, current)) {
                    return CheckResult.UpToDate(current)
                }
                var apkUrl = ""
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = asset.optString("browser_download_url")
                            break
                        }
                    }
                }
                if (apkUrl.isBlank()) {
                    return CheckResult.Failed(
                        "Naya version $tag hai, par release me APK nahi mila."
                    )
                }
                CheckResult.UpdateAvailable(
                    current,
                    ReleaseInfo(tag.removePrefix("v"), apkUrl, json.optString("body"))
                )
            }
        } catch (e: Exception) {
            CheckResult.Failed("Update jaanch nahi hui: ${e.message ?: "network galti"}")
        }
    }

    /**
     * APK cache me download karo. progress 0..100 (naap na sake to -1).
     * Safal ho to file, warna null. Background thread par chalao.
     */
    fun downloadApk(context: Context, url: String, progress: (Int) -> Unit): File? {
        return try {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val out = File(dir, "HarkPhone.apk")
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "HarkPhone/${currentVersion(context)}")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                val total = body.contentLength()
                body.byteStream().use { input ->
                    out.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            done += read
                            progress(if (total > 0) (done * 100 / total).toInt() else -1)
                        }
                    }
                }
            }
            if (out.length() > 0) out else null
        } catch (e: Exception) {
            null
        }
    }

    /** Is app ko APK install karne ki ijazat hai ya nahi (Android 8+). */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    /** Ijazat na ho to wahi settings page kholo jahan se ON hota hai. */
    fun openInstallPermissionSettings(context: Context) {
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            // Kuch phone ye page seedha nahi dete; aam settings khol do.
            try {
                context.startActivity(
                    Intent(Settings.ACTION_SECURITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e2: Exception) {
                // Settings hi nahi khuli; user haath se jayega.
            }
        }
    }

    /** Download hue APK par Android ka installer kholo. */
    fun openInstaller(context: Context, apk: File): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apk
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }
}
