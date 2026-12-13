package com.harkphone.app

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Relay se WebSocket judav. Phone khud bahar judta hai (koi port khula nahi).
 *
 * Bheja jata hai:
 *  jodi ke samay : {type:"pair", code, device_id, secret, name}
 *  judte hi      : {type:"hello", device_id, secret, name, battery, android}
 *  jodi todne par: {type:"unpair", device_id, secret}  (purana secret)
 *  command jawab : {id, ok, result} ya {id, ok:false, error}
 *
 * Relay se aata hai:
 *  {type:"paired"}            jodi pakki
 *  {type:"error", error:...}  kuch gadbad
 *  {id, cmd, args}            command (type:"command" ho to bhi chalega)
 *
 * Judav toote to khud dobara judta hai (2, 5, 10, 30, 60 second ruk-ruk kar),
 * jab tak jodi pakki hai ya jodi ka prayas chal raha hai.
 */
object RelayClient {

    enum class State { BAND, JUD_RAHA, JUDA, JODI_CHAL_RAHI }

    @Volatile
    var state: State = State.BAND
        private set

    @Volatile
    var lastError: String? = null
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Command ek ke baad ek chalein, isliye ek hi dhaaga. */
    private val commandExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "harkphone-command").apply { isDaemon = true }
    }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // 25s protocol ping: NAT/relay judav zinda rakhta hai, DO ko jagaye bina.
            .pingInterval(25, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var pendingPair = false

    @Volatile
    private var intentionalClose = false

    @Volatile
    private var reconnectAttempt = 0

    private var reconnectRunnable: Runnable? = null
    private var pairTimeoutRunnable: Runnable? = null

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        mainHandler.post {
            for (listener in listeners) {
                try {
                    listener()
                } catch (e: Exception) {
                    // UI ki galti judav na roke.
                }
            }
        }
    }

    private fun setState(naya: State, error: String? = null) {
        state = naya
        if (error != null) lastError = error
        notifyListeners()
        // Floating button ka rang (juda/offline) turant taaza ho.
        HarkAccessibilityService.instance?.refreshOverlayState()
    }

    fun urlTaiyaar(): Boolean = !Config.RELAY_URL.contains("REPLACE-ME")

    // ------------------------------------------------------------- judav

    @Synchronized
    fun connect(context: Context) {
        appContext = context.applicationContext
        DeviceStore.ensureIdentity(context)
        if (!urlTaiyaar()) {
            setState(
                State.BAND,
                "Relay ka URL abhi Config.kt me bharna baaki hai."
            )
            return
        }
        if (socket != null) return
        intentionalClose = false
        setState(if (pendingPair) State.JODI_CHAL_RAHI else State.JUD_RAHA)
        val request = Request.Builder().url(Config.RELAY_URL).build()
        socket = http.newWebSocket(request, listener)
    }

    @Synchronized
    fun disconnect() {
        intentionalClose = true
        pendingPair = false
        cancelReconnect()
        socket?.close(1000, "band")
        socket = null
        setState(State.BAND)
    }

    private fun scheduleReconnect() {
        val ctx = appContext ?: return
        if (intentionalClose) return
        if (!pendingPair && !DeviceStore.isPaired(ctx)) return
        cancelReconnect()
        val rukna = when (reconnectAttempt) {
            0 -> 2_000L
            1 -> 5_000L
            2 -> 10_000L
            3 -> 30_000L
            else -> 60_000L
        }
        reconnectAttempt++
        val runnable = Runnable {
            synchronized(this) { socket = null }
            connect(ctx)
        }
        reconnectRunnable = runnable
        mainHandler.postDelayed(runnable, rukna)
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    // --------------------------------------------------------------- jodi

    /** "Jodo" button: naam pakka karo, relay ko pair sandesh bhejo. */
    fun pair(context: Context, name: String) {
        appContext = context.applicationContext
        DeviceStore.ensureIdentity(context)
        DeviceStore.setName(context, name)
        if (!urlTaiyaar()) {
            setState(State.BAND, "Relay ka URL abhi Config.kt me bharna baaki hai.")
            return
        }
        pendingPair = true
        lastError = null
        setState(State.JODI_CHAL_RAHI)

        // 20 second me jawab na aaye to saaf batao, atke mat raho.
        pairTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val timeout = Runnable {
            if (pendingPair && !DeviceStore.isPaired(context)) {
                pendingPair = false
                setState(
                    State.BAND,
                    "Relay se jawab nahi aaya. Internet aur relay URL jaancho, phir dobara Jodo dabao."
                )
                disconnect()
            }
        }
        pairTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 20_000L)

        val maujooda = socket
        if (maujooda != null && state == State.JUDA) {
            sendPair(context, maujooda)
        } else {
            synchronized(this) {
                // Aadha khula socket ho to band karke taaza judav karo.
                if (socket != null && state != State.JUDA) {
                    intentionalClose = true
                    socket?.cancel()
                    socket = null
                    intentionalClose = false
                }
            }
            connect(context)
        }
    }

    private fun sendPair(context: Context, ws: WebSocket) {
        val sandesh = JSONObject()
            .put("type", "pair")
            .put("code", DeviceStore.pairCode(context))
            .put("device_id", DeviceStore.deviceId(context))
            .put("secret", DeviceStore.secret(context))
            .put("name", DeviceStore.name(context))
        ws.send(sandesh.toString())
    }

    /**
     * Jodi todo: relay ko purane secret ke saath unpair bhejo,
     * phir phone par secret badal do aur judav band karo.
     */
    fun unpair(context: Context) {
        appContext = context.applicationContext
        val puranaSecret = DeviceStore.secret(context)
        val deviceId = DeviceStore.deviceId(context)
        socket?.send(
            JSONObject()
                .put("type", "unpair")
                .put("device_id", deviceId)
                .put("secret", puranaSecret)
                .toString()
        )
        DeviceStore.unpairLocally(context)
        pendingPair = false
        pairTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        disconnect()
        lastError = null
        notifyListeners()
    }

    private fun sendHello(context: Context, ws: WebSocket) {
        val sandesh = JSONObject()
            .put("type", "hello")
            .put("device_id", DeviceStore.deviceId(context))
            .put("secret", DeviceStore.secret(context))
            .put("name", DeviceStore.name(context))
            .put("battery", DeviceInfo.batteryPercent(context))
            .put("android", Build.VERSION.RELEASE ?: "")
        ws.send(sandesh.toString())
    }

    // ------------------------------------------------------------ sandesh

    private val listener = object : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            reconnectAttempt = 0
            val ctx = appContext ?: return
            when {
                pendingPair -> {
                    setState(State.JODI_CHAL_RAHI)
                    sendPair(ctx, webSocket)
                }
                DeviceStore.isPaired(ctx) -> {
                    lastError = null
                    setState(State.JUDA)
                    sendHello(ctx, webSocket)
                }
                else -> {
                    // Na jodi pakki, na prayas: judav ka kaam nahi, band karo.
                    intentionalClose = true
                    webSocket.close(1000, "jodi nahi hai")
                    synchronized(this@RelayClient) { socket = null }
                    setState(State.BAND)
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val ctx = appContext ?: return
            val sandesh = try {
                JSONObject(text)
            } catch (e: Exception) {
                return
            }
            val type = sandesh.optString("type")
            when {
                type == "paired" -> {
                    pendingPair = false
                    pairTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    DeviceStore.markPaired(ctx)
                    lastError = null
                    setState(State.JUDA)
                    // Usi judav par hello, aur hamesha-wali service chalu.
                    sendHello(ctx, webSocket)
                    RelayService.start(ctx)
                }
                type == "error" || type == "pair_error" -> {
                    val galti = sandesh.optString("error")
                        .ifBlank { sandesh.optString("message") }
                        .ifBlank { "Relay ne mana kiya." }
                    if (pendingPair) {
                        pendingPair = false
                        pairTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                        setState(State.BAND, galti)
                        disconnect()
                    } else {
                        lastError = galti
                        notifyListeners()
                    }
                }
                sandesh.has("cmd") -> handleCommand(ctx, webSocket, sandesh)
                else -> {
                    // hello_ack, pong, unpair_ack aadi: kuch karna nahi.
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(this@RelayClient) {
                if (socket === webSocket) socket = null
            }
            if (!intentionalClose) {
                setState(State.BAND, "Judav band ho gaya ($code). Dobara jud raha hai…")
                scheduleReconnect()
            } else {
                setState(State.BAND)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            synchronized(this@RelayClient) {
                if (socket === webSocket) socket = null
            }
            if (!intentionalClose) {
                setState(
                    State.BAND,
                    "Judav fail: ${t.message ?: "internet/relay jaancho"}. Dobara koshish hogi…"
                )
                scheduleReconnect()
            } else {
                setState(State.BAND)
            }
        }
    }

    private fun handleCommand(context: Context, ws: WebSocket, sandesh: JSONObject) {
        val id: Any = if (sandesh.has("id") && !sandesh.isNull("id")) {
            sandesh.opt("id") ?: JSONObject.NULL
        } else {
            JSONObject.NULL
        }
        val cmd = sandesh.optString("cmd")
        val args = sandesh.optJSONObject("args") ?: JSONObject()

        commandExecutor.execute {
            val jawab = JSONObject().put("id", id)
            // Neela glow kinara: command chalte samay on, khatm ke
            // ~1.5 second baad off. Pause me kaam hota hi nahi, glow nahi.
            val glowOn = !DeviceStore.isPaused(context)
            if (glowOn) HarkAccessibilityService.instance?.commandStarted()
            try {
                val result = CommandHandler.execute(context, cmd, args)
                jawab.put("ok", true).put("result", result)
            } catch (e: CommandException) {
                jawab.put("ok", false).put("error", e.message ?: "Command fail ho gaya.")
                // Candidates/diff jaise details bhi saath bhejo.
                if (e.details != null) jawab.put("result", e.details)
            } catch (e: Exception) {
                jawab.put("ok", false)
                    .put("error", "Andar ki galti: ${e.message ?: e.javaClass.simpleName}")
            }
            if (glowOn) HarkAccessibilityService.instance?.commandFinished()
            ws.send(jawab.toString())
        }
    }
}
