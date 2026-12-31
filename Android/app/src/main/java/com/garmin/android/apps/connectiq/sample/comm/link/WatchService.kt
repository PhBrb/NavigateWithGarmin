package com.garmin.android.apps.connectiq.sample.comm.link

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.garmin.android.apps.connectiq.sample.comm.MainActivity
import com.garmin.android.apps.connectiq.sample.comm.NavigateApp
import com.garmin.android.apps.connectiq.sample.comm.R
import com.garmin.android.connectiq.ConnectIQ
import com.garmin.android.connectiq.IQApp
import com.garmin.android.connectiq.IQDevice
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Answers the watch while the phone is in a pocket. The watch knows its position and asks for the
 * tiles it is missing, so this service needs no memory of what was sent. It only needs a location if the
 * user wants the watch to use the GPS of the phone.
 * Requests come as web requests or as messages, whichever gets through.
 */
class WatchService : Service() {
    private val app get() = application as NavigateApp
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val watchApp = IQApp(WATCH_APP_ID)
    private lateinit var connectIQ: ConnectIQ
    private lateinit var position: PhonePosition
    private val roadsFirst = RoadsFirst()
    private val reopener = Reopener(SystemClock::elapsedRealtime)
    private val notifyClosed = Runnable { if (!stopped) notifyClosed() }
    private val reopenAlarm = Alarm("reopen") { checkReopener() }

    /** The person closed the watch app, so the notification of this service should not stay forever. */
    private val stopAlarm = Alarm("stop") {
        app.stoppedByItself = true
        stopSelf()
    }

    // While trying web requests.
    private var testing = false
    private var webRequests = 0
    private val endTest = Runnable {
        finishTest(if (webRequests == 0) R.string.web_test_nothing else R.string.web_test_no_way_back)
    }
    private var server: LocalServer? = null
    private var ready = false
    private var stopped = false
    private var devices = listOf<IQDevice>()

    // One message at a time: a second one while the first is on its way slows both down.
    private var sending = false
    private var sendNumber = 0
    private var waiting: (() -> Unit)? = null
    private val sendTimeout = Runnable { sendDone() }
    private var announcedDataId: Int? = null
    private var sentWay: List<Any>? = null
    private val libraryListener: () -> Unit = { announceData() }

