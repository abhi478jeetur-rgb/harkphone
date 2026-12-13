package com.harkphone.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Screen ka pruned (chhanta hua) ek-line roop.
 * Har kaam-ka node ek line:  @e12 [button] "Submit" tap
 * Bounds jawab me nahi jate (maangne par hi); phone par ref -> bounds
 * aur ref -> fingerprint yaad rehta hai, taaki tap {ref} taaze tree me
 * fingerprint se dobara mil sake, screen thodi badli ho tab bhi.
 */
class SnapshotNode(
    val ref: String,
    val index: Int,
    val label: String,
    val role: String,
    val className: String,
    val packageName: String,
    val bounds: Rect,
    val line: String,
    val fingerprint: String,
    val liveNode: AccessibilityNodeInfo?,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val password: Boolean,
    val enabled: Boolean
)

/** Ref ki pehchan: fingerprint + purani jagah, taaze tree me re-resolve ke liye. */
class RefRecord(
    val fingerprint: String,
    val label: String,
    val role: String,
    val className: String,
    val packageName: String,
    val bounds: Rect
)

/** Kisi pal ki registry + snapshot, action se pehle pakda hua. */
class RefCapture(
    val registry: Map<String, RefRecord>,
    val snapshot: Snapshot?
)

class Snapshot(
    val packageName: String,
    val nodes: List<SnapshotNode>,
    val keyboardOpen: Boolean,
    val guarded: Boolean = false,
    val truncated: Boolean = false
) {
    fun lines(includeBounds: Boolean): JSONArray {
        val arr = JSONArray()
        for (n in nodes) {
            arr.put(
                if (includeBounds) {
                    "${n.line} [${n.bounds.left},${n.bounds.top},${n.bounds.right},${n.bounds.bottom}]"
                } else {
                    n.line
                }
            )
        }
        return arr
    }
}

/**
 * Screen padhna aur chalana: pruned screen tree, node-first tap/type/scroll,
 * settled-diff ke liye snapshot, back/home aur screenshot (Android 11+).
 *
 * Dhyaan: har kaam se pehle Guard jaanch CommandHandler karta hai;
 * yahan bhi screen/screenshot se pehle dobara jaanch hai (dohari suraksha).
 */
class HarkAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: HarkAccessibilityService? = null
            private set
    }

    /** Aakhri window event se mili saamne wali app. */
    @Volatile
    private var lastPackage: String? = null

    /** Settle parakhne ke liye: aakhri accessibility event ka samay. */
    @Volatile
    private var lastEventUptime: Long = 0L

    private val registryLock = Any()
    private var refRegistry: Map<String, RefRecord> = emptyMap()

    /**
     * Usse pehle wali registry/snapshot. Action se pehle diff ke liye liya
     * gaya snapshot registry badal deta hai; user ka ref us screen ka hai
     * jo usne dekhi thi, isliye resolveRef purani registry se fingerprint
     * uthata hai, nayi numbering se nahi.
     */
    private var prevRefRegistry: Map<String, RefRecord> = emptyMap()

    @Volatile
    private var lastSnapshot: Snapshot? = null

    @Volatile
    private var prevSnapshot: Snapshot? = null

    /** Glow kinara + floating button + tap nishaan (OverlayController). */
    private var overlay: OverlayController? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        overlay = OverlayController(this).also { it.start() }
    }

    fun commandStarted() = overlay?.commandStarted()
    fun commandFinished() = overlay?.commandFinished()
    fun refreshOverlayState() = overlay?.refreshState()

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onConfigurationChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventUptime = SystemClock.uptimeMillis()
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            lastPackage = pkg
        }
    }

    override fun onInterrupt() {
        // Kuch nahi karna.
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        overlay?.destroy()
        overlay = null
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        overlay?.destroy()
        overlay = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Saamne wali app ka package (root window pehle, phir aakhri event). */
    fun currentPackage(): String? {
        val rootPkg = try {
            rootInActiveWindow?.packageName?.toString()
        } catch (e: Exception) {
            null
        }
        return if (!rootPkg.isNullOrBlank()) rootPkg else lastPackage
    }

    // ---------------------------------------------------------------- settle

    /**
     * Event-debounce settle: accessibility event shaant (quietMs tak koi
     * naya event nahi) hote hi true; adhiktam seema (maxMs) par false.
     * Fixed sleep nahi — shaant screen jaldi, hilti screen der se, aur
     * lagataar hilti screen (video/animation) par imaandaar settled:false.
     */
    fun awaitSettled(maxMs: Long = 3000, quietMs: Long = 280, minMs: Long = 220): Boolean {
        val start = SystemClock.uptimeMillis()
        while (true) {
            val now = SystemClock.uptimeMillis()
            val elapsed = now - start
            val quietFor = now - lastEventUptime
            if (elapsed >= minMs && quietFor >= quietMs) return true
            if (elapsed >= maxMs) return quietFor >= quietMs
            try {
                Thread.sleep(40)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    // -------------------------------------------------------------- snapshot

    private class Raw(
        val node: AccessibilityNodeInfo,
        val bounds: Rect,
        val label: String,
        val className: String,
        val packageName: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val checkable: Boolean,
        val longClickable: Boolean,
        val password: Boolean,
        val enabled: Boolean,
        val focused: Boolean,
        val checked: Boolean,
        val hasText: Boolean
    ) {
        val children = mutableListOf<Raw>()
        var hoistedLabel: String = ""
        var consumed: Boolean = false
        val actionable: Boolean
            get() = clickable || editable || scrollable || checkable || longClickable
        val effectiveLabel: String
            get() = label.ifBlank { hoistedLabel }
    }

    /**
     * Taaza pruned snapshot. Ref registry aur lastSnapshot taaza ho jate
     * hain — isliye jawab me diye gaye ref agle tap ke liye pakke hain.
     */
    fun snapshot(): Snapshot {
        Guard.checkCurrentApp(currentPackage(), "screen padhna")
        var root: AccessibilityNodeInfo? = null
        // Window badlav ke beech root ek pal ke liye gayab ho sakta hai.
        for (attempt in 0 until 3) {
            root = try {
                rootInActiveWindow
            } catch (e: Exception) {
                null
            }
            if (root != null) break
            try {
                Thread.sleep(150)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        val rootNode = root
            ?: throw CommandException("Screen nahi mili (koi window saamne nahi hai).")

        val metrics = resources.displayMetrics
        val screenRect = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        var visited = 0
        var keyboardInTree = false

        fun walk(node: AccessibilityNodeInfo, depth: Int): Raw? {
            if (depth > 80 || visited >= 3000) return null
            visited++
            val bounds = Rect()
            try {
                node.getBoundsInScreen(bounds)
            } catch (e: Exception) {
                // bounds na mile to khali maano
            }
            val pkg = node.packageName?.toString().orEmpty()
            val className = (node.className?.toString() ?: "").substringAfterLast('.')

            // Keyboard ka poora ped ek line me simtega, andar nahi ghusenge.
            if (depth > 0 && (pkg.contains("inputmethod", ignoreCase = true) ||
                    className.contains("Keyboard", ignoreCase = true))
            ) {
                keyboardInTree = true
                return null
            }
            // Invisible + screen se bahar: poora hissa chhodo.
            if (!node.isVisibleToUser && !Rect.intersects(bounds, screenRect)) return null
            if (bounds.isEmpty && node.childCount == 0) return null

            val raw = Raw(
                node = node,
                bounds = bounds,
                label = labelOf(node),
                className = className,
                packageName = pkg,
                clickable = node.isClickable,
                editable = node.isEditable,
                scrollable = node.isScrollable,
                checkable = node.isCheckable,
                longClickable = node.isLongClickable,
                password = node.isPassword,
                enabled = node.isEnabled,
                focused = node.isFocused,
                checked = node.isChecked,
                hasText = !node.text.isNullOrBlank()
            )
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (e: Exception) {
                    null
                } ?: continue
                walk(child, depth + 1)?.let { raw.children.add(it) }
            }
            return raw
        }

        val rawRoot = walk(rootNode, 0)
        val keyboardOpen = keyboardInTree || isKeyboardWindowOpen()
        val nodes = mutableListOf<SnapshotNode>()
        var truncated = false

        if (rawRoot != null) {
            hoistLabels(rawRoot)
            fun emit(
                raw: Raw,
                ancestorActionableLabel: String?,
                ancestorBounds: Rect?,
                ancestorScrollable: Boolean
            ) {
                if (nodes.size >= Config.MAX_SCREEN_NODES) {
                    truncated = true
                    return
                }
                var childAncestorLabel = ancestorActionableLabel
                var childAncestorBounds = ancestorBounds
                var childAncestorScrollable = ancestorScrollable
                val label = raw.effectiveLabel
                val interesting = !raw.consumed &&
                    (label.isNotBlank() || raw.actionable || raw.focused)
                if (interesting) {
                    val skip = when {
                        // Label-bina andar wala scroll dabba: bahar wala hi kaafi.
                        label.isBlank() && raw.scrollable && !raw.clickable &&
                            !raw.editable && ancestorScrollable -> true
                        // Ek hi label, lagbhag ek hi jagah: chain collapse.
                        label.isNotBlank() && ancestorActionableLabel == label &&
                            ancestorBounds != null && iou(raw.bounds, ancestorBounds) > 0.85 -> true
                        // Clickable ke andar ka text jo uske label me aa chuka.
                        !raw.actionable && label.isNotBlank() &&
                            ancestorActionableLabel != null &&
                            ancestorActionableLabel.contains(label) -> true
                        else -> false
                    }
                    if (!skip) {
                        val index = nodes.size
                        val role = roleOf(raw)
                        val ref = "@e$index"
                        nodes.add(
                            SnapshotNode(
                                ref = ref,
                                index = index,
                                label = label,
                                role = role,
                                className = raw.className,
                                packageName = raw.packageName,
                                bounds = Rect(raw.bounds),
                                line = lineOf(ref, role, label, raw),
                                fingerprint = fingerprintOf(raw.packageName, raw.className, role, label),
                                liveNode = raw.node,
                                clickable = raw.clickable || raw.checkable,
                                editable = raw.editable,
                                scrollable = raw.scrollable,
                                password = raw.password,
                                enabled = raw.enabled
                            )
                        )
                        if (raw.actionable) {
                            childAncestorLabel = if (label.isNotBlank()) label else ancestorActionableLabel
                            childAncestorBounds = raw.bounds
                        }
                        if (raw.scrollable) childAncestorScrollable = true
                    }
                }
                for (child in raw.children) {
                    emit(child, childAncestorLabel, childAncestorBounds, childAncestorScrollable)
                }
            }
            emit(rawRoot, null, null, false)
        }

        if (keyboardOpen) {
            nodes.add(
                SnapshotNode(
                    ref = "@kb",
                    index = -1,
                    label = "keyboard open",
                    role = "keyboard",
                    className = "Keyboard",
                    packageName = currentPackage() ?: "",
                    bounds = Rect(),
                    line = "@kb [keyboard] \"keyboard open\"",
                    fingerprint = "keyboard",
                    liveNode = null,
                    clickable = false,
                    editable = false,
                    scrollable = false,
                    password = false,
                    enabled = true
                )
            )
        }

        val snap = Snapshot(
            packageName = currentPackage() ?: "",
            nodes = nodes,
            keyboardOpen = keyboardOpen,
            truncated = truncated
        )
        synchronized(registryLock) {
            prevRefRegistry = refRegistry
            prevSnapshot = lastSnapshot
            refRegistry = nodes.associate { n ->
                n.ref to RefRecord(
                    n.fingerprint, n.label, n.role, n.className, n.packageName, Rect(n.bounds)
                )
            }
            lastSnapshot = snap
        }
        return snap
    }

    /**
     * Maujooda registry pakad lo. Action/batch shuru hone se pehle ye
     * pakadna zaroori hai, kyunki diff ke liye liya gaya snapshot registry
     * badal deta hai aur user ka ref dekhi hui screen ka hota hai.
     */
    fun captureRefs(): RefCapture = synchronized(registryLock) {
        RefCapture(refRegistry, lastSnapshot)
    }

    /** Guard wali app saamne ho to khali snapshot (diff ke liye), tree nahi padhenge. */
    fun snapshotOrGuarded(): Snapshot {
        val pkg = currentPackage()
        if (Guard.isBlocked(pkg)) {
            return Snapshot(pkg ?: "", emptyList(), keyboardOpen = false, guarded = true)
        }
        return snapshot()
    }

    private fun isKeyboardWindowOpen(): Boolean {
        return try {
            windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
        } catch (e: Exception) {
            false
        }
    }

    private fun labelOf(node: AccessibilityNodeInfo): String {
        val text = normalize(node.text?.toString())
        val desc = normalize(node.contentDescription?.toString())
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            normalize(node.hintText?.toString())
        } else {
            ""
        }
        if (node.isPassword) {
            // Password ka text kabhi bahar nahi — sirf desc/hint.
            return desc.ifBlank { hint.ifBlank { "password" } }
        }
        if (node.isEditable) {
            return when {
                text.isNotBlank() && hint.isNotBlank() && text != hint -> "$hint = $text"
                text.isNotBlank() -> text
                hint.isNotBlank() -> hint
                else -> desc
            }
        }
        return when {
            text.isBlank() -> desc
            desc.isBlank() || desc == text -> text
            desc.contains(text) -> desc
            text.contains(desc) -> text
            else -> "$text · $desc"
        }
    }

    private fun normalize(s: String?): String =
        s?.replace(Regex("\\s+"), " ")?.trim().orEmpty()

    /**
     * Label hoist: bina-label wale clickable/editable dabbe par uske
     * bachcho ka text uthao, aur woh bachche alag line me mat do.
     * Beech me dusra actionable dabba ho to uske andar ka text nahi uthate.
     */
    private fun hoistLabels(raw: Raw) {
        if (raw.actionable && raw.label.isBlank()) {
            val found = mutableListOf<Raw>()
            fun collect(r: Raw) {
                for (child in r.children) {
                    if (found.size >= 3) return
                    if (child.actionable) continue
                    if (child.label.isNotBlank()) found.add(child)
                    collect(child)
                }
            }
            collect(raw)
            val labels = found.map { it.label }.distinct()
            if (labels.isNotEmpty()) {
                raw.hoistedLabel = labels.joinToString(" · ")
                for (f in found) f.consumed = true
            }
        }
        for (child in raw.children) hoistLabels(child)
    }

    private fun roleOf(raw: Raw): String {
        val cls = raw.className
        return when {
            raw.password -> "password"
            raw.editable -> "input"
            cls.contains("Switch") -> "switch"
            cls.contains("CheckBox") -> "checkbox"
            cls.contains("RadioButton") -> "radio"
            cls.contains("SeekBar") || cls.contains("Slider") -> "slider"
            cls.contains("Spinner") -> "dropdown"
            cls.contains("Button") || cls.contains("FloatingAction") -> "button"
            cls.contains("Image") -> "image"
            raw.scrollable && !raw.clickable -> "scroll"
            raw.clickable || raw.checkable -> "tap"
            cls.contains("Text") -> "text"
            else -> cls.lowercase().ifBlank { "node" }
        }
    }

    private fun lineOf(ref: String, role: String, label: String, raw: Raw): String {
        val sb = StringBuilder()
        sb.append(ref).append(" [").append(role).append("]")
        if (label.isNotBlank()) {
            val shown = if (label.length > 140) label.substring(0, 140) + "…" else label
            sb.append(" \"").append(shown.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"")
        }
        val suffix = mutableListOf<String>()
        if (raw.clickable || raw.checkable) suffix.add("tap")
        if (raw.editable) suffix.add("type")
        if (raw.scrollable) suffix.add("scroll")
        if (raw.longClickable && !raw.clickable) suffix.add("longtap")
        if (raw.checkable) suffix.add(if (raw.checked) "checked" else "unchecked")
        if (raw.password && raw.hasText) suffix.add("filled")
        if (raw.focused) suffix.add("focused")
        if (!raw.enabled) suffix.add("disabled")
        if (suffix.isNotEmpty()) sb.append(" ").append(suffix.joinToString(" "))
        return sb.toString()
    }

    private fun fingerprintOf(pkg: String, className: String, role: String, label: String): String =
        "$pkg|$className|$role|${label.lowercase().take(200)}"

    private fun iou(a: Rect, b: Rect): Double {
        val inter = Rect()
        if (!inter.setIntersect(a, b)) return 0.0
        val interArea = inter.width().toLong() * inter.height().toLong()
        val union = a.width().toLong() * a.height().toLong() +
            b.width().toLong() * b.height().toLong() - interArea
        return if (union <= 0) 0.0 else interArea.toDouble() / union.toDouble()
    }

    // ------------------------------------------------------------------ diff

    /**
     * Do snapshot ka ek-line diff: "+ naya", "- gaya", "~ badla".
     * Pehchan fingerprint se; label badla ho par jagah/class wahi ho to "~".
     */
    fun diffLines(before: Snapshot?, after: Snapshot): JSONArray {
        val out = JSONArray()
        if (before == null || before.guarded || after.guarded) return out
        val lines = mutableListOf<String>()
        if (before.packageName.isNotBlank() && after.packageName.isNotBlank() &&
            before.packageName != after.packageName
        ) {
            lines.add("package: ${before.packageName} -> ${after.packageName}")
        }
        // Exact fingerprint match (duplicates kram se).
        val beforeByFp = mutableMapOf<String, ArrayDeque<SnapshotNode>>()
        for (n in before.nodes) beforeByFp.getOrPut(n.fingerprint) { ArrayDeque() }.addLast(n)
        val added = mutableListOf<SnapshotNode>()
        val matchedBefore = mutableSetOf<SnapshotNode>()
        for (n in after.nodes) {
            val queue = beforeByFp[n.fingerprint]
            if (queue != null && queue.isNotEmpty()) {
                matchedBefore.add(queue.removeFirst())
            } else {
                added.add(n)
            }
        }
        val removed = before.nodes.filter { it !in matchedBefore }.toMutableList()
        // Badle hue: wahi class/role/package, lagbhag wahi jagah, label alag.
        val stillAdded = mutableListOf<SnapshotNode>()
        for (a in added) {
            val idx = removed.indexOfFirst { b ->
                b.className == a.className && b.role == a.role &&
                    b.packageName == a.packageName && b.label != a.label &&
                    (iou(a.bounds, b.bounds) > 0.4 || centerDistance(a.bounds, b.bounds) < 120)
            }
            if (idx >= 0) {
                removed.removeAt(idx)
                lines.add("~ ${a.line}")
            } else {
                stillAdded.add(a)
            }
        }
        for (a in stillAdded) lines.add("+ ${a.line}")
        for (r in removed) lines.add("- ${r.line}")

        val cap = 80
        for (line in lines.take(cap)) out.put(line)
        if (lines.size > cap) out.put("… +${lines.size - cap} aur badlaav")
        return out
    }

    private fun centerDistance(a: Rect, b: Rect): Int {
        val dx = abs((a.left + a.right) / 2 - (b.left + b.right) / 2)
        val dy = abs((a.top + b.bottom) / 2 - (b.top + b.bottom) / 2)
        return maxOf(dx, dy)
    }

    // ---------------------------------------------------------------- screen

    fun screenJson(
        includeBounds: Boolean,
        includeFingerprints: Boolean = false
    ): JSONObject {
        val snap = snapshot()
        val metrics = resources.displayMetrics
        val result = JSONObject()
            .put("package", snap.packageName)
            .put("app", DeviceInfo.appLabel(this, snap.packageName))
            // Route memory ke liye: app version badle to raasta purana chinhit.
            .put("app_version", DeviceInfo.appVersion(this, snap.packageName))
            .put("screen_width", metrics.widthPixels)
            .put("screen_height", metrics.heightPixels)
            .put("node_count", snap.nodes.size)
            .put("keyboard_open", snap.keyboardOpen)
            .put("lines", snap.lines(includeBounds))
        if (snap.truncated) result.put("truncated", true)
        if (includeFingerprints) {
            // Sirf maangne par (route recording/replay): ref -> fingerprint,
            // taaki kadam ref ank ki jagah asal pehchan se yaad rahe.
            val fingerprints = JSONObject()
            for (node in snap.nodes) {
                fingerprints.put(node.ref, node.fingerprint)
            }
            result.put("fingerprints", fingerprints)
        }
        return result
    }

    // ------------------------------------------------------------------- tap

    private fun normalizeRef(ref: String): String {
        val r = ref.trim()
        return when {
            r.startsWith("@") -> r
            r.startsWith("e") && r.drop(1).all { it.isDigit() } -> "@$r"
            r.all { it.isDigit() } && r.isNotEmpty() -> "@e$r"
            else -> r
        }
    }

    /**
     * Ref ko taaze tree me fingerprint (label+class+package+role) se
     * dobara dhoondho. Na mile to saaf error + candidates + taaza diff.
     * [before] diya ho to wahi taaza snapshot istemal hota hai.
     */
    fun resolveRef(
        refRaw: String,
        before: Snapshot?,
        captured: RefCapture? = null
    ): SnapshotNode {
        val ref = normalizeRef(refRaw)
        if (ref == "@kb") {
            throw CommandException("Keyboard wali line par tap nahi hota — field ya button chuno.")
        }
        val record: RefRecord?
        val prev: Snapshot?
        synchronized(registryLock) {
            when {
                // Sabse pakka: action se pehle pakdi gayi registry.
                captured != null -> {
                    record = captured.registry[ref]
                    prev = captured.snapshot
                }
                // before diya hai matlab wrapper ne abhi snapshot liya hai aur
                // registry badal chuki hai — user ka ref usse pehle wali screen
                // ka hai, isliye purani registry/snapshot istemal karo.
                before != null && before === lastSnapshot -> {
                    record = prevRefRegistry[ref] ?: refRegistry[ref]
                    prev = prevSnapshot ?: before
                }
                else -> {
                    record = refRegistry[ref]
                    prev = lastSnapshot
                }
            }
        }
        val fresh = before ?: snapshot()
        if (record != null) {
            val matches = fresh.nodes.filter { it.fingerprint == record.fingerprint }
            if (matches.isNotEmpty()) {
                // Kai ek jaise hon to purani jagah ke sabse paas wala.
                return matches.minByOrNull { centerDistance(it.bounds, record.bounds) }
                    ?: matches.first()
            }
            // Input field me text badal gaya ho to label "hint = value" badal
            // jata hai; hint hissa wahi ho to wahi field hai.
            val base = record.label.substringBefore(" = ")
            if (base.isNotBlank() && base != record.label) {
                val byBase = fresh.nodes.filter {
                    it.packageName == record.packageName &&
                        it.className == record.className &&
                        it.role == record.role &&
                        it.label.substringBefore(" = ") == base
                }
                if (byBase.isNotEmpty()) {
                    return byBase.minByOrNull { centerDistance(it.bounds, record.bounds) }
                        ?: byBase.first()
                }
            }
        }
        val candidates = JSONArray()
        val scored = if (record != null && record.label.isNotBlank()) {
            val wanted = record.label.lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
                .filter { it.length > 1 }.toSet()
            fresh.nodes.map { n ->
                val tokens = n.label.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).toSet()
                var score = wanted.intersect(tokens).size * 2
                if (n.role == record.role) score += 1
                if (n.className == record.className) score += 1
                n to score
            }.filter { it.second > 0 }.sortedByDescending { it.second }
        } else {
            fresh.nodes.filter { record == null || it.role == record.role }
                .map { it to 0 }
        }
        for ((n, _) in scored.take(6)) candidates.put(n.line)
        val details = JSONObject()
            .put("ref", ref)
            .put("candidates", candidates)
            .put("diff", diffLines(prev, fresh))
            .put("package", fresh.packageName)
        throw CommandException(
            if (record == null) {
                "Ref $ref pehchana nahi gaya. Pehle screen command chalao, phir usi ke ref istemal karo."
            } else {
                "Ref $ref (\"${record.label}\") ab screen par nahi mila — screen badal gayi hai. " +
                    "Candidates aur taaza diff saath hai."
            },
            details
        )
    }

    /** Node-first tap: ACTION_CLICK pehle, phir parent, aakhir me gesture. */
    fun tapNode(target: SnapshotNode): JSONObject {
        if (!target.enabled) {
            throw CommandException("Node band (disabled) hai: ${target.line}")
        }
        var via: String? = null
        val live = target.liveNode
        if (live != null) {
            if ((target.clickable || target.editable) &&
                tryAction(live, AccessibilityNodeInfo.ACTION_CLICK)
            ) {
                via = "node"
            } else if (target.editable && tryAction(live, AccessibilityNodeInfo.ACTION_FOCUS)) {
                via = "node"
            } else {
                var parent: AccessibilityNodeInfo? = try {
                    live.parent
                } catch (e: Exception) {
                    null
                }
                var hops = 0
                while (parent != null && hops < 5 && via == null) {
                    if (parent.isClickable &&
                        tryAction(parent, AccessibilityNodeInfo.ACTION_CLICK)
                    ) {
                        via = "parent"
                    } else {
                        parent = try {
                            parent.parent
                        } catch (e: Exception) {
                            null
                        }
                        hops++
                    }
                }
            }
        }
        if (via == null) {
            val cx = (target.bounds.left + target.bounds.right) / 2
            val cy = (target.bounds.top + target.bounds.bottom) / 2
            if (!gestureTap(cx, cy)) throw CommandException("Tap nahi ho paya: ${target.line}")
            via = "gesture"
        }
        overlay?.showTapMarker(
            (target.bounds.left + target.bounds.right) / 2,
            (target.bounds.top + target.bounds.bottom) / 2
        )
        return JSONObject()
            .put("tapped", true)
            .put("ref", target.ref)
            .put("label", target.label)
            .put("via", via)
    }

    fun tapRef(ref: String, before: Snapshot?, captured: RefCapture? = null): JSONObject =
        tapNode(resolveRef(ref, before, captured))

    /** Purana index bhi ref hi hai (@e<index>), fingerprint se re-resolve hoga. */
    fun tapIndex(index: Int, before: Snapshot?, captured: RefCapture? = null): JSONObject =
        tapRef("@e$index", before, captured)

    /** Label se tap (batch me kaam ka): pehle exact, phir contains; actionable pehle. */
    fun tapText(text: String, before: Snapshot?): JSONObject {
        val wanted = text.trim()
        if (wanted.isBlank()) throw CommandException("tap ke liye text khali hai.")
        val fresh = before ?: snapshot()
        val exact = fresh.nodes.filter { it.label.equals(wanted, ignoreCase = true) }
        val contains = fresh.nodes.filter {
            it.label.contains(wanted, ignoreCase = true)
        }
        val pool = exact.ifEmpty { contains }
        val target = pool.firstOrNull { it.clickable || it.editable } ?: pool.firstOrNull()
            ?: throw CommandException(
                "\"$wanted\" screen par nahi mila.",
                JSONObject()
                    .put("candidates", JSONArray().also { arr ->
                        for (n in fresh.nodes.take(10)) arr.put(n.line)
                    })
                    .put("package", fresh.packageName)
            )
        val result = tapNode(target)
        result.put("match_count", pool.size)
        return result
    }

    /**
     * Route replay ke liye: fingerprint (package|class|role|label) se taaze
     * tree me wahi node dhoondho. Ek jaise kai hon to [occurrence] wala.
     * Input field ka label "hint = value" badal gaya ho to hint hisse se
     * bhi milta hai. Na mile to error + candidates + taaza package —
     * andha tap kabhi nahi.
     */
    fun resolveFingerprint(
        fingerprint: String,
        occurrence: Int,
        before: Snapshot?
    ): SnapshotNode {
        val fresh = before ?: snapshot()
        var matches = fresh.nodes.filter { it.fingerprint == fingerprint }
        if (matches.isEmpty()) {
            val parts = fingerprint.split("|", limit = 4)
            if (parts.size == 4) {
                val (pkg, className, role, label) = parts
                val base = label.substringBefore(" = ")
                if (base.isNotBlank() && base != label) {
                    matches = fresh.nodes.filter {
                        it.packageName == pkg && it.className == className &&
                            it.role == role &&
                            it.label.lowercase().substringBefore(" = ") == base
                    }
                }
            }
        }
        if (matches.isEmpty() || occurrence < 0 || occurrence >= matches.size) {
            val parts = fingerprint.split("|", limit = 4)
            val role = parts.getOrNull(2)
            val candidates = JSONArray()
            for (n in fresh.nodes.filter { role == null || it.role == role }.take(8)) {
                candidates.put(n.line)
            }
            throw CommandException(
                "Raaste ka kadam screen par nahi mila (fingerprint mel nahi khaya) — " +
                    "screen badal gayi hai, andha tap nahi chalega.",
                JSONObject()
                    .put("fingerprint", fingerprint)
                    .put("occurrence", occurrence)
                    .put("match_count", matches.size)
                    .put("candidates", candidates)
                    .put("package", fresh.packageName)
            )
        }
        return matches[occurrence]
    }

    fun tapFingerprint(
        fingerprint: String,
        occurrence: Int,
        before: Snapshot?
    ): JSONObject = tapNode(resolveFingerprint(fingerprint, occurrence, before))

    /** Coordinate tap: us jagah ka sabse chhota actionable node pehle, warna gesture. */
    fun tapPoint(x: Int, y: Int, before: Snapshot?): JSONObject {
        val fresh = before ?: snapshotOrGuarded()
        if (!fresh.guarded) {
            val target = fresh.nodes
                .filter {
                    (it.clickable || it.editable) && it.enabled &&
                        x >= it.bounds.left && x < it.bounds.right &&
                        y >= it.bounds.top && y < it.bounds.bottom
                }
                .minByOrNull {
                    it.bounds.width().toLong() * it.bounds.height().toLong()
                }
            if (target != null) {
                val result = tapNode(target)
                result.put("x", x).put("y", y)
                return result
            }
        }
        if (!gestureTap(x, y)) throw CommandException("Tap nahi ho paya.")
        overlay?.showTapMarker(x, y)
        return JSONObject().put("tapped", true).put("x", x).put("y", y).put("via", "gesture")
    }

    private fun tryAction(node: AccessibilityNodeInfo, action: Int): Boolean = try {
        node.performAction(action)
    } catch (e: Exception) {
        false
    }

    private fun gestureTap(x: Int, y: Int): Boolean = gesture(
        Path().apply { moveTo(x.toFloat(), y.toFloat()) },
        durationMs = 90
    )

    private fun gesture(path: Path, durationMs: Long): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok = true
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    ok = false
                    latch.countDown()
                }
            },
            Handler(Looper.getMainLooper())
        )
        if (!dispatched) return false
        latch.await(3, TimeUnit.SECONDS)
        return ok
    }

    // ------------------------------------------------------------------ type

    /**
     * Text dalna: hamesha SET_TEXT pehle, paste fallback.
     * [ref] diya ho to wahi field (focus karke), warna focused field.
     * Password field me kabhi nahi.
     */
    fun typeText(
        text: String,
        append: Boolean,
        ref: String?,
        before: Snapshot?,
        captured: RefCapture? = null,
        fingerprint: String? = null,
        occurrence: Int = 0
    ): JSONObject {
        val targetNode: AccessibilityNodeInfo
        val targetLabel: String?
        if (!fingerprint.isNullOrBlank() || !ref.isNullOrBlank()) {
            // Route replay fingerprint se aata hai, aam type ref se.
            val target = if (!fingerprint.isNullOrBlank()) {
                resolveFingerprint(fingerprint, occurrence, before)
            } else {
                resolveRef(ref!!, before, captured)
            }
            if (target.password) {
                throw CommandException("Mana hai: password field me text nahi dalega.")
            }
            if (!target.editable) {
                throw CommandException("Ref ${target.ref} likhne wali jagah nahi hai: ${target.line}")
            }
            val live = target.liveNode
                ?: throw CommandException("Field ab screen par nahi hai: ${target.line}")
            // Focus pakka karo, phir SET_TEXT usi node par.
            if (!live.isFocused) {
                if (!tryAction(live, AccessibilityNodeInfo.ACTION_FOCUS)) {
                    tryAction(live, AccessibilityNodeInfo.ACTION_CLICK)
                }
            }
            targetNode = live
            targetLabel = target.label
        } else {
            val focused = findFocusedEditable()
                ?: throw CommandException(
                    "Koi likhne wali jagah focused nahi hai. Pehle field par tap karo, " +
                        "ya type me ref do."
                )
            if (focused.isPassword) {
                throw CommandException("Mana hai: password field me text nahi dalega.")
            }
            targetNode = focused
            targetLabel = null
        }

        val purana = targetNode.text?.toString().orEmpty()
        // Hint text kabhi-kabhi text me dikhta hai; append me use mat jodo
        // jab field khali ho — purana wahi hai jo asal me likha hai, isliye
        // sirf append par jodte hain, badalne par seedha naya.
        val naya = if (append) purana + text else text

        val args = Bundle()
        args.putCharSequence(
            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, naya
        )
        val setOk = try {
            targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (e: Exception) {
            false
        }
        if (setOk) {
            val result = JSONObject().put("typed", true)
                .put("length", text.length).put("via", "set_text")
            if (targetLabel != null) result.put("field", targetLabel)
            return result
        }

        // Dusra rasta: clipboard se paste.
        if (pasteViaClipboard(targetNode, naya)) {
            val result = JSONObject().put("typed", true)
                .put("length", text.length).put("via", "paste")
            if (targetLabel != null) result.put("field", targetLabel)
            return result
        }
        throw CommandException("Text nahi dal paya (field ne set_text aur paste dono mana kiye).")
    }

    private fun findFocusedEditable(): AccessibilityNodeInfo? {
        val inputFocus = try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (e: Exception) {
            null
        }
        if (inputFocus != null && inputFocus.isEditable) return inputFocus

        val root = rootInActiveWindow ?: return null
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 3000) {
            val node = stack.removeLast()
            visited++
            if (node.isEditable && node.isFocused) return node
            for (i in node.childCount - 1 downTo 0) {
                val child = try {
                    node.getChild(i)
                } catch (e: Exception) {
                    null
                }
                if (child != null) stack.addLast(child)
            }
        }
        return null
    }

    private fun pasteViaClipboard(node: AccessibilityNodeInfo, text: String): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        Handler(Looper.getMainLooper()).post {
            try {
                val clipboard =
                    getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("harkphone", text))
                ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (e: Exception) {
                ok = false
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        return ok
    }

    // ---------------------------------------------------------------- scroll

    /**
     * direction: "down" = neeche ka content dekho, "up" = upar ka,
     * "left"/"right" bhi. Node-first: scrollable node par ACTION_SCROLL_*
     * pehle (chaaron disha), na mile to swipe gesture.
     */
    fun scroll(direction: String): JSONObject {
        val dir = direction.lowercase().ifBlank { "down" }
        if (dir !in setOf("down", "up", "left", "right")) {
            throw CommandException("scroll direction galat hai: $direction (up/down/left/right)")
        }
        val actions = when (dir) {
            "down" -> listOf(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id,
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            )
            "up" -> listOf(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id,
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            )
            "left" -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id)
            else -> listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id)
        }
        val scrollable = findScrollable(actions)
        if (scrollable != null) {
            for (action in actions) {
                if (tryAction(scrollable, action)) {
                    return JSONObject().put("scrolled", true)
                        .put("direction", dir).put("via", "node")
                }
            }
        }

        // Swipe gesture: down dekhne ke liye ungli upar ki or.
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val path = Path()
        when (dir) {
            "down" -> {
                path.moveTo(w * 0.5f, h * 0.72f)
                path.lineTo(w * 0.5f, h * 0.32f)
            }
            "up" -> {
                path.moveTo(w * 0.5f, h * 0.32f)
                path.lineTo(w * 0.5f, h * 0.72f)
            }
            "left" -> {
                path.moveTo(w * 0.78f, h * 0.5f)
                path.lineTo(w * 0.22f, h * 0.5f)
            }
            else -> { // right
                path.moveTo(w * 0.22f, h * 0.5f)
                path.lineTo(w * 0.78f, h * 0.5f)
            }
        }
        if (!gesture(path, durationMs = 320)) {
            throw CommandException("Scroll nahi ho paya.")
        }
        return JSONObject().put("scrolled", true).put("direction", dir).put("via", "swipe")
    }

    private fun findScrollable(wantedActions: List<Int>): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0
        var best: AccessibilityNodeInfo? = null
        var bestArea = -1L
        var fallback: AccessibilityNodeInfo? = null
        var fallbackArea = -1L
        while (stack.isNotEmpty() && visited < 3000) {
            val node = stack.removeLast()
            visited++
            if (node.isScrollable && node.isVisibleToUser) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val area = bounds.width().toLong() * bounds.height().toLong()
                val actionIds = try {
                    node.actionList.map { it.id }
                } catch (e: Exception) {
                    emptyList()
                }
                if (wantedActions.any { it in actionIds }) {
                    if (area > bestArea) {
                        best = node
                        bestArea = area
                    }
                } else if (area > fallbackArea) {
                    fallback = node
                    fallbackArea = area
                }
            }
            for (i in node.childCount - 1 downTo 0) {
                val child = try {
                    node.getChild(i)
                } catch (e: Exception) {
                    null
                }
                if (child != null) stack.addLast(child)
            }
        }
        return best ?: fallback
    }

    // ------------------------------------------------------------- wait_for

    /**
     * Predicate ka intezaar: text dikhe / text gayab ho / package saamne aaye.
     * Milne par settle parakh kar jawab; timeout par saaf
     * {matched:false, settled:false} — error nahi, taaki batch aage ka
     * faisla khud le sake.
     */
    fun waitFor(
        text: String?,
        textGone: String?,
        packageName: String?,
        timeoutMs: Long
    ): JSONObject {
        val needsTree = !text.isNullOrBlank() || !textGone.isNullOrBlank()
        if (!needsTree && packageName.isNullOrBlank()) {
            throw CommandException("wait_for ke liye text, text_gone ya package me se ek chahiye.")
        }
        val startSnap = if (needsTree) snapshotOrGuarded() else null
        if (needsTree && startSnap != null && startSnap.guarded) {
            Guard.checkCurrentApp(currentPackage(), "wait_for")
        }
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastSnap: Snapshot? = startSnap
        while (true) {
            val pkgNow = currentPackage() ?: ""
            var matched = true
            if (!packageName.isNullOrBlank() && pkgNow != packageName) matched = false
            if (needsTree) {
                if (Guard.isBlocked(pkgNow)) {
                    Guard.checkCurrentApp(pkgNow, "wait_for")
                }
                val snap = snapshot()
                lastSnap = snap
                if (!text.isNullOrBlank() &&
                    snap.nodes.none { it.label.contains(text, ignoreCase = true) }
                ) {
                    matched = false
                }
                if (!textGone.isNullOrBlank() &&
                    snap.nodes.any { it.label.contains(textGone, ignoreCase = true) }
                ) {
                    matched = false
                }
            }
            if (matched) {
                val settled = awaitSettled(maxMs = 1500)
                val after = if (needsTree) snapshotOrGuarded() else null
                val result = JSONObject()
                    .put("matched", true)
                    .put("settled", settled)
                    .put("package", currentPackage() ?: "")
                if (after != null) {
                    result.put("diff", diffLines(startSnap, after))
                    result.put("node_count", after.nodes.size)
                }
                return result
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                val result = JSONObject()
                    .put("matched", false)
                    .put("settled", false)
                    .put("timeout", true)
                    .put("timeout_ms", timeoutMs)
                    .put("package", currentPackage() ?: "")
                if (lastSnap != null) {
                    result.put("diff", diffLines(startSnap, lastSnap))
                    result.put("node_count", lastSnap?.nodes?.size ?: 0)
                }
                return result
            }
            try {
                Thread.sleep(150)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CommandException("wait_for beech me ruk gaya.")
            }
        }
    }

    // ------------------------------------------------------------- back/home

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    // ------------------------------------------------------------- screenshot

    /**
     * Android 11+ accessibility screenshot. Default WebP quality 60,
     * ~768px chauda, base64 roop me. Jawab me coordinate contract hai:
     * tasveer ka aakar + asal screen aakar + scale, taaki tasveer par
     * chuna bindu tap ke nirdeshank me sahi badle
     * (tap_x = image_x * scale_x). Sirf maangne par banta hai.
     */
    fun screenshot(maxWidth: Int, quality: Int, formatArg: String): JSONObject {
        Guard.checkCurrentApp(currentPackage(), "screenshot")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw CommandException(
                "Screenshot ke liye Android 11 ya usse naya chahiye " +
                    "(ye phone Android ${Build.VERSION.RELEASE} hai)."
            )
        }
        val latch = CountDownLatch(1)
        var result: JSONObject? = null
        var error: String? = null

        // Glow/floating button tasveer me na aaye: pal bhar chhupao,
        // ek-do frame ruk kar screenshot lo, phir wapas dikhao.
        overlay?.setScreenshotHidden(true)
        Handler(Looper.getMainLooper()).postDelayed({
            takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    try {
                        val buffer = screenshot.hardwareBuffer
                        val hardwareBitmap =
                            Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        val bitmap = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                        buffer.close()
                        if (bitmap == null) {
                            error = "Screenshot ki tasveer nahi ban payi."
                        } else {
                            result = encodeScreenshot(bitmap, maxWidth, quality, formatArg)
                        }
                    } catch (e: Exception) {
                        error = "Screenshot fail: ${e.message}"
                    } finally {
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    error = "Screenshot fail (code $errorCode). " +
                        "Ho sakta hai app ne screenshot band rakha ho."
                    latch.countDown()
                }
            }
            )
        }, 70L)

        val samayPar = latch.await(10, TimeUnit.SECONDS)
        overlay?.setScreenshotHidden(false)
        if (!samayPar) {
            throw CommandException("Screenshot me der ho gayi (10 second).")
        }
        result?.let { return it }
        throw CommandException(error ?: "Screenshot fail ho gaya.")
    }

    @Suppress("DEPRECATION")
    private fun encodeScreenshot(
        bitmap: Bitmap,
        maxWidth: Int,
        quality: Int,
        formatArg: String
    ): JSONObject {
        // Chaudi hamesha 768px tak — jawab halka aur poora pahunche.
        val targetWidth = (if (maxWidth in 160..2048) maxWidth else Config.SCREENSHOT_MAX_WIDTH)
            .coerceAtMost(Config.SCREENSHOT_MAX_WIDTH)
        val scaled = if (bitmap.width > targetWidth) {
            val targetHeight =
                (bitmap.height.toLong() * targetWidth / bitmap.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
        } else {
            bitmap
        }
        val q = (if (quality in 10..95) quality else Config.SCREENSHOT_QUALITY).coerceAtMost(80)
        val format = formatArg.lowercase().ifBlank { "webp" }
        val compressFormat = when (format) {
            "jpeg", "jpg" -> Bitmap.CompressFormat.JPEG
            "png" -> Bitmap.CompressFormat.PNG
            else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.WEBP
            }
        }
        val outName = when (format) {
            "jpeg", "jpg" -> "jpeg"
            "png" -> "png"
            else -> "webp"
        }
        // Jawab ka aakar bandha rakho: tasveer bhari nikle to quality,
        // phir chaudi ghata kar dobara banao — taaki base64 jawab relay
        // se poora pahunche, beech me na kate.
        var finalBitmap = scaled
        var bytes = encodeBytes(finalBitmap, compressFormat, q)
        if (outName != "png") {
            for (lowerQ in listOf(45, 35, 25)) {
                if (bytes.size <= Config.SCREENSHOT_MAX_BYTES) break
                if (lowerQ < q) bytes = encodeBytes(finalBitmap, compressFormat, lowerQ)
            }
            for (smallerWidth in listOf(640, 512)) {
                if (bytes.size <= Config.SCREENSHOT_MAX_BYTES) break
                if (finalBitmap.width > smallerWidth) {
                    val smallerHeight = (finalBitmap.height.toLong() * smallerWidth /
                        finalBitmap.width).toInt().coerceAtLeast(1)
                    finalBitmap = Bitmap.createScaledBitmap(
                        finalBitmap, smallerWidth, smallerHeight, true
                    )
                    bytes = encodeBytes(finalBitmap, compressFormat, 40)
                }
            }
        }
        val metrics = resources.displayMetrics
        val scaleX = metrics.widthPixels.toDouble() / finalBitmap.width.toDouble()
        val scaleY = metrics.heightPixels.toDouble() / finalBitmap.height.toDouble()
        return JSONObject()
            .put("format", outName)
            .put("width", finalBitmap.width)
            .put("height", finalBitmap.height)
            .put("screen_width", metrics.widthPixels)
            .put("screen_height", metrics.heightPixels)
            .put("scale_x", scaleX)
            .put("scale_y", scaleY)
            .put(
                "coordinate_space",
                JSONObject()
                    .put("image", JSONArray().put(finalBitmap.width).put(finalBitmap.height))
                    .put("screen", JSONArray().put(metrics.widthPixels).put(metrics.heightPixels))
                    .put("scale", JSONArray().put(scaleX).put(scaleY))
                    .put("tap", "tap_x = image_x * scale_x, tap_y = image_y * scale_y")
            )
            .put("bytes", bytes.size)
            .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
    }

    private fun encodeBytes(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(format, quality, out)
        return out.toByteArray()
    }
}
