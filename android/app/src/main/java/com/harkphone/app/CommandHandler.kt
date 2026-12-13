package com.harkphone.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Relay se aaye command chalana.
 * Aata hai: {id, cmd, args}   Jata hai: {id, ok, result|error}
 * (id/ok wala lifafa RelayClient banata hai; yahan sirf result banta hai,
 *  galti par CommandException phenka jata hai, kabhi details ke saath.)
 *
 * Commands:
 *  status        battery, screen on/off, saamne wali app, permission haalat
 *  screen        pruned ek-line tree (@e12 [button] "Label" tap);
 *                args {bounds:true} par bounds bhi, warna phone par hi rehte hain
 *  tap           args {ref:"@e12"} | {index} | {text} | {x, y}
 *  type          args {text, append?, ref?} — SET_TEXT pehle
 *  scroll        args {direction: up|down|left|right}
 *  back, home
 *  open_app      args {package} ya {name}
 *  list_apps
 *  notifications args {limit?}
 *  reply         args {key|index, text}
 *  screenshot    args {max_width?, quality?, format?} WebP base64 + coordinate contract
 *  wait_for      args {text|text_gone|package, timeout_ms?}
 *  batch         args {steps:[{cmd, args}...]} — kram se phone par hi
 *  media_list    args {limit?, type?: image|video|all} taaza photo/video
 *  file_info     args {media_id, media_kind?} ya {path} — naam/aakar/mime
 *  file_download args {key, manifest_url, url_template} R2 se Downloads me
 *                (async job; jawab me job_id, pragati file_status se)
 *  file_upload   args {media_id|path, key, url_template, complete_url}
 *                phone se R2 par (async job)
 *  file_status   args {job_id?} file job ki haalat/pragati
 *
 * Route replay ke liye tap/type {fingerprint, occurrence} bhi lete hain,
 * aur screen {fingerprints:true} par ref->fingerprint map deta hai.
 *
 * Har action (tap/type/scroll/back/home/open_app) ke jawab me verdict ke
 * saath settled flag aur screen diff (naye/gaye/badle node ki ek-line
 * suchi) aata hai, taaki alag se screen command na chalana pade.
 * Batch me sirf antim diff + har step ka verdict aata hai.
 */
object CommandHandler {

    fun execute(context: Context, cmd: String, args: JSONObject): JSONObject =
        executeInternal(
            context.applicationContext, cmd, args,
            withDiff = true, inBatch = false, capturedRefs = null
        )

    private fun executeInternal(
        ctx: Context,
        cmd: String,
        args: JSONObject,
        withDiff: Boolean,
        inBatch: Boolean,
        capturedRefs: RefCapture?
    ): JSONObject {
        if (DeviceStore.isPaused(ctx)) {
            throw CommandException("Pause chalu hai. Phone par HarkPhone kholkar Resume karo.")
        }
        return when (cmd.lowercase()) {
            "status" -> status(ctx)
            "screen" -> screen(args)
            "tap" -> tap(args, withDiff, capturedRefs)
            "type" -> type(args, withDiff, capturedRefs)
            "scroll" -> scroll(args, withDiff)
            "back" -> backHome(home = false, withDiff)
            "home" -> backHome(home = true, withDiff)
            "open_app" -> openApp(ctx, args, withDiff)
            "list_apps" -> listApps(ctx)
            "notifications" -> notifications(args)
            "reply" -> reply(args)
            "screenshot" -> screenshot(args)
            "wait_for" -> waitFor(args)
            "media_list" -> FileTransfer.mediaList(ctx, args)
            "file_info" -> FileTransfer.fileInfo(ctx, args)
            "file_download" -> FileTransfer.startDownload(ctx, args)
            "file_upload" -> FileTransfer.startUpload(ctx, args)
            "file_status" -> FileTransfer.status(args)
            "batch" -> {
                if (inBatch) throw CommandException("Batch ke andar batch nahi chalega.")
                batch(ctx, args)
            }
            else -> throw CommandException("Aisa command nahi hai: $cmd")
        }
    }

    // ---------------------------------------------------------------- status

