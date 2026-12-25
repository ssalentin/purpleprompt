package dev.t3talk

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import dev.t3talk.audio.CallAudio

class CallService : Service() {
    private var overlay: FloatingCall? = null
    private var audio: CallAudio? = null
    private var wake: PowerManager.WakeLock? = null
    private var closing = false
    private val renew = object : Runnable {
        override fun run() {
            if (closing) return
            wake?.acquire(10 * 60 * 1000L)
            main.postDelayed(this, 8 * 60 * 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // A CI-only probe can measure the synthetic playout level without writing PCM or logcat.
    private var probe: RtcPeer? = null
    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<out String>) {
        if (BuildConfig.TEST_TONE) {
            if (args.contains("nextOpeningAudio")) VoiceTiming.armProbe = true
            writer.println("testRms=" + probe?.testToneRms)
            writer.println("videoCounters " + probe?.video?.testCounters)
            writer.println("voiceTimingMs " + VoiceTiming.report())
        } else super.dump(fd, writer, args)
    }

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Sprachgespräche", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.rotate()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> {
                Talk.serviceStarted()
                if (Talk.call == null) {
                    // Android may reuse the service for a new start before the pending stop finishes.
                    closing = false
                    begin()
                }
            }
            END -> finishCall(null)
            MUTE -> { Talk.call?.toggleMute(); update() }
            ROUTE -> audio?.toggleSpeaker()
        }
        if (Talk.call == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun begin() {
        VoiceTiming.mark("service")
        val gateway = Talk.api
        if (gateway == null || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            finishCall("Bitte öffne Purple Prompt und erlaube den Mikrofonzugriff.")
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTICE, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else startForeground(NOTICE, notification())
            val prepared = if (!Talk.androidVoice && Talk.usingDirectOpenAi) Talk.takeInstantPeer() else null
            val dcid = if (Talk.usingDirectOpenAi) dev.t3talk.live.OpenAiLiveClient.DEFAULT_DCID else null
            val session = LiveCall(gateway, Talk.voice, { listener ->
                RtcPeer.take(applicationContext, listener, dcid).also { if (BuildConfig.TEST_TONE) probe = it }
            }, {
                update()
                // A short, distinct cue avoids waiting for a visual state change in the car.
                runCatching {
                    val tone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 25)
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP, 55)
                    main.postDelayed({ tone.release() }, 230)
                }
            }, ::finishCall, phoneFactory = if (Talk.androidVoice)
                { events -> PhoneSpeech(applicationContext, Talk.speech, events) } else null,
                preparedCall = prepared,
                keyFingerprint = Talk.openAiKeyFingerprint,
                costTracker = Talk.costs)
            Talk.previous = null
            Talk.call = session
            Talk.notificationChanged = {
                if (!refreshPending) {
                    refreshPending = true
                    main.postDelayed(refreshNotice, 500)
                }
            }
            Talk.error = null
            var launching = true
            audio = CallAudio(this, { route ->
                session.route = route
                if (!launching) {
                    Talk.notifyUi()
                    update()
                }
            }, { finishCall("Gespräch durch einen anderen Anruf oder eine Audio-App unterbrochen.") },
                { session.navigation(it); update() })
            audio?.start()
            if (closing) return
            VoiceTiming.mark("audioFocus")
            overlay = runCatching { FloatingCall(this) }.getOrNull()
            session.start()
            launching = false
            overlay?.sync()
            Talk.notifyUi()
            AssistantTrace.record(this, "svc.begin ok overlay=${overlay != null}")
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PurplePrompt:Conversation")
                .apply { setReferenceCounted(false) }
            renew.run()
        } catch (e: SecurityException) {
            AssistantTrace.record(this, "svc.begin sec=${e.javaClass.simpleName}")
            Talk.blockedStart = true
            finishCall("Android hat den Mikrofonstart blockiert. Starte das Gespräch bei geöffneter App.")
        } catch (e: RuntimeException) {
            AssistantTrace.record(this, "svc.begin err=${e.javaClass.simpleName}")
            Talk.blockedStart = Talk.call == null
            finishCall("Der Anruf konnte nicht gestartet werden. Bitte erneut versuchen.")
        }
    }

    private var refreshPending = false
    private val refreshNotice = Runnable { refreshPending = false; update() }
    private var lastNotice: CallNotice? = null

    internal fun notification(content: CallNotice = CallNotice.current()): Notification {
        fun pending(action: String, request: Int) = PendingIntent.getService(this, request,
            Intent(this, CallService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val session = Talk.call
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val public = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.wave)
            .setContentTitle(content.title)
            .setContentText(content.summary)
            .setOngoing(true)
            .build()
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.wave)
            .setContentTitle(content.title)
            .setContentText(content.line)
            .setStyle(Notification.BigTextStyle().bigText(content.details))
            .setPublicVersion(public)
            .setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(null, if (session?.muted == true) "Mikrofon an" else "Stumm", pending(MUTE, 2)).build())
            .addAction(Notification.Action.Builder(null, "Auflegen", pending(END, 3)).build())
            .build()
    }

    private fun update() {
        if (!closing && Talk.call != null) {
            val content = CallNotice.current()
            if (content == lastNotice) return
            getSystemService(NotificationManager::class.java).notify(NOTICE, notification(content))
            lastNotice = content
        }
    }

    private fun finishCall(message: String?) {
        if (closing) return
        closing = true
        Talk.notificationChanged = null
        main.removeCallbacks(refreshNotice)
        refreshPending = false
        lastNotice = null
        main.removeCallbacks(renew)
        overlay?.close()
        overlay = null
        Talk.call?.let { Talk.previous = it.jobs.takeIf { jobs -> jobs.size > 0 }; it.close() }
        Talk.call = null
        Talk.returnToDefault()
        probe = null
        audio?.stop()
        audio = null
        if (wake?.isHeld == true) wake?.release()
        wake = null
        Talk.error = message
        if (message == null && Talk.paired && !Talk.androidVoice) {
            if (Talk.usingDirectOpenAi && Talk.instantConnectEnabled) Talk.maybeWarmInstantConnect()
            else RtcPeer.warm(this, factory = true)
        }
        Talk.notifyUi()
        Talk.refreshJobs()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        finishCall(null)
        super.onDestroy()
    }

    companion object {
        const val START = "dev.t3talk.START"
        const val END = "dev.t3talk.END"
        const val MUTE = "dev.t3talk.MUTE"
        const val ROUTE = "dev.t3talk.ROUTE"
        private const val CHANNEL = "talk"
        private const val NOTICE = 24

        fun action(context: Context, action: String) {
            val intent = Intent(context, CallService::class.java).setAction(action)
            if (action == START) context.startForegroundService(intent) else context.startService(intent)
        }
    }
}

internal data class CallNotice(val title: String, val summary: String, val line: String, val details: String) {
    companion object {
        fun current(): CallNotice {
            val call = Talk.call
            val title = when {
                call == null || call.began == 0L -> "Purple Prompt verbindet …"
                call.navigation -> "Purple Prompt · Ansage läuft"
                call.muted -> "Purple Prompt · Stummgeschaltet"
                else -> "Purple Prompt · Im Gespräch"
            }
            val route = call?.route.orEmpty()
            val work = call?.let { WorkStatus.current(it.jobs.threads, it.sending, Talk.catalog) }
                ?: return CallNotice(title, route, route, route)
            val summary = if (call.jobs.threads.isEmpty()) "Übergabe an T3" else call.jobs.threadSummary
            val line = listOf(work.action, work.actor).filter { it.isNotBlank() }.joinToString(" · ")
            val details = listOf(line, work.title.take(100), summary, route).distinct()
                .filter { it.isNotBlank() }.joinToString("\n")
            return CallNotice(title, summary, line, details)
        }
    }
}
