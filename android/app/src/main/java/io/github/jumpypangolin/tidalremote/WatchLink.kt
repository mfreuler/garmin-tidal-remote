package io.github.jumpypangolin.tidalremote

import android.content.Context
import com.garmin.android.connectiq.ConnectIQ
import com.garmin.android.connectiq.IQApp
import com.garmin.android.connectiq.IQDevice
import com.garmin.android.connectiq.exception.InvalidStateException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The connection to the watch via the Connect IQ SDK, kept alive by WatchService.
 *
 * Tried and dropped (2026-10-29): the SDK's "binder service" mode, where Garmin Connect would start
 * the app per message. Garmin Connect 5.30.1 accepted the registration but never delivered a message.
 */
object WatchLink {

    private const val CHECK_TIMEOUT = 10_000L
    private const val SILENCE_LIMIT = 12 * 60_000L

    /** Set by the debug build to use the Connect IQ simulator over adb instead of the real watch. */
    var connectType = ConnectIQ.IQConnectType.WIRELESS

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val apps = Config.WATCH_APP_IDS.map { IQApp(it) }
    private var ciq: ConnectIQ? = null
    private var handler: CommandHandler? = null
    /** Bumped on every start and stop, so callbacks from an old connection are ignored. */
    private var generation = 0
    private var ready = false
    /** When the watch was last heard from; the watch pings every 5 minutes. */
    private var lastHeard = System.currentTimeMillis()
    private var watchdog: Job? = null

    /** Must be called on the main thread. */
    fun start(context: Context) {
        val ctx = context.applicationContext
        stop(ctx)
        handler = CommandHandler(ctx)
        val gen = ++generation
        startWatchdog(ctx)
        val instance = ConnectIQ.getInstance(ctx, connectType)
        ciq = instance
        instance.initialize(ctx, false, object : ConnectIQ.ConnectIQListener {
            override fun onSdkReady() {
                if (gen != generation) return
                ready = true
                CommandLog.add(ctx, "Connect IQ ready")
                if (!removeBinderRegistration(instance, ctx)) registerDevices(instance, ctx, gen)
            }

            override fun onInitializeError(status: ConnectIQ.IQSdkErrorStatus) {
                if (gen != generation) return
                CommandLog.add(ctx, "Connect IQ error: $status")
                reconnectLater(ctx, gen, 30_000L)
            }

            // Also when Garmin Connect is killed, e.g. by its own overnight update. Without a new
            // connection, watch messages still arrive but every reply fails (InvalidStateException).
            override fun onSdkShutDown() {
                if (gen != generation) return
                ready = false
                CommandLog.add(ctx, "Connect IQ shut down, reconnecting")
                reconnectLater(ctx, gen, 5_000L)
            }
        })
    }

    /**
     * Test for the gym problem: Garmin Connect sometimes stops passing messages between the watch and this
     * app, while the watch still shows as connected; restarting Garmin Connect fixed it. If no ping arrived
     * for 12 minutes while the watch is connected, rebuild the connection to Garmin Connect.
     */
    private fun startWatchdog(ctx: Context) {
        if (watchdog != null) return
        lastHeard = System.currentTimeMillis()
        watchdog = scope.launch {
            while (true) {
                delay(60_000L)
                if (System.currentTimeMillis() - lastHeard < SILENCE_LIMIT || !watchConnected()) continue
                lastHeard = System.currentTimeMillis()
                CommandLog.add(ctx, "No ping from the watch for 12 min: reconnecting to Garmin Connect")
                start(ctx)
            }
        }
    }

    private fun watchConnected(): Boolean = try {
        val instance = ciq
        instance != null && (instance.knownDevices ?: emptyList()).any {
            instance.getDeviceStatus(it) == IQDevice.IQDeviceStatus.CONNECTED
        }
    } catch (e: Exception) {
        false
    }

    private fun reconnectLater(ctx: Context, gen: Int, wait: Long) {
        scope.launch {
            delay(wait)
            if (gen == generation) start(ctx)
        }
    }

    /** Reconnects now and waits up to 5 s for the SDK, for a reply that just failed. */
    private suspend fun reconnectNow(ctx: Context): ConnectIQ? {
        CommandLog.add(ctx, "Lost Garmin Connect, reconnecting")
        start(ctx)
        repeat(50) {
            if (ready) return ciq
            delay(100)
        }
        return null
    }

    fun stop(ctx: Context) {
        generation++
        ready = false
        try {
            ciq?.unregisterAllForEvents()
            ciq?.shutdown(ctx)
        } catch (e: Exception) {
            // SDK already shut down
        }
        ciq = null
    }

    /**
     * Undoes a binder-service registration left by the dropped experiment; while it exists Garmin Connect
     * delivers nothing. The SDK shuts down after each removal, so this restarts it. Returns true if it did.
     */
    private fun removeBinderRegistration(instance: ConnectIQ, ctx: Context): Boolean {
        val config = Config(ctx)
        val id = config.wakeApps.firstOrNull() ?: return false
        config.wakeApps = config.wakeApps - id
        try {
            instance.unregisterAppFromUsingBinderService(id, ctx)
            CommandLog.add(ctx, "Removed old wake-up registration")
        } catch (e: Exception) {
            CommandLog.add(ctx, "Wake-up removal failed: ${e.javaClass.simpleName}")
        }
        start(ctx)
        return true
    }