    private fun status(ctx: Context): JSONObject {
        val current = HarkAccessibilityService.instance?.currentPackage()
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return JSONObject()
            .put("device_id", DeviceStore.deviceId(ctx))
            .put("name", DeviceStore.name(ctx))
            .put("paired", DeviceStore.isPaired(ctx))
            .put("paused", DeviceStore.isPaused(ctx))
            .put("battery", DeviceInfo.batteryPercent(ctx))
            .put("charging", DeviceInfo.isCharging(ctx))
            .put(
                "battery_whitelisted",
                pm?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false
            )
            .put("screen_on", DeviceInfo.isScreenOn(ctx))
            .put("current_app", current ?: "")
            .put("current_app_label", DeviceInfo.appLabel(ctx, current))
            .put("current_app_version", DeviceInfo.appVersion(ctx, current))
            .put("accessibility_on", HarkAccessibilityService.instance != null)
            .put("floating_button_on", DeviceStore.isFloatingEnabled(ctx))
            .put("app_version", UpdateChecker.currentVersion(ctx))
            .put("notifications_on", HarkNotificationListener.instance != null)
            .put("media_images_on", FileTransfer.hasMediaPermission(ctx, "image"))
            .put("media_videos_on", FileTransfer.hasMediaPermission(ctx, "video"))
            .put("android", Build.VERSION.RELEASE ?: "")
            .put("android_sdk", Build.VERSION.SDK_INT)
            .put("model", Build.MODEL ?: "")
            .put("manufacturer", Build.MANUFACTURER ?: "")
    }

    // ------------------------------------------------- settled diff wrapper

    /**
     * Action chalao, event-debounce se settle parkho, aur (withDiff ho to)
     * pehle/baad ke snapshot ka diff verdict me jodo. Batch ke andar
     * withDiff=false rehta hai — settle phir bhi hota hai taaki agla step
     * taazi screen par chale, par diff sirf batch ke aakhir me aata hai.
     */
    private fun actionWithDiff(
        service: HarkAccessibilityService,
        withDiff: Boolean,
        settleCapMs: Long,
        perform: (Snapshot?) -> JSONObject
    ): JSONObject {
        val before = if (withDiff) service.snapshotOrGuarded() else null
        val result = perform(before)
        val settled = service.awaitSettled(maxMs = settleCapMs)
        result.put("settled", settled)
        if (withDiff) {
            val after = service.snapshotOrGuarded()
            result.put("diff", service.diffLines(before, after))
            result.put("package", after.packageName)
            result.put("node_count", after.nodes.size)
            if (after.guarded) {
                result.put("guarded", true)
                result.put("note", "Saamne surakshit app hai, isliye diff nahi diya.")
            } else if (before != null && before.guarded) {
                result.put("note", "Pehle surakshit app tha, diff nahi bana — screen chalao.")
            }
        }
        return result
    }

    // ------------------------------------------------- accessibility wale kaam

    private fun accessibility(): HarkAccessibilityService =
        HarkAccessibilityService.instance
            ?: throw CommandException(
                "Accessibility band hai. Phone par HarkPhone kholo aur " +
                    "Accessibility permission chalu karo."
            )

    private fun screen(args: JSONObject): JSONObject {
        val service = accessibility()
        Guard.checkCurrentApp(service.currentPackage(), "screen padhna")
        if (args.optBoolean("settle", false)) {
            service.awaitSettled(maxMs = 2500)
        }
        return service.screenJson(
            includeBounds = args.optBoolean("bounds", false),
            includeFingerprints = args.optBoolean("fingerprints", false)
        )
    }

    private fun tap(
        args: JSONObject,
        withDiff: Boolean,
        capturedRefs: RefCapture?
    ): JSONObject {
        val service = accessibility()
        Guard.checkCurrentApp(service.currentPackage(), "tap")
        val ref = args.optString("ref").trim()
        val text = args.optString("text").trim()
        val fingerprint = args.optString("fingerprint").trim()
        // Registry diff-snapshot se pehle pakdo: ref dekhi hui screen ka hai.
        val captured = capturedRefs ?: service.captureRefs()
        return actionWithDiff(service, withDiff, settleCapMs = 3000) { before ->
            when {
                fingerprint.isNotEmpty() -> service.tapFingerprint(
                    fingerprint, args.optInt("occurrence", 0), before
                )
                ref.isNotEmpty() -> service.tapRef(ref, before, captured)
                args.has("index") && !args.isNull("index") ->
                    service.tapIndex(args.optInt("index", -1), before, captured)
                text.isNotEmpty() -> service.tapText(text, before)
                args.has("x") && args.has("y") ->
                    service.tapPoint(args.optInt("x"), args.optInt("y"), before)
                else -> throw CommandException("tap ke liye ref, index, text ya x,y chahiye.")
            }
        }
    }

