package com.voicecmd.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Lg {
    private var done = false
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun file(c: Context) = File(c.filesDir, "log.txt")

    @Synchronized
    fun add(c: Context, s: String) {
        try {
            val f = file(c)
            if (f.exists() && f.length() > 30000) {
                f.writeText(f.readText().takeLast(10000))
            }
            f.appendText(fmt.format(Date()) + " " + s + "\n")
        } catch (e: Exception) {
        }
    }

    fun install(c: Context) {
        if (done) return
        done = true
        val app = c.applicationContext
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            add(app, "XATO: " + e.stackTraceToString().take(1500))
            old?.uncaughtException(t, e)
        }
    }
}

object Torch {
    fun set(c: Context, on: Boolean): Boolean {
        return try {
            val cm = c.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                val ch = cm.getCameraCharacteristics(it)
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            if (id == null) {
                Lg.add(c, "Fonar topilmadi")
                false
            } else {
                cm.setTorchMode(id, on)
                true
            }
        } catch (e: Throwable) {
            Lg.add(c, "Fonar xatosi: $e")
            false
        }
    }
}

object Cmd {
    private val nouns = listOf("fanar", "fonar", "фанар", "фонар")
    private val offWords = listOf("ochir", "ўчир", "учир", "выключ", "отключ", "погас", "потуш")
    private val onWords = listOf("yoq", "ёқ", "ёк", "включ", "зажг", "засвет")

    fun parse(raw: String): Boolean? {
        val t = raw.lowercase(Locale.ROOT)
            .replace("'", "")
            .replace("ʻ", "")
            .replace("ʼ", "")
            .replace("’", "")
            .replace("‘", "")
            .replace("`", "")
        if (nouns.none { t.contains(it) }) return null
        if (offWords.any { t.contains(it) }) return false
        if (onWords.any { t.contains(it) }) return true
        return null
    }
}

class ListenService : Service() {
    private var thread: Thread? = null

    @Volatile
    private var running = false
    private var wl: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Lg.install(this)
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("vc", "VoiceCmd", NotificationManager.IMPORTANCE_LOW)
            )
            val n: Notification = NotificationCompat.Builder(this, "vc")
                .setContentTitle("VoiceCmd eshityapti")
                .setContentText("Fanarni yoq yoki fanarni o'chir deng")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(1, n)
            }
        } catch (e: Throwable) {
            Lg.add(this, "Xizmat xatosi: $e")
            stopSelf()
            return START_NOT_STICKY
        }
        if (thread == null) {
            running = true
            thread = Thread { work() }
            thread?.start()
        }
        return START_STICKY
    }

    private fun loadModel(name: String): Model? {
        return try {
            val dst = File(filesDir, name)
            val ok = File(filesDir, "$name.ok")
            if (!ok.exists()) {
                Lg.add(this, "$name yoyilmoqda...")
                dst.deleteRecursively()
                copyAsset(name, dst)
                ok.writeText("1")
            }
            val m = Model(dst.absolutePath)
            Lg.add(this, "$name yuklandi")
            m
        } catch (e: Throwable) {
            Lg.add(this, "$name xatosi: $e")
            null
        }
    }

    private fun copyAsset(src: String, dst: File) {
        val list = assets.list(src)
        if (list != null && list.isNotEmpty()) {
            dst.mkdirs()
            for (n in list) copyAsset("$src/$n", File(dst, n))
        } else {
            try {
                dst.parentFile?.mkdirs()
                assets.open(src).use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
            } catch (e: IOException) {
                dst.mkdirs()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun work() {
        var ar: AudioRecord? = null
        val recs = ArrayList<Pair<String, Recognizer>>()
        val models = ArrayList<Model>()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "voicecmd:listen")
            wl?.acquire()

            val uz = loadModel("model-uz")
            val ru = loadModel("model-ru")
            if (uz != null) {
                models.add(uz)
                recs.add("uz" to Recognizer(uz, 16000f))
            }
            if (ru != null) {
                models.add(ru)
                recs.add("ru" to Recognizer(ru, 16000f))
            }
            if (recs.isEmpty()) {
                Lg.add(this, "Hech bir model yuklanmadi")
                stopSelf()
                return
            }

            val min = AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min * 2, 16000)
            )
            ar = rec
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                Lg.add(this, "Mikrofon ochilmadi (ruxsat bormi?)")
                stopSelf()
                return
            }
            rec.startRecording()
            Lg.add(this, "Eshityapman")

            val prefs = getSharedPreferences("vc", MODE_PRIVATE)
            val buf = ShortArray(2000)
            var lastHit = 0L
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) {
                    Thread.sleep(50)
                    continue
                }
                val g = prefs.getInt("gain", 4)
                if (g > 1) {
                    for (i in 0 until n) {
                        val v = buf[i] * g
                        buf[i] = v.coerceIn(-32768, 32767).toShort()
                    }
                }
                for ((lang, r) in recs) {
                    val fin = r.acceptWaveForm(buf, n)
                    val text = try {
                        if (fin) {
                            JSONObject(r.result).optString("text")
                        } else {
                            JSONObject(r.partialResult).optString("partial")
                        }
                    } catch (e: Exception) {
                        ""
                    }
                    if (text.isEmpty()) continue
                    if (fin) Lg.add(this, "[$lang] $text")
                    val cmd = Cmd.parse(text)
                    if (cmd != null) {
                        val now = System.currentTimeMillis()
                        if (now - lastHit > 1500) {
                            lastHit = now
                            val ok = Torch.set(this, cmd)
                            val what = if (cmd) "yoqildi" else "o'chirildi"
                            Lg.add(this, "BUYRUQ [$lang]: fonar $what" + if (ok) "" else " (xato)")
                            for ((_, rr) in recs) rr.reset()
                            break
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            Lg.add(this, "Ishlash xatosi: $e")
        } finally {
            try {
                ar?.stop()
            } catch (e: Throwable) {
            }
            ar?.release()
            for ((_, r) in recs) {
                try {
                    r.close()
                } catch (e: Throwable) {
                }
            }
            for (m in models) {
                try {
                    m.close()
                } catch (e: Throwable) {
                }
            }
            if (wl?.isHeld == true) wl?.release()
        }
    }

    override fun onDestroy() {
        running = false
        thread?.interrupt()
        Lg.add(this, "Xizmat to'xtadi")
        super.onDestroy()
    }
}