    private fun registerDevices(instance: ConnectIQ, ctx: Context, gen: Int) {
        val devices = try {
            instance.knownDevices ?: emptyList()
        } catch (e: Exception) {
            CommandLog.add(ctx, "Cannot list watches: ${e.javaClass.simpleName}")
            emptyList()
        }
        if (devices.isEmpty()) CommandLog.add(ctx, "No watch found in Garmin Connect")
        for (device in devices) {
            CommandLog.add(ctx, "Listening to ${device.friendlyName}")
            // Logged so the command list shows when Garmin Connect loses the watch.
            instance.registerForDeviceEvents(device) { _, status ->
                if (gen != generation) return@registerForDeviceEvents
                CommandLog.add(ctx, "${device.friendlyName}: ${status.name.lowercase().replace('_', ' ')}")
            }
            for (app in apps) {
                register(instance, ctx, device, app, app, gen)
            }
            // The simulator delivers messages with an empty app id instead of the real one.
            if (connectType == ConnectIQ.IQConnectType.TETHERED) register(instance, ctx, device, IQApp(""), apps[0], gen)
        }
    }

    /**
     * Asks Garmin Connect for each watch's state and whether Tidal Remote is installed on it. The second
     * answer comes from the watch itself, so it tests the same channel the watch app's commands use.
     */
    fun check(ctx: Context) {
        val instance = ciq ?: return CommandLog.add(ctx, "Check: not connected to Garmin Connect")
        try {
            for (device in instance.knownDevices ?: emptyList()) {
                CommandLog.add(ctx, "Check ${device.friendlyName}: ${instance.getDeviceStatus(device).name.lowercase().replace('_', ' ')}")
                var answered = false
                instance.getApplicationInfo(Config.WATCH_APP_IDS[0], device, object : ConnectIQ.IQApplicationInfoListener {
                    override fun onApplicationInfoReceived(app: IQApp) {
                        answered = true
                        CommandLog.add(ctx, "Check: watch answered, Tidal Remote installed")
                    }

                    override fun onApplicationNotInstalled(applicationId: String) {
                        answered = true
                        CommandLog.add(ctx, "Check: watch answered, Tidal Remote not installed")
                    }
                })
                // "Connected" only means Bluetooth; silence here means the watch's app channel is stuck.
                scope.launch {
                    delay(CHECK_TIMEOUT)
                    if (answered) return@launch
                    // Test: rebuilding the connection may unstick Garmin Connect (restarting it did).
                    CommandLog.add(ctx, "Check: NO answer from the watch. Reconnecting to Garmin Connect, check again in a few seconds")
                    start(ctx)
                }
            }
        } catch (e: InvalidStateException) {
            CommandLog.add(ctx, "Check: lost Garmin Connect, reconnecting. Check again in a few seconds")
            start(ctx)
        } catch (e: Exception) {
            CommandLog.add(ctx, "Check failed: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Listens for messages from [listenApp] and sends the replies to [replyApp]. A lost SDK can't clean up
     * its old message receiver, so listeners from an earlier connection ignore messages (else commands run twice).
     */
    private fun register(instance: ConnectIQ, ctx: Context, device: IQDevice, listenApp: IQApp, replyApp: IQApp, gen: Int) {
        instance.registerForAppEvents(device, listenApp) { dev, _, message, status ->
            if (gen != generation) return@registerForAppEvents
            if (status == ConnectIQ.IQMessageStatus.SUCCESS) {
                onMessage(instance, ctx, dev, replyApp, message)
            } else {
                CommandLog.add(ctx, "Unreadable message from watch: $status")
            }
        }
    }

    private fun onMessage(instance: ConnectIQ, ctx: Context, device: IQDevice, app: IQApp, message: List<Any>) {
        // A Monkey C array arrives as one List element; flatten it to strings.
        lastHeard = System.currentTimeMillis()
        val parts = (if (message.size == 1 && message[0] is List<*>) message[0] as List<*> else message)
            .map { it.toString() }
        // Test for the gym problem: the watch pings every 5 minutes in the background. Logged, no answer.
        if (parts.firstOrNull() == "ping") return CommandLog.add(ctx, "Ping from watch")
        val handler = handler ?: return
        scope.launch {
            val reply = handler.handle(parts)
            if (send(ctx, ciq ?: instance, device, app, reply)) return@launch
            // The link to Garmin Connect broke (incoming messages can still arrive): reconnect, send again.
            val fresh = reconnectNow(ctx) ?: return@launch CommandLog.add(ctx, "Reply failed: Garmin Connect not ready")
            send(ctx, fresh, device, app, reply)
        }
    }

    /** Returns false only if the SDK is not connected to Garmin Connect. */
    private suspend fun send(ctx: Context, instance: ConnectIQ, device: IQDevice, app: IQApp, reply: List<Any>): Boolean =
        // Off the main thread: in simulator mode the SDK writes to a network socket directly.
        withContext(Dispatchers.IO) {
            try {
                instance.sendMessage(device, app, reply) { _, _, status ->
                    if (status != ConnectIQ.IQMessageStatus.SUCCESS) CommandLog.add(ctx, "Reply failed: $status")
                }
                true
            } catch (e: InvalidStateException) {
                false
            } catch (e: Exception) {
                CommandLog.add(ctx, "Reply failed: ${e.javaClass.simpleName}")
                true
            }
        }
}
