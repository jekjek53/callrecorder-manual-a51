package com.example.callrecorder

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var rv: RecyclerView
    private var player: MediaPlayer? = null
    private var testRecorder: MediaRecorder? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { updateStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        rv = findViewById(R.id.rvRecordings)
        rv.layoutManager = LinearLayoutManager(this)

        findViewById<Button>(R.id.btnPerms).setOnClickListener { askPerms() }
        findViewById<Button>(R.id.btnOverlay).setOnClickListener { askOverlay() }
        findViewById<Button>(R.id.btnBattery).setOnClickListener { askBattery() }
        findViewById<Button>(R.id.btnStart).setOnClickListener {
            ContextCompat.startForegroundService(this, Intent(this, CallMonitorService::class.java))
            updateStatus()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, CallMonitorService::class.java))
            updateStatus()
        }
        findViewById<Button>(R.id.btnMicTest).setOnClickListener { micTest() }
        findViewById<Button>(R.id.btnManual).setOnClickListener {
            val i = Intent(this, CallMonitorService::class.java).apply {
                action = if (CallMonitorService.isRecording) CallMonitorService.ACTION_STOP_MANUAL
                         else CallMonitorService.ACTION_START_MANUAL
            }
            ContextCompat.startForegroundService(this, i)
        }
        askPerms()
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
        loadList()
    }

    override fun onDestroy() {
        player?.release()
        super.onDestroy()
    }

    private fun askPerms() {
        val list = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= 33) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
            list.add(Manifest.permission.READ_PHONE_NUMBERS)
        }
        val missing = list.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
        else updateStatus()
    }

    private fun askOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Разреши «Поверх других приложений»", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } else updateStatus()
    }

    private fun askBattery() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                Toast.makeText(this, "Вручную: Батарея → Никогда не спящие", Toast.LENGTH_LONG).show()
            }
        } else updateStatus()
    }

    private fun updateStatus() {
        val overlay = Settings.canDrawOverlays(this)
        val svcRunning = CallMonitorService.isRunning
        val rec = CallMonitorService.isRecording
        tvStatus.text = "Оверлей: ${if (overlay) "OK" else "НЕТ"}\nМониторинг: ${if (svcRunning) "включён" else "выключен"}\nСотовые звонки прошивка глушит (SILENT-файлы помечаются)\nЗапись вручную: ${if (rec) "● идёт" else "выключена"} — VoIP-звонки и заметки пишутся!"
        findViewById<Button>(R.id.btnManual).text =
            if (rec) "■ Остановить запись" else "● Записать вручную"
    }

    private fun recordingsDir(): File {
        val d = File(getExternalFilesDir(null), "Recordings")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun loadList() {
        val files = recordingsDir().listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
        rv.adapter = RecAdapter(files,
            onPlay = { f -> playFile(f) },
            onShare = { f -> shareFile(f) },
            onDelete = { f -> f.delete(); loadList() })
    }

    private fun playFile(f: File) {
        try {
            player?.release()
            player = MediaPlayer().apply {
                setDataSource(f.absolutePath)
                prepare()
                start()
            }
            Toast.makeText(this, "Играет: ${f.name}", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun micTest() {
        if (testRecorder != null) return
        val f = File(recordingsDir(), "mic_test_${System.currentTimeMillis()}.m4a")
        try {
            val mr: MediaRecorder =
                if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            mr.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioSamplingRate(16000)
            mr.setAudioChannels(1)
            mr.setAudioEncodingBitRate(48000)
            mr.setOutputFile(f.absolutePath)
            mr.prepare()
            mr.start()
            testRecorder = mr
            Toast.makeText(this, "Пишу 5 секунд — скажи что-нибудь!", Toast.LENGTH_LONG).show()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try { testRecorder?.stop(); testRecorder?.release() } catch (_: Exception) { }
                testRecorder = null
                loadList()
                playFile(f)
            }, 5000)
        } catch (e: Exception) {
            try { f.delete() } catch (_: Exception) { }
            testRecorder = null
            Toast.makeText(this, "Ошибка записи: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareFile(f: File) {
        val uri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "audio/m4a"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(i, "Поделиться записью"))
    }

    class RecAdapter(
        private val files: List<File>,
        private val onPlay: (File) -> Unit,
        private val onShare: (File) -> Unit,
        private val onDelete: (File) -> Unit
    ) : RecyclerView.Adapter<RecAdapter.H>() {
        class H(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.tvName)
            val bPlay: Button = v.findViewById(R.id.bPlay)
            val bShare: Button = v.findViewById(R.id.bShare)
            val bDel: Button = v.findViewById(R.id.bDel)
        }
        override fun onCreateViewHolder(p: ViewGroup, t: Int): H {
            val v = LayoutInflater.from(p.context).inflate(R.layout.item_recording, p, false)
            return H(v)
        }
        override fun getItemCount() = files.size
        override fun onBindViewHolder(h: H, pos: Int) {
            val f = files[pos]
            val mb = String.format("%.1f", f.length() / 1024.0 / 1024.0)
            h.name.text = "${f.name}\n${mb} МБ"
            h.bPlay.setOnClickListener { onPlay(f) }
            h.bShare.setOnClickListener { onShare(f) }
            h.bDel.setOnClickListener { onDelete(f) }
        }
    }
}