    override fun onCreate() {
        super.onCreate()
        app.serviceRunning = true
        app.watchStatus = getString(R.string.watch_starting)
        app.addListener(libraryListener)
        position = PhonePosition(this) { if (!stopped) app.phonePosition = positionStatus() }
        server = try {
            LocalServer(position = ::positionFor, way = ::wayFor) { request ->
                main.post {
                    onContact(request.goodbye)
                    showActive()
                    wakePosition(request)
                    onWebRequest(request)
                }
                val entry = app.loadLog.onRequest(request, byMessage = false, phoneState())
                messageFor(request, byMessage = false).also { app.loadLog.onAnswer(entry, it) }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Port ${LocalServer.PORT} is taken, only messages will work", e)
            null
        }
        connectIQ = ConnectIQ.getInstance(this, ConnectIQ.IQConnectType.WIRELESS)
        connectIQ.initialize(this, false, object : ConnectIQ.ConnectIQListener {
            override fun onSdkReady() {
                ready = true
                attachDevices()
            }

            override fun onInitializeError(status: ConnectIQ.IQSdkErrorStatus) {
                ready = false
                show(getString(R.string.watch_error, status.name))
            }

            override fun onSdkShutDown() {
                ready = false
            }
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android only lets the service see the location if it says so.
            val location = usesPhone() && PhonePosition.isAllowed(this)
            startForeground(
                1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    if (location) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
            )
        } else {
            startForeground(1, notification())
        }
        if (!usesPhone()) position.stop()
        app.phonePosition = positionStatus()
        app.stoppedByItself = false
        stopAlarm.cancel()
        if (intent?.action == ACTION_OPEN && ready) openOnWatch()
        if (intent?.action == ACTION_TEST_WEB) startTest()
        if (intent?.action == ACTION_NOTIFY) notifyClosed()
        return START_STICKY
    }

    override fun onDestroy() {
        stopped = true
        main.removeCallbacksAndMessages(null)
        reopenAlarm.cancel()
        stopAlarm.cancel()
        server?.close()
        position.stop()
        app.removeListener(libraryListener)
        try {
            connectIQ.unregisterAllForEvents()
            connectIQ.shutdown(this)
        } catch (e: Exception) {
            Log.d(TAG, "Already shut down", e)
        }
        worker.shutdown()
        app.serviceRunning = false
        app.phonePosition = null
        if (testing) app.webTest = null
        app.watchStatus = getString(R.string.watch_stopped)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun attachDevices() = guarded {
        devices = connectIQ.knownDevices.orEmpty()
        if (devices.isEmpty()) show(getString(R.string.watch_none))
        for (device in devices) {
            connectIQ.registerForDeviceEvents(device) { changed, status -> main.post { onStatus(changed, status) } }
            connectIQ.registerForAppEvents(device, watchApp) { from, _, message, _ ->
                if (Protocol.isGoodbye(message)) main.post { onContact(goodbye = true) }
                Protocol.parseRequest(message)?.let { request ->
                    val entry = app.loadLog.onRequest(request, byMessage = true, phoneState())
                    main.post {
                        onContact() // not in answer(), which may run again after a goodbye
                        answer(from, request, entry)
                    }
                }
            }
            onStatus(device, connectIQ.getDeviceStatus(device))
        }
    }

    /**
     * Makes a watch that uses messages try web requests. It gets the announcement of other data, so that it asks
     * for the styles, and then no answers to its messages.
     */
    private fun startTest() {
        val device = devices.firstOrNull(::isConnected)
        if (!ready || device == null) {
            app.webTest = getString(R.string.web_test_no_watch)
            return
        }
        testing = true
        webRequests = 0
        app.webTest = getString(R.string.web_test_running)
        main.removeCallbacks(endTest)
        main.postDelayed(endTest, TEST_MS)
        waiting = null
        val announce = {
            sending = true
            transmit(device, Protocol.dataMessage(dataId() xor 1)) {}
        }
        if (sending) waiting = announce else announce()
    }

    private fun onWebRequest(request: Protocol.Request) {
        if (!testing) return
        webRequests++
        // Only an answer that came back gives the watch the current data.
        if (request.dataId == dataId()) finishTest(R.string.web_test_works)
    }

    private fun finishTest(result: Int) {
        testing = false
        main.removeCallbacks(endTest)
        app.webTest = getString(result)
    }

    private fun onStatus(device: IQDevice, status: IQDevice.IQDeviceStatus?) {
        if (stopped) return
        if (status != IQDevice.IQDeviceStatus.CONNECTED) {
            if (devices.none { it != device && isConnected(it) }) {
                show(getString(R.string.watch_disconnected, device.friendlyName))
            }
            return
        }
        show(getString(R.string.watch_connected, device.friendlyName))
        guarded {
            connectIQ.getApplicationInfo(WATCH_APP_ID, device, object : ConnectIQ.IQApplicationInfoListener {
                override fun onApplicationInfoReceived(info: IQApp) = Unit
                override fun onApplicationNotInstalled(id: String) {
                    main.post { show(getString(R.string.watch_no_app, device.friendlyName)) }
                }
            })
        }
        announcedDataId = null
        announceData()
    }

    private fun isConnected(device: IQDevice) = try {
        connectIQ.getDeviceStatus(device) == IQDevice.IQDeviceStatus.CONNECTED
    } catch (e: Exception) {
        false
    }

    private fun answer(device: IQDevice, request: Protocol.Request, entry: LoadLog.Entry?) {
        if (stopped) return
        wakePosition(request)
        if (testing) { // the watch gives up on messages after four without an answer
            app.loadLog.onIgnored(entry)
            return
        }
        if (sending) { // the newest request replaces an older one that is still waiting
            waiting = { answer(device, request, entry) }
            return
        }
        if (request.tiles.isEmpty() && request.dataId == dataId() && !request.wantsInfo &&
            request.wayAnswer == null && request.turnsFrom == null && request.endedRoute == null) {
            app.infoPage.onPosition(app.library.state.route, request.position)
            showActive()
            val way = wayFor(request)
            val fields = positionFor(request)
            // The position comes often, so the way may take its place when something is new.
            val message = if (way != null && (fields == null || way.drop(2) != sentWay?.drop(2))) {
                sentWay = way
                listOf<Any>("w") + way
            } else {
                // Without a position, the watch at least has to know that the phone still answers.
                fields?.let(Protocol::positionMessage) ?: if (usesPhone()) Protocol.dataMessage(dataId()) else return
            }
            sending = true
            transmit(device, message) {}
            return
        }
        sending = true
        worker.execute {
            val message = messageFor(request, byMessage = true)
            app.loadLog.onAnswer(entry, message)
            main.post {
                transmit(device, message) {
                    app.loadLog.onDelivered(entry)
                    showActive()
                }
            }
        }
    }

    /** What may slow the phone down. */
    private fun phoneState(): String {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        return "screen " + (if (power.isInteractive) "on" else "off") + if (power.isPowerSaveMode) " battery saver" else ""
    }

    private fun dataId() = Protocol.dataId(app.library.state.dataId, watchOptions())

    /** The watch keeps its own GPS off as long as this phone answers, so it has to know if this phone can't help. */
    private fun watchOptions() = app.options.let {
        if (it.source == PositionSource.PHONE && !position.canWork()) it.copy(source = PositionSource.WATCH) else it
    }

    private fun messageFor(request: Protocol.Request, byMessage: Boolean): List<Any> {
        app.infoPage.onPosition(app.library.state.route, request.position)
        val dataId = dataId()
        val ended = request.endedRoute
        if (ended != null) { // also if the maps have changed since then
            app.library.state.route?.takeIf { TurnGuide.routeId(it) == ended }?.let {
                app.infoPage.forget()
                app.library.finishRoute(it)
            }
            return Protocol.endedMessage(dataId)
        }
        val wayAnswer = request.wayAnswer
        if (wayAnswer != null && request.dataId == dataId) {
            app.wayGuide.onAnswer(wayAnswer)
            return app.wayGuide.message()
        }
        val turnsFrom = request.turnsFrom
        if (turnsFrom != null && request.dataId == dataId) {
            val state = app.library.state
            return app.turnGuide.message(dataId, state.route, state.dataId, turnsFrom, app.options.turns) { Base64.encodeToString(it, Base64.NO_WRAP) }
        }
        if (request.wantsInfo && request.dataId == dataId) return Protocol.infoMessage(dataId, app.infoPage.lines(request.speed))
        return Protocol.answer(dataId, request, app.library::tile, { Base64.encodeToString(it, Base64.NO_WRAP) }, watchOptions(),
            roadsFirst.takeIf { byMessage && app.options.roadsFirst }) // web requests are fast without it
    }

    /** Whether there is something to say about a way back. A question about it already gets it as the answer. */
    private fun wayFor(request: Protocol.Request) =
        if (request.version < 4 || request.wayAnswer != null || request.position == null) null else app.wayGuide.summary()

    private fun usesPhone() = app.options.source != PositionSource.WATCH

    private fun wakePosition(request: Protocol.Request) {
        if (!stopped && usesPhone() && Protocol.canUsePhonePosition(request)) position.onWatchAsked()
    }

    /** What the user should know about the phone's GPS, or null if the watch does not use it. */
    private fun positionStatus(): String? {
        if (!usesPhone()) return null
        return when (position.state()) {
            PhonePosition.State.NO_PERMISSION -> getString(R.string.phone_gps_no_permission)
            PhonePosition.State.SWITCHED_OFF -> getString(R.string.phone_gps_switched_off)
            PhonePosition.State.NO_GPS -> getString(R.string.phone_gps_missing)
            PhonePosition.State.NOT_ASKED -> getString(R.string.phone_gps_not_asked)
            PhonePosition.State.SEARCHING -> getString(R.string.phone_gps_searching)
            PhonePosition.State.ROUGH -> getString(R.string.phone_gps_rough, position.accuracy() ?: 0)
            PhonePosition.State.WORKING -> getString(R.string.phone_gps_working, position.accuracy() ?: 0)
        }
    }

    private fun positionFor(request: Protocol.Request) =
        if (usesPhone() && Protocol.canUsePhonePosition(request)) position.fields() else null

    private fun showActive() =
        show(getString(R.string.watch_active, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())))

    /** Tells a watch that is already showing something about a new route, map or look. */
    private fun announceData() {
        val dataId = dataId()
        if (!ready || stopped || app.library.state.dataId == 0 || dataId == announcedDataId) return
        if (sending) {
            if (waiting == null) waiting = { announceData() }
            return
        }
        val device = devices.firstOrNull(::isConnected) ?: return
        announcedDataId = dataId
        sending = true
        transmit(device, Protocol.dataMessage(dataId)) {}
    }

    private fun transmit(device: IQDevice, message: List<Any>, onSuccess: () -> Unit) {
        if (stopped) return
        val number = ++sendNumber
        main.postDelayed(sendTimeout, SEND_TIMEOUT_MS)
        try {
            connectIQ.sendMessage(device, watchApp, message) { _, _, status ->
                main.post {
                    if (stopped || number != sendNumber || !sending) return@post // too late, already given up
                    if (status == ConnectIQ.IQMessageStatus.SUCCESS) {
                        onSuccess()
                    } else {
                        Log.w(TAG, "Message not delivered: $status")
                        // The watch app is simply not open when only the announcement fails.
                        if (message[0] == "t") {
                            show(getString(R.string.watch_send_failed, device.friendlyName, status.name))
                        }
                    }
                    sendDone()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot send", e)
            sendDone()
        }
    }

    private fun sendDone() {
        main.removeCallbacks(sendTimeout)
        sending = false
        val next = waiting
        waiting = null
        if (next != null) next() else announceData()
    }

    private fun openOnWatch() = guarded {
        val device = devices.firstOrNull(::isConnected) ?: return@guarded
        connectIQ.openApplication(device, watchApp) { _, _, status -> Log.d(TAG, "Open on watch: $status") }
    }

    private fun onContact(goodbye: Boolean = false) {
        if (stopped) return
        if (goodbye) reopener.onGoodbye() else reopener.onContact()
        main.removeCallbacks(notifyClosed)
        NotificationManagerCompat.from(this).cancel(CLOSED_NOTIFICATION)
        scheduleReopener()
        if (goodbye && app.stopAfterGoodbye) stopAlarm.set(SystemClock.elapsedRealtime() + STOP_MS) else stopAlarm.cancel()
    }

    /** Calls [action] at a time, also while the phone sleeps in a pocket, which stops the clock of a [Handler]. */
    private inner class Alarm(private val tag: String, private val action: () -> Unit) {
        private val run = Runnable { if (!stopped) action() }
        private val listener = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) AlarmManager.OnAlarmListener { run.run() } else null

        fun set(due: Long) {
            cancel()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && listener != null) {
                try {
                    getSystemService(AlarmManager::class.java)
                        .setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, due, tag, listener, main)
                    return
                } catch (e: SecurityException) {
                    Log.w(TAG, "No exact alarm", e)
                }
            }
            main.postDelayed(run, (due - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        }

        fun cancel() {
            main.removeCallbacks(run)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && listener != null) {
                getSystemService(AlarmManager::class.java).cancel(listener)
            }
        }
    }

    private fun scheduleReopener() {
        val due = reopener.due
        if (due == null) reopenAlarm.cancel() else reopenAlarm.set(due)
    }

    private fun checkReopener() {
        if (stopped) return
        val device = devices.firstOrNull(::isConnected)
        if (reopener.check(ready && device != null) && app.options.reopen && device != null) offerToReopen(device)
        scheduleReopener()
    }

    private fun offerToReopen(device: IQDevice) = guarded {
        if (reopener.offers == 1) {
            // On the watch the notification would cover the question, so it leaves some time to answer that.
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NavigatePlusPlus:closed").acquire(PROMPT_MS + 1000)
            main.postDelayed(notifyClosed, PROMPT_MS)
        }
        connectIQ.openApplication(device, watchApp) { _, _, status ->
            main.post {
                if (stopped) return@post
                val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
                app.loadLog.note("Watch app quiet, offered to reopen it at $time: ${status.name}")
                if (status == ConnectIQ.IQOpenApplicationStatus.APP_IS_ALREADY_RUNNING) {
                    main.removeCallbacks(notifyClosed)
                    reopener.onStillOpen()
                    scheduleReopener()
                }
            }
        }
    }

    /** Garmin Connect shows the notifications of the phone on the watch, together with their buttons. */
    private fun notifyClosed() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(
                CLOSED_CHANNEL, getString(R.string.reopen_channel), NotificationManager.IMPORTANCE_HIGH
            ))
        }
        val intent = Intent(this, WatchService::class.java).setAction(ACTION_OPEN)
        val open = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, 1, intent, PendingIntent.FLAG_IMMUTABLE)
        } else {
            PendingIntent.getService(this, 1, intent, PendingIntent.FLAG_IMMUTABLE)
        }
        val notification = NotificationCompat.Builder(this, CLOSED_CHANNEL)
            .setContentTitle(getString(R.string.reopen_title))
            .setContentText(getString(R.string.reopen_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(open)
            .addAction(R.drawable.ic_notification, getString(R.string.reopen_action), open)
            .setTimeoutAfter(Reopener.GIVE_UP_MS)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(CLOSED_NOTIFICATION, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Not allowed to notify", e)
        }
    }

    private fun show(status: String) {
        if (!stopped) app.watchStatus = status
    }

    /** The SDK throws when Garmin Connect is missing or was updated in the background. */
    private fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            Log.w(TAG, "Garmin Connect is not available", e)
            show(getString(R.string.watch_error, e.javaClass.simpleName))
        }
    }

    private fun notification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "WatchService"
        private const val CHANNEL = "watch"
        private const val CLOSED_CHANNEL = "closed"
        private const val CLOSED_NOTIFICATION = 3
        private const val PROMPT_MS = 15_000L
        private const val STOP_MS = 600_000L
        private const val ACTION_OPEN = "open"
        private const val ACTION_TEST_WEB = "test web"
        private const val ACTION_NOTIFY = "notify"

        /** Four messages without an answer take the watch about 90 seconds. */
        private const val TEST_MS = 180_000L
        private const val WATCH_APP_ID = "1c673eb3-949a-4ada-8cb6-a3a43df81981"
        private const val SEND_TIMEOUT_MS = 30_000L

        fun start(context: Context, openOnWatch: Boolean = false) {
            val intent = Intent(context, WatchService::class.java)
            if (openOnWatch) intent.action = ACTION_OPEN
            ContextCompat.startForegroundService(context, intent)
        }

        fun testWeb(context: Context) = ContextCompat.startForegroundService(
            context, Intent(context, WatchService::class.java).setAction(ACTION_TEST_WEB)
        )

        /** Shows the notification about a closed watch app, to try it. */
        fun tryNotification(context: Context) = ContextCompat.startForegroundService(
            context, Intent(context, WatchService::class.java).setAction(ACTION_NOTIFY)
        )

        fun stop(context: Context) {
            context.stopService(Intent(context, WatchService::class.java))
        }
    }
}