    private fun type(
        args: JSONObject,
        withDiff: Boolean,
        capturedRefs: RefCapture?
    ): JSONObject {
        val service = accessibility()
        Guard.checkCurrentApp(service.currentPackage(), "type")
        if (!args.has("text") || args.isNull("text")) {
            throw CommandException("type ke liye text chahiye.")
        }
        val text = args.optString("text")
        val append = args.optBoolean("append", false)
        val ref = args.optString("ref").trim().takeIf { it.isNotEmpty() }
        val fingerprint = args.optString("fingerprint").trim()
            .takeIf { it.isNotEmpty() }
        val captured = capturedRefs ?: service.captureRefs()
        return actionWithDiff(service, withDiff, settleCapMs = 2500) { before ->
            service.typeText(
                text, append, ref, before, captured,
                fingerprint, args.optInt("occurrence", 0)
            )
        }
    }

    private fun scroll(args: JSONObject, withDiff: Boolean): JSONObject {
        val service = accessibility()
        Guard.checkCurrentApp(service.currentPackage(), "scroll")
        return actionWithDiff(service, withDiff, settleCapMs = 2500) {
            service.scroll(args.optString("direction", "down"))
        }
    }

    private fun backHome(home: Boolean, withDiff: Boolean): JSONObject {
        val service = accessibility()
        // Back/Home guard se bahar hai: surakshit app se bahar nikalna hamesha chalega.
        // Diff ke liye snapshot guarded-aware hai (surakshit app ka tree nahi padhega).
        return actionWithDiff(service, withDiff, settleCapMs = 2500) {
            val ok = if (home) service.home() else service.back()
            if (!ok) {
                throw CommandException(if (home) "Home nahi ho paya." else "Back nahi ho paya.")
            }
            JSONObject().put("done", true).put("action", if (home) "home" else "back")
        }
    }

    private fun screenshot(args: JSONObject): JSONObject {
        val service = accessibility()
        Guard.checkCurrentApp(service.currentPackage(), "screenshot")
        val maxWidth = args.optInt("max_width", Config.SCREENSHOT_MAX_WIDTH)
        val quality = args.optInt("quality", Config.SCREENSHOT_QUALITY)
        val format = args.optString("format", "webp")
        return service.screenshot(maxWidth, quality, format)
    }

    private fun waitFor(args: JSONObject): JSONObject {
        val service = accessibility()
        val timeoutMs = args.optLong("timeout_ms", 8000)
            .coerceIn(100, 20000)
        return service.waitFor(
            text = args.optString("text").trim().takeIf { it.isNotEmpty() },
            textGone = args.optString("text_gone").trim().takeIf { it.isNotEmpty() },
            packageName = args.optString("package").trim().takeIf { it.isNotEmpty() },
            timeoutMs = timeoutMs
        )
    }

    // ----------------------------------------------------------------- batch

