package com.example.callrecorder

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.CallLog
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CallMonitorService : Service() {

    companion object {
        var isRunning = false
            private set
        var instance: CallMonitorService? = null
            private set

        const val ACTION_CALL_EVENT = "call_event"
        const val ACTION_START_MANUAL = "com.example.callrecorder.START_MANUAL"
        const val ACTION_STOP_MANUAL = "com.example.callrecorder.STOP_MANUAL"
        const val EXTRA_STATE = "state" // RINGING, OFFHOOK, IDLE
        const val EXTRA_NUMBER = "number"
        const val EXTRA_SUB = "subId"
        const val EXTRA_DIR = "dir" // in, out, unknown
    }

    private var wm: WindowManager? = null
    private var overlay: View? = null
    private var recorder: MediaRecorder? = null
    private var outFile: File? = null
    private var isRecording = false
    private var lastNumber: String = ""
    private var lastSubId: Int = -1
    private var lastDir: String = "unknown"

    // Чтобы различать входящий/исходящий: входящий всегда даёт RINGING до OFFHOOK,
    // исходящий на Android 13 приходит сразу OFFHOOK (NEW_OUTGOING_CALL недоступен без
    // PROCESS_OUTGOING_CALLS, которое на API 29+ не выдаётся).
    private var ringingSeen = false
    private var recStartMs: Long = 0L

    // Детектор тишины: прошивка глушит микрофон в сотовых звонках — файл выходит
    // полноразмерным, но с нулевым звуком. Опрашиваем maxAmplitude и помечаем
    // такие файлы префиксом SILENT_, чтобы не разбирать их потом.
    private val ampHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var ampRunnable: android.os.Runnable? = null
    private var maxAmp = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        instance = this
        createChannel()
        startForeground(1, buildMonitorNotification("Готов к записи. Только вручную."))
    }

    override fun onDestroy() {
        stopRecordingInternal()
        hideOverlay()
        isRunning = false
        instance = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_MANUAL -> {
                lastNumber = ""
                lastSubId = -1
                lastDir = "manual"
                startRecordingInternal(manual = true)
                updateNotif()
            }
            ACTION_STOP_MANUAL -> {
                stopRecordingInternal()
                updateNotif()
            }
            ACTION_CALL_EVENT -> {
            val state = intent.getStringExtra(EXTRA_STATE) ?: return START_STICKY
            // Номер и subId берём из интента (для исходящих — из NEW_OUTGOING_CALL,
            // если сработает; иначе подхватим из CallLog при IDLE).
            lastNumber = intent.getStringExtra(EXTRA_NUMBER) ?: ""
            lastSubId = intent.getIntExtra(EXTRA_SUB, -1)
            when (state) {
                "RINGING" -> {
                    ringingSeen = true
                    lastDir = "in"
                    showOverlay()
                }
                "OFFHOOK" -> {
                    // Входящий: был RINGING. Исходящий: RINGING не было.
                    lastDir = if (ringingSeen) "in" else "out"
                    showOverlay()
                }
                "IDLE" -> {
                    if (isRecording) {
                        stopRecordingInternal()
                        resolveNumberIfNeeded() // добираем номер из CallLog, если пустой
                    }
                    hideOverlay()
                    ringingSeen = false
                    lastNumber = ""
                    lastDir = "unknown"
                }
            }
            updateNotif()
            }
        }
        return START_STICKY
    }

    // ---------- overlay ----------

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) return
        if (overlay != null) {
            refreshOverlayTexts()
            return
        }
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val v = LayoutInflater.from(this).inflate(R.layout.view_overlay, null)
        val tvNum = v.findViewById<TextView>(R.id.tvOverlayNumber)
        val tvSim = v.findViewById<TextView>(R.id.tvOverlaySim)
        val bRec = v.findViewById<Button>(R.id.btnOverlayRec)
        val bStop = v.findViewById<Button>(R.id.btnOverlayStop)
        val bHide = v.findViewById<Button>(R.id.btnOverlayHide)

        bRec.setOnClickListener { startRecordingInternal() }
        bStop.setOnClickListener { stopRecordingInternal() }
        bHide.setOnClickListener { hideOverlay() }

        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            flags,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.y = 120
        try {
            wm?.addView(v, params)
            overlay = v
            refreshOverlayTexts()
        } catch (e: Exception) {
            overlay = null
        }
    }

    private fun refreshOverlayTexts() {
        val v = overlay ?: return
        val num = if (lastNumber.isBlank()) "номер скрыт" else lastNumber
        v.findViewById<TextView>(R.id.tvOverlayNumber).text = "$lastDir: $num"
        v.findViewById<TextView>(R.id.tvOverlaySim).text = simLabel(lastSubId)
        val rec = v.findViewById<Button>(R.id.btnOverlayRec)
        val stop = v.findViewById<Button>(R.id.btnOverlayStop)
        rec.isEnabled = !isRecording
        stop.isEnabled = isRecording
        v.findViewById<TextView>(R.id.tvOverlayState).text =
            if (isRecording) "● Пишется: ${outFile?.name ?: ""}" else "Включи громкую — иначе собеседника будет тихо"
    }

    private fun hideOverlay() {
        try {
            if (overlay != null) wm?.removeView(overlay)
        } catch (e: Exception) { }
        overlay = null
        wm = null
    }

    // ---------- recording: M4A AAC mono 16kHz — для облачной LLM ----------

    private fun recordingsDir(): File {
        val d = File(getExternalFilesDir(null), "Recordings")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun simLabel(subId: Int): String {
        if (subId == -1) return "SIM?"
        return try {
            val sm = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val list = sm.activeSubscriptionInfoList ?: return "SIM? (sub $subId)"
            val idx = list.indexOfFirst { it.subscriptionId == subId }
            if (idx == -1) "SIM? (sub $subId)" else "SIM${idx + 1}"
        } catch (e: SecurityException) {
            "SIM?"
        } catch (e: Exception) {
            "SIM?"
        }
    }

    private fun startRecordingInternal(manual: Boolean = false) {
        if (isRecording) return
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = if (manual) "manual_${ts}.m4a"
        else {
            val safeNum = lastNumber.replace(Regex("[^0-9+]"), "").take(16).ifBlank { "nonum" }
            val sim = simLabel(lastSubId).replace("?", "x").replace(" ", "")
            "${ts}_${sim}_${lastDir}_${safeNum}.m4a"
        }
        val f = File(recordingsDir(), name)
        try {
            // Порядок источников: VOICE_COMMUNICATION идёт другим аудиопутём и на части
            // прошивок Samsung захватывает голос собеседника при громкой связи;
            // VOICE_RECOGNITION/MIC — обычный микрофон (на Android 10+ в звонках
            // система может отдавать тишину — тогда попробуется следующий источник).
            val sources = intArrayOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
            var mr: MediaRecorder? = null
            for (src in sources) {
                val candidate: MediaRecorder =
                    if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
                try {
                    candidate.setAudioSource(src)
                    candidate.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    candidate.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    candidate.setAudioSamplingRate(16000)
                    candidate.setAudioChannels(1)
                    candidate.setAudioEncodingBitRate(48000)
                    candidate.setOutputFile(f.absolutePath)
                    candidate.prepare()
                    candidate.start()
                    mr = candidate
                    break
                } catch (e: Exception) {
                    try { candidate.release() } catch (_: Exception) { }
                }
            }
            if (mr == null) throw Exception("no working audio source")
            recorder = mr
            outFile = f
            isRecording = true
            recStartMs = System.currentTimeMillis()
            maxAmp = 0
            ampRunnable = object : android.os.Runnable {
                override fun run() {
                    try {
                        val a = recorder?.maxAmplitude ?: 0
                        if (a > maxAmp) maxAmp = a
                        ampHandler.postDelayed(this, 500)
                    } catch (_: Exception) { }
                }
            }
            ampHandler.postDelayed(ampRunnable!!, 500)
        } catch (e: Exception) {
            try { f.delete() } catch (_: Exception) { }
            isRecording = false
            outFile = null
        }
        refreshOverlayTexts()
        updateNotif()
    }

    private fun stopRecordingInternal() {
        if (!isRecording) return
        ampRunnable?.let { ampHandler.removeCallbacks(it) }
        ampRunnable = null
        var stopped = false
        try {
            recorder?.apply { stop(); reset(); release() }
            stopped = true
        } catch (e: Exception) {
            try { outFile?.delete() } catch (_: Exception) { }
        }
        recorder = null
        isRecording = false
        // Файл полноразмерный, но звука нет — прошивка глушит микрофон в звонках.
        if (stopped && maxAmp < 400) {
            outFile?.let { f ->
                val nf = File(f.parentFile, "SILENT_${f.name}")
                if (f.renameTo(nf)) outFile = nf
            }
        }
        refreshOverlayTexts()
        updateNotif()
    }

    // ---------- подхват номера из CallLog (Android 13 часто не даёт номер в PHONE_STATE) ----------

    private fun resolveNumberIfNeeded() {
        if (lastNumber.isNotBlank()) return
        val num = resolveFromCallLog(recStartMs)
        if (num.isBlank()) return
        lastNumber = num
        val f = outFile ?: return
        val safe = num.replace(Regex("[^0-9+]"), "").take(16).ifBlank { "nonum" }
        val newName = f.name.replace(Regex("_nonum\\.m4a$"), "_$safe.m4a")
        if (newName != f.name) {
            val nf = File(f.parentFile, newName)
            if (f.renameTo(nf)) outFile = nf
        }
    }

    private fun resolveFromCallLog(sinceMs: Long): String {
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED
        ) return ""
        return try {
            val uri: Uri = CallLog.Calls.CONTENT_URI
            val sel = "${CallLog.Calls.DATE} >= ?"
            val args = arrayOf((sinceMs - 8000).toString())
            val sort = "${CallLog.Calls.DATE} DESC"
            contentResolver.query(
                uri,
                arrayOf(CallLog.Calls.NUMBER),
                sel, args, sort
            )?.use { c ->
                if (c.moveToFirst()) (c.getString(0) ?: "").trim() else ""
            } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    // ---------- notifications ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel("monitor", "Мониторинг звонков", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    private fun buildMonitorNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, "monitor")
            .setContentTitle("CallRecorder: ручной режим")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotif() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val t = if (isRecording) "● Пишется ${outFile?.name ?: ""}" else "Готов. Ждёт звонка обеих SIM."
        nm.notify(1, buildMonitorNotification(t))
    }
}