class MainActivity : AppCompatActivity() {
    private lateinit var info: TextView
    private val h = Handler(Looper.getMainLooper())
    private var torchOn = false
    private val tick = object : Runnable {
        override fun run() {
            showLog()
            h.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lg.install(this)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(48, 64, 48, 32)

        fun btn(t: String, a: () -> Unit) {
            val b = Button(this)
            b.text = t
            b.setOnClickListener { a() }
            root.addView(b)
        }
        btn("1. Ruxsat berish") {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS),
                1
            )
        }
        btn("2. Batareya sozlamasi") {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Throwable) {
                Lg.add(this, "Sozlama ochilmadi: $e")
            }
        }
        btn("3. Boshlash") {
            try {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    Lg.add(this, "Avval ruxsat bering (1-tugma)")
                } else {
                    ContextCompat.startForegroundService(this, Intent(this, ListenService::class.java))
                }
            } catch (e: Throwable) {
                Lg.add(this, "Boshlash xatosi: $e")
            }
        }
        btn("4. To'xtatish") {
            stopService(Intent(this, ListenService::class.java))
        }
        btn("5. Fonarni sinash") {
            torchOn = !torchOn
            Torch.set(this, torchOn)
        }

        val prefs = getSharedPreferences("vc", MODE_PRIVATE)
        val gainText = TextView(this)
        val start = prefs.getInt("gain", 4)
        gainText.text = "Mikrofon kuchaytirish: x$start"
        root.addView(gainText)
        val sb = SeekBar(this)
        sb.max = 9
        sb.progress = start - 1
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                prefs.edit().putInt("gain", p + 1).apply()
                gainText.text = "Mikrofon kuchaytirish: x" + (p + 1)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(sb)

        btn("Logni tozalash") {
            Lg.file(this).delete()
            showLog()
        }
        info = TextView(this)
        root.addView(info)
        val sv = ScrollView(this)
        sv.addView(root)
        setContentView(sv)
    }

    override fun onResume() {
        super.onResume()
        h.post(tick)
    }

    override fun onPause() {
        h.removeCallbacks(tick)
        super.onPause()
    }

    private fun showLog() {
        val f = Lg.file(this)
        info.text = if (f.exists()) f.readText().takeLast(2500) else "Log bo'sh"
    }
}
