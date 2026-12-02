package pt.jorge.trilho

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import pt.jorge.trilho.core.Navigator
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** Serviço em primeiro plano: GPS + voz, funciona com o ecrã desligado. */
class NavService : Service(), LocationListener {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_SUMMARY = "summary"
        private const val CH = "navegacao"
        private const val NID = 1
    }

    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val pending = ArrayList<String>()
    private val speaking = AtomicInteger(0)
    private var focus: AudioFocusRequest? = null
    private var session: MediaSession? = null
    private var wake: PowerManager.WakeLock? = null
    private var lm: LocationManager? = null
    private var gpsLostWarned = false
    private var lastNotifText = ""
    private var lastNotifTime = 0L
    private var utt = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start()
            ACTION_STOP -> { stopNav(); return START_NOT_STICKY }
            ACTION_SUMMARY -> sayStatus()
            else -> if (!Nav.running) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun start() {
        val route = Nav.route
        if (route == null) { stopSelf(); return }
        createChannel()
        try {
            ServiceCompat.startForeground(this, NID, notification("A iniciar…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } catch (e: Exception) {
            Nav.info = "Não foi possível iniciar o GPS: ${e.message}"
            Nav.changed()
            stopSelf()
            return
        }
        if (Nav.running) return
        Nav.running = true
        // se estava a terminar uma navegação anterior, cancelar
        handler.removeCallbacksAndMessages(null)
        tts?.shutdown(); tts = null; ttsReady = false
        pending.clear(); speaking.set(0)
        try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        gpsLostWarned = false
        Nav.lastFixTime = 0

        Nav.navigator = Navigator(route) { text -> handler.post { speak(text) } }

        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "trilho:nav").apply { acquire(12 * 3600 * 1000L) }

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val t = tts ?: return@TextToSpeech
                val pt = Locale("pt", "PT")
                val r = t.setLanguage(pt)
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) t.setLanguage(Locale("pt"))
                try {
                    t.voices?.filter { it.locale.language == "pt" && it.locale.country == "PT" && !it.isNetworkConnectionRequired }
                        ?.maxByOrNull { it.quality }?.let { t.voice = it }
                } catch (_: Exception) {}
                t.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { if (speaking.decrementAndGet() <= 0) handler.post { releaseFocus() } }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) { if (speaking.decrementAndGet() <= 0) handler.post { releaseFocus() } }
                })
                ttsReady = true
                pending.forEach { speak(it) }
                pending.clear()
            } else {
                Nav.info = "A voz do telemóvel não está disponível."
                Nav.changed()
            }
        }

        setupMediaSession()

        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
        } catch (e: SecurityException) {
            Nav.info = "Falta a autorização de localização."
            Nav.changed()
            stopNav()
            return
        }
        speak("Navegação iniciada. ${Nav.track?.name ?: ""}. À espera do sinal de GPS.")
        handler.postDelayed(watchdog, 15000)
        Nav.changed()
    }

    // ------------------------------------------------------------------ GPS

    override fun onLocationChanged(loc: Location) {
        val nav = Nav.navigator ?: return
        if (gpsLostWarned) { gpsLostWarned = false; speak("Sinal de GPS recuperado.") }
        val hd = if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 0.6f) loc.bearing.toDouble() else Double.NaN
        val acc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else 20.0
        nav.onFix(loc.latitude, loc.longitude, acc, hd, System.currentTimeMillis())
        Nav.lastLat = loc.latitude
        Nav.lastLon = loc.longitude
        if (!hd.isNaN()) Nav.lastHeading = hd
        Nav.lastFixTime = System.currentTimeMillis()
        updateNotif(nav.nextLine())
        Nav.changed()
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) { speak("O GPS do telemóvel está desligado.") }

    private val watchdog = object : Runnable {
        override fun run() {
            if (!Nav.running) return
            val last = Nav.lastFixTime
            if (!gpsLostWarned && last > 0 && System.currentTimeMillis() - last > 45000) {
                gpsLostWarned = true
                speak("Sinal de GPS perdido.")
            }
            handler.postDelayed(this, 15000)
        }
    }

    // ------------------------------------------------------------------ voz

    private fun speak(text: String) {
        val t = tts
        if (t == null || !ttsReady) { pending.add(text); return }
        requestFocus()
        speaking.incrementAndGet()
        t.setSpeechRate(Nav.speechRate(this))
        t.speak(text, TextToSpeech.QUEUE_ADD, null, "u${utt++}")
    }

    private fun requestFocus() {
        if (focus != null) return
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val f = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .build()
        am.requestAudioFocus(f)
        focus = f
    }

    private fun releaseFocus() {
        val f = focus ?: return
        (getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(f)
        focus = null
    }

    private fun sayStatus() {
        val nav = Nav.navigator
        if (nav == null || !Nav.running) return
        val t = tts
        if (t != null && ttsReady) { t.stop(); speaking.set(0) }
        speak(nav.summary())
    }

    // ------------------------------------------------- botão do auricular

    private fun setupMediaSession() {
        val s = MediaSession(this, "trilho")
        s.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val ev = IntentCompat.getParcelableExtra(mediaButtonIntent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                if (ev != null && ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) {
                    when (ev.keyCode) {
                        KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> sayStatus()
                    }
                }
                return true
            }
            override fun onPlay() { sayStatus() }
            override fun onPause() { sayStatus() }
        })
        s.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
            .setState(PlaybackState.STATE_PLAYING, 0, 1f)
            .build())
        s.isActive = true
        session = s
    }

    // ------------------------------------------------------- notificação

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) {
            nm.createNotificationChannel(NotificationChannel(CH, "Navegação", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val sum = PendingIntent.getService(this, 1,
            Intent(this, NavService::class.java).setAction(ACTION_SUMMARY), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2,
            Intent(this, NavService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(Nav.track?.name ?: "Trilho em Voz")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Onde estou?", sum)
            .addAction(0, "Parar", stop)
            .build()
    }

    private fun updateNotif(text: String) {
        val now = System.currentTimeMillis()
        if (text == lastNotifText && now - lastNotifTime < 10000) return
        lastNotifText = text
        lastNotifTime = now
        getSystemService(NotificationManager::class.java).notify(NID, notification(text))
    }

    // -------------------------------------------------------------- parar

    private fun stopNav() {
        Nav.running = false
        handler.removeCallbacks(watchdog)
        try { lm?.removeUpdates(this) } catch (_: Exception) {}
        session?.release(); session = null
        val t = tts
        if (t != null && ttsReady) {
            t.stop()
            speaking.set(1)
            t.speak("Navegação terminada.", TextToSpeech.QUEUE_FLUSH, null, "fim")
            handler.postDelayed({ shutdown() }, 2500)
        } else shutdown()
        Nav.changed()
    }

    private fun shutdown() {
        releaseFocus()
        tts?.shutdown(); tts = null; ttsReady = false
        try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wake = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (Nav.running) {
            Nav.running = false
            try { lm?.removeUpdates(this) } catch (_: Exception) {}
            session?.release()
            tts?.shutdown()
            try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
            Nav.changed()
        }
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