    /**
     * Steps phone par hi kram se chalte hain (tap -> wait_for -> type -> tap),
     * beech me relay ke chakkar nahi. Jawab: har step ka verdict + sirf
     * antim diff. Koi step fail ho to wahi ruk jata hai, verdicts aur diff
     * phir bhi milte hain (ok:false ke saath).
     */
    private fun batch(ctx: Context, args: JSONObject): JSONObject {
        val service = accessibility()
        val steps = args.optJSONArray("steps")
            ?: throw CommandException("batch ke liye steps ki suchi chahiye.")
        if (steps.length() == 0) throw CommandException("batch steps khali hai.")
        if (steps.length() > 20) {
            throw CommandException("batch me zyada se zyada 20 step chalenge.")
        }
        // Batch ke ref batch se pehle dekhi screen ke hain; registry pehle pakdo.
        val captured = service.captureRefs()
        val before = service.snapshotOrGuarded()
        val verdicts = JSONArray()
        var stoppedAt = -1
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i)
            val stepCmd = step?.optString("cmd")?.trim().orEmpty()
            val stepArgs = step?.optJSONObject("args") ?: JSONObject()
            if (step == null || stepCmd.isBlank()) {
                verdicts.put(
                    JSONObject().put("step", i).put("ok", false)
                        .put("error", "step me cmd nahi hai")
                )
                stoppedAt = i
                break
            }
            try {
                val result = executeInternal(
                    ctx, stepCmd, stepArgs,
                    withDiff = false, inBatch = true, capturedRefs = captured
                )
                // Step ke apne diff/lines antim jawab ko bhari na karein.
                result.remove("diff")
                verdicts.put(
                    JSONObject().put("step", i).put("cmd", stepCmd)
                        .put("ok", true).put("result", result)
                )
                // wait_for timeout par matched:false deta hai — batch wahi roko,
                // aage ke step galat screen par na chalein.
                if (stepCmd.equals("wait_for", ignoreCase = true) &&
                    !result.optBoolean("matched", true)
                ) {
                    stoppedAt = i
                    break
                }
            } catch (e: CommandException) {
                val verdict = JSONObject().put("step", i).put("cmd", stepCmd)
                    .put("ok", false)
                    .put("error", e.message ?: "step fail ho gaya")
                if (e.details != null) verdict.put("details", e.details)
                verdicts.put(verdict)
                stoppedAt = i
                break
            } catch (e: Exception) {
                verdicts.put(
                    JSONObject().put("step", i).put("cmd", stepCmd)
                        .put("ok", false)
                        .put("error", "Andar ki galti: ${e.message ?: e.javaClass.simpleName}")
                )
                stoppedAt = i
                break
            }
        }
        val settled = service.awaitSettled(maxMs = 2500)
        val after = service.snapshotOrGuarded()
        val result = JSONObject()
            .put("ok", stoppedAt < 0)
            .put("steps", verdicts)
            .put("settled", settled)
            .put("diff", service.diffLines(before, after))
            .put("package", after.packageName)
            .put("node_count", after.nodes.size)
        if (stoppedAt >= 0) result.put("stopped_at", stoppedAt)
        if (after.guarded) {
            result.put("guarded", true)
            result.put("note", "Saamne surakshit app hai, isliye diff nahi diya.")
        }
        return result
    }

    // ------------------------------------------------------------------- apps

    /** Launcher me dikhne wali apps: [{label, package}] naam ke kram me. */
    private fun launcherApps(ctx: Context): List<Pair<String, String>> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (e: Exception) {
            emptyList()
        }
        val byPackage = LinkedHashMap<String, String>()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == ctx.packageName) continue
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                .ifBlank { DeviceInfo.appLabel(ctx, pkg) }
            if (!byPackage.containsKey(pkg)) byPackage[pkg] = label
        }
        return byPackage.entries
            .map { it.value to it.key }
            .sortedBy { it.first.lowercase() }
    }

    private fun listApps(ctx: Context): JSONObject {
        val apps = JSONArray()
        for ((label, pkg) in launcherApps(ctx)) {
            apps.put(JSONObject().put("label", label).put("package", pkg))
        }
        return JSONObject().put("count", apps.length()).put("apps", apps)
    }

    private fun openApp(ctx: Context, args: JSONObject, withDiff: Boolean): JSONObject {
        val pkgArg = args.optString("package").trim()
        val nameArg = listOf("name", "app", "query")
            .map { args.optString(it).trim() }
            .firstOrNull { it.isNotEmpty() } ?: ""

        val target: Pair<String, String> = when {
            pkgArg.isNotEmpty() -> {
                val label = DeviceInfo.appLabel(ctx, pkgArg)
                label to pkgArg
            }
            nameArg.isNotEmpty() -> {
                val apps = launcherApps(ctx)
                apps.firstOrNull { it.first.equals(nameArg, ignoreCase = true) }
                    ?: apps.firstOrNull { it.first.contains(nameArg, ignoreCase = true) }
                    ?: apps.firstOrNull { it.second.contains(nameArg, ignoreCase = true) }
                    ?: throw CommandException("Aisi app nahi mili: $nameArg")
            }
            else -> throw CommandException("open_app ke liye package ya name chahiye.")
        }

        val (label, pkg) = target
        if (Guard.isBlocked(pkg)) {
            throw CommandException(
                "Mana hai: surakshit app ($label) HarkPhone se nahi khulegi."
            )
        }
        val launch = ctx.packageManager.getLaunchIntentForPackage(pkg)
            ?: throw CommandException("App khulne layak nahi mili: $pkg")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

        val service = HarkAccessibilityService.instance
        val perform = {
            try {
                ctx.startActivity(launch)
            } catch (e: Exception) {
                throw CommandException("App nahi khuli: ${e.message}")
            }
            JSONObject().put("opened", true).put("package", pkg).put("label", label)
        }
        // Accessibility band ho to bhi app khule, bas diff/settled nahi milega.
        return if (service != null) {
            actionWithDiff(service, withDiff, settleCapMs = 5000) { perform() }
        } else {
            perform()
        }
    }

    // ----------------------------------------------------------- notifications

    private fun notificationListener(): HarkNotificationListener =
        HarkNotificationListener.instance
            ?: throw CommandException(
                "Notification access band hai. Phone par HarkPhone kholo aur " +
                    "Notification permission chalu karo."
            )

    private fun notifications(args: JSONObject): JSONObject =
        notificationListener().list(args.optInt("limit", 20))

    private fun reply(args: JSONObject): JSONObject {
        val key = listOf("key", "id")
            .map { args.optString(it).trim() }
            .firstOrNull { it.isNotEmpty() }
        val index = if (args.has("index") && !args.isNull("index")) {
            args.optInt("index")
        } else {
            null
        }
        val text = args.optString("text")
        return notificationListener().reply(key, index, text)
    }
}
