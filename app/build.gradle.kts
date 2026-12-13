plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.voicecmd.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.voicecmd.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs.useLegacyPackaging = true }
}
dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
}package com.voicecmd.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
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
    private val nouns = listOf("фонар", "фанар", "фонер", "фанер")
    private val offWords = listOf("выключ", "отключ", "погас", "потуш", "убери", "выруб")
    private val onWords = listOf("включ", "зажг", "засвет", "запал", "освети")

    fun parse(raw: String): Boolean? {
        val t = raw.lowercase(Locale.ROOT).replace('ё', 'е')
        if (nouns.none { t.contains(it) }) return null
        if (offWords.any { t.contains(it) }) return false
        if (onWords.any { t.contains(it) }) return true
        return null
    }
}

object CallCmd {
    private val no = listOf(
        "не бери", "не отвечай", "не надо", "сбрось", "сбросить",
        "отклони", "отклонить", "отбой", "отмена"
    )
    private val yes = listOf(
        "возьми", "возьмите", "ответь", "ответить", "прими",
        "принять", "бери", "отвечай"
    )

    fun parse(raw: String): Boolean? {
        val t = raw.lowercase(Locale.ROOT).replace('ё', 'е')
        if (no.any { t.contains(it) }) return false
        if (yes.any { t.contains(it) }) return true
        return null
    }
}

object CallBus {
    @Volatile
    var listener: ((String?) -> Unit)? = null

    @Volatile
    var endListener: (() -> Unit)? = null

    fun ring(name: String?) {
        listener?.invoke(name)
    }

    fun end() {
        endListener?.invoke()
    }
}

class CallReceiver : BroadcastReceiver() {
    companion object {
        @Volatile
        var announced = false

        @Volatile
        var seq = 0
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = i.getStringExtra(TelephonyManager.EXTRA_STATE)
        if (state == TelephonyManager.EXTRA_STATE_RINGING) {
            val number = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            if (!number.isNullOrEmpty()) {
                if (!announced) {
                    announced = true
                    CallBus.ring(lookup(c, number))
                }
            } else {
                val id = ++seq
                Handler(Looper.getMainLooper()).postDelayed({
                    if (id == seq && !announced) {
                        announced = true
                        CallBus.ring(null)
                    }
                }, 1500)
            }
        } else {
            announced = false
            seq++
            CallBus.end()
        }
    }

    private fun lookup(c: Context, number: String): String? {
        try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(number)
            )
            c.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cur ->
                if (cur.moveToFirst()) return cur.getString(0)
            }
        } catch (e: Exception) {
        }
        return null
    }
}

class ListenService : Service() {
    private var thread: Thread? = null

    @Volatile
    private var running = false
    private var wl: PowerManager.WakeLock? = null
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsReady = false

    @Volatile
    private var muteUntil = 0L

    @Volatile
    private var callUntil = 0L

    @Volatile
    private var ringPending = false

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
                .setContentText("включи фонарик / выключи фонарик")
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
        initTts()
        CallBus.listener = { name -> onRing(name) }
        CallBus.endListener = {
            callUntil = 0L
            ringPending = false
            muteUntil = 0L
        }
        if (thread == null) {
            running = true
            thread = Thread { work() }
            thread?.start()
        }
        return START_STICKY
    }

    private fun initTts() {
        if (tts != null) return
        tts = TextToSpeech(applicationContext) { st ->
            val t = tts
            if (st == TextToSpeech.SUCCESS && t != null) {
                val r = t.setLanguage(Locale("ru", "RU"))
                ttsReady = r >= TextToSpeech.LANG_AVAILABLE
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}

                    override fun onDone(utteranceId: String?) {
                        muteUntil = System.currentTimeMillis() + 600
                    }

                    override fun onError(utteranceId: String?) {
                        muteUntil = System.currentTimeMillis()
                    }
                })
                if (!ttsReady) Lg.add(this@ListenService, "Ruscha ovoz yo'q")
            } else {
                Lg.add(this@ListenService, "Ovoz (TTS) ishga tushmadi")
            }
        }
    }

    private fun onRing(name: String?) {
        val phrase = if (name == null) {
            "Звонок с неизвестного номера. Взять или сбросить?"
        } else {
            "Звонит $name. Взять или сбросить?"
        }
        Lg.add(this, "Qo'ng'iroq: " + (name ?: "noma'lum"))
        if (ttsReady) {
            muteUntil = System.currentTimeMillis() + 15000
            ringPending = true
            tts?.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "ring")
        } else {
            muteUntil = 0L
            ringPending = true
        }
    }

    @SuppressLint("MissingPermission")
    private fun answer(accept: Boolean) {
        try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                Lg.add(this, "Qo'ng'iroq ruxsati yo'q (1-tugma)")
                return
            }
            val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            if (accept) {
                tm.acceptRingingCall()
                Lg.add(this, "BUYRUQ: qo'ng'iroq ko'tarildi")
            } else {
                if (Build.VERSION.SDK_INT >= 28) {
                    val ok = tm.endCall()
                    Lg.add(this, "BUYRUQ: qo'ng'iroq rad etildi ($ok)")
                } else {
                    Lg.add(this, "Rad etish Android 9 dan boshlab ishlaydi")
                }
            }
        } catch (e: Throwable) {
            Lg.add(this, "Qo'ng'iroq xatosi: $e")
        }
    }

    private fun makeCallRec(m: Model): Recognizer? {
        return try {
            val words = JSONArray(
                listOf(
                    "возьми", "ответь", "прими", "бери", "отвечай",
                    "не бери", "не отвечай", "сбрось", "отклони", "отбой", "[unk]"
                )
            )
            Recognizer(m, 16000f, words.toString())
        } catch (e: Throwable) {
            Lg.add(this, "Grammatika xatosi: $e")
            try {
                Recognizer(m, 16000f)
            } catch (e2: Throwable) {
                null
            }
        }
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
        var model: Model? = null
        var mainRec: Recognizer? = null
        var callRec: Recognizer? = null
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "voicecmd:listen")
            wl?.acquire()

            val ru = loadModel("model-ru")
            if (ru == null) {
                Lg.add(this, "Ruscha model yuklanmadi")
                stopSelf()
                return
            }
            model = ru
            val mr = Recognizer(ru, 16000f)
            mainRec = mr
            val cr = makeCallRec(ru)
            callRec = cr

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
                val now = System.currentTimeMillis()
                if (now < muteUntil) continue
                val g = prefs.getInt("gain", 4)
                if (g > 1) {
                    for (i in 0 until n) {
                        val v = buf[i] * g
                        buf[i] = v.coerceIn(-32768, 32767).toShort()
                    }
                }

                if (ringPending) {
                    ringPending = false
                    cr?.reset()
                    callUntil = now + 45000
                    Lg.add(this, "Qo'ng'iroq buyrug'ini kutyapman")
                }
                if (now < callUntil) {
                    if (cr != null) {
                        val fin = cr.acceptWaveForm(buf, n)
                        val text = try {
                            if (fin) {
                                JSONObject(cr.result).optString("text")
                            } else {
                                JSONObject(cr.partialResult).optString("partial")
                            }
                        } catch (e: Exception) {
                            ""
                        }
                        if (text.isNotEmpty()) {
                            if (fin) Lg.add(this, "[qo'ng'iroq] $text")
                            val d = CallCmd.parse(text)
                            if (d != null) {
                                callUntil = 0L
                                answer(d)
                                cr.reset()
                            }
                        }
                    }
                    continue
                }

                val fin = mr.acceptWaveForm(buf, n)
                val text = try {
                    if (fin) {
                        JSONObject(mr.result).optString("text")
                    } else {
                        JSONObject(mr.partialResult).optString("partial")
                    }
                } catch (e: Exception) {
                    ""
                }
                if (text.isEmpty()) continue
                if (fin) Lg.add(this, "[ru] $text")
                val cmd = Cmd.parse(text)
                if (cmd != null) {
                    val t2 = System.currentTimeMillis()
                    if (t2 - lastHit > 1500) {
                        lastHit = t2
                        val ok = Torch.set(this, cmd)
                        val what = if (cmd) "yoqildi" else "o'chirildi"
                        Lg.add(this, "BUYRUQ: fonar $what" + if (ok) "" else " (xato)")
                        mr.reset()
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
            try {
                mainRec?.close()
            } catch (e: Throwable) {
            }
            try {
                callRec?.close()
            } catch (e: Throwable) {
            }
            try {
                model?.close()
            } catch (e: Throwable) {
            }
            if (wl?.isHeld == true) wl?.release()
        }
    }

    override fun onDestroy() {
        running = false
        CallBus.listener = null
        CallBus.endListener = null
        thread?.interrupt()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Throwable) {
        }
        Lg.add(this, "Xizmat to'xtadi")
        super.onDestroy()
    }
}

class MainActivity : AppCompatActivity() {
    private lateinit var info: TextView
    private lateinit var permText: TextView
    private val h = Handler(Looper.getMainLooper())
    private var torchOn = false

    private val perms = arrayOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.ANSWER_PHONE_CALLS
    )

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

        val hint = TextView(this)
        hint.text = "Buyruqlar:\nвключи фонарик / выключи фонарик\nQo'ng'iroqda: возьми / сбрось"
        root.addView(hint)

        fun btn(t: String, a: () -> Unit) {
            val b = Button(this)
            b.text = t
            b.setOnClickListener { a() }
            root.addView(b)
        }
        btn("1. Ruxsat berish") {
            ActivityCompat.requestPermissions(this, perms, 1)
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

        permText = TextView(this)
        root.addView(permText)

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
        val ok = perms.count {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        permText.text = "Ruxsatlar: $ok / ${perms.size}"
        val f = Lg.file(this)
        info.text = if (f.exists()) f.readText().takeLast(2500) else "Log bo'sh"
    }
}
package com.voicecmd.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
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
    private val nouns = listOf("фонар", "фанар", "фонер", "фанер")
    private val offWords = listOf("выключ", "отключ", "погас", "потуш", "убери", "выруб")
    private val onWords = listOf("включ", "зажг", "засвет", "запал", "освети")

    fun parse(raw: String): Boolean? {
        val t = raw.lowercase(Locale.ROOT).replace('ё', 'е')
        if (nouns.none { t.contains(it) }) return null
        if (offWords.any { t.contains(it) }) return false
        if (onWords.any { t.contains(it) }) return true
        return null
    }
}

object CallCmd {
    private val no = listOf(
        "не бери", "не отвечай", "не надо", "сбрось", "сбросить",
        "отклони", "отклонить", "отбой", "отмена"
    )
    private val yes = listOf(
        "возьми", "возьмите", "ответь", "ответить", "прими",
        "принять", "бери", "отвечай"
    )

    fun parse(raw: String): Boolean? {
        val t = raw.lowercase(Locale.ROOT).replace('ё', 'е')
        if (no.any { t.contains(it) }) return false
        if (yes.any { t.contains(it) }) return true
        return null
    }
}

object CallBus {
    @Volatile
    var listener: ((String?) -> Unit)? = null

    @Volatile
    var endListener: (() -> Unit)? = null

    fun ring(name: String?) {
        listener?.invoke(name)
    }

    fun end() {
        endListener?.invoke()
    }
}

class CallReceiver : BroadcastReceiver() {
    companion object {
        @Volatile
        var announced = false

        @Volatile
        var seq = 0
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = i.getStringExtra(TelephonyManager.EXTRA_STATE)
        if (state == TelephonyManager.EXTRA_STATE_RINGING) {
            val number = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            if (!number.isNullOrEmpty()) {
                if (!announced) {
                    announced = true
                    CallBus.ring(lookup(c, number))
                }
            } else {
                val id = ++seq
                Handler(Looper.getMainLooper()).postDelayed({
                    if (id == seq && !announced) {
                        announced = true
                        CallBus.ring(null)
                    }
                }, 1500)
            }
        } else {
            announced = false
            seq++
            CallBus.end()
        }
    }

    private fun lookup(c: Context, number: String): String? {
        try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(number)
            )
            c.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cur ->
                if (cur.moveToFirst()) return cur.getString(0)
            }
        } catch (e: Exception) {
        }
        return null
    }
}

class ListenService : Service() {
    private var thread: Thread? = null

    @Volatile
    private var running = false
    private var wl: PowerManager.WakeLock? = null
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsReady = false

    @Volatile
    private var muteUntil = 0L

    @Volatile
    private var callUntil = 0L

    @Volatile
    private var ringPending = false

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
                .setContentText("включи фонарик / выключи фонарик")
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
        initTts()
        CallBus.listener = { name -> onRing(name) }
        CallBus.endListener = {
            callUntil = 0L
            ringPending = false
            muteUntil = 0L
        }
        if (thread == null) {
            running = true
            thread = Thread { work() }
            thread?.start()
        }
        return START_STICKY
    }

    private fun initTts() {
        if (tts != null) return
        tts = TextToSpeech(applicationContext) { st ->
            val t = tts
            if (st == TextToSpeech.SUCCESS && t != null) {
                val r = t.setLanguage(Locale("ru", "RU"))
                ttsReady = r >= TextToSpeech.LANG_AVAILABLE
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}

                    override fun onDone(utteranceId: String?) {
                        muteUntil = System.currentTimeMillis() + 600
                    }

                    override fun onError(utteranceId: String?) {
                        muteUntil = System.currentTimeMillis()
                    }
                })
                if (!ttsReady) Lg.add(this@ListenService, "Ruscha ovoz yo'q")
            } else {
                Lg.add(this@ListenService, "Ovoz (TTS) ishga tushmadi")
            }
        }
    }

    private fun onRing(name: String?) {
        val phrase = if (name == null) {
            "Звонок с неизвестного номера. Взять или сбросить?"
        } else {
            "Звонит $name. Взять или сбросить?"
        }
        Lg.add(this, "Qo'ng'iroq: " + (name ?: "noma'lum"))
        if (ttsReady) {
            muteUntil = System.currentTimeMillis() + 15000
            ringPending = true
            tts?.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "ring")
        } else {
            muteUntil = 0L
            ringPending = true
        }
    }

    @SuppressLint("MissingPermission")
    private fun answer(accept: Boolean) {
        try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                Lg.add(this, "Qo'ng'iroq ruxsati yo'q (1-tugma)")
                return
            }
            val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            if (accept) {
                tm.acceptRingingCall()
                Lg.add(this, "BUYRUQ: qo'ng'iroq ko'tarildi")
            } else {
                if (Build.VERSION.SDK_INT >= 28) {
                    val ok = tm.endCall()
                    Lg.add(this, "BUYRUQ: qo'ng'iroq rad etildi ($ok)")
                } else {
                    Lg.add(this, "Rad etish Android 9 dan boshlab ishlaydi")
                }
            }
        } catch (e: Throwable) {
            Lg.add(this, "Qo'ng'iroq xatosi: $e")
        }
    }

    private fun makeCallRec(m: Model): Recognizer? {
        return try {
            val words = JSONArray(
                listOf(
                    "возьми", "ответь", "прими", "бери", "отвечай",
                    "не бери", "не отвечай", "сбрось", "отклони", "отбой", "[unk]"
                )
            )
            Recognizer(m, 16000f, words.toString())
        } catch (e: Throwable) {
            Lg.add(this, "Grammatika xatosi: $e")
            try {
                Recognizer(m, 16000f)
            } catch (e2: Throwable) {
                null
            }
        }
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
        var model: Model? = null
        var mainRec: Recognizer? = null
        var callRec: Recognizer? = null
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "voicecmd:listen")
            wl?.acquire()

            val ru = loadModel("model-ru")
            if (ru == null) {
                Lg.add(this, "Ruscha model yuklanmadi")
                stopSelf()
                return
            }
            model = ru
            val mr = Recognizer(ru, 16000f)
            mainRec = mr
            val cr = makeCallRec(ru)
            callRec = cr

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
                val now = System.currentTimeMillis()
                if (now < muteUntil) continue
                val g = prefs.getInt("gain", 4)
                if (g > 1) {
                    for (i in 0 until n) {
                        val v = buf[i] * g
                        buf[i] = v.coerceIn(-32768, 32767).toShort()
                    }
                }

                if (ringPending) {
                    ringPending = false
                    cr?.reset()
                    callUntil = now + 45000
                    Lg.add(this, "Qo'ng'iroq buyrug'ini kutyapman")
                }
                if (now < callUntil) {
                    if (cr != null) {
                        val fin = cr.acceptWaveForm(buf, n)
                        val text = try {
                            if (fin) {
                                JSONObject(cr.result).optString("text")
                            } else {
                                JSONObject(cr.partialResult).optString("partial")
                            }
                        } catch (e: Exception) {
                            ""
                        }
                        if (text.isNotEmpty()) {
                            if (fin) Lg.add(this, "[qo'ng'iroq] $text")
                            val d = CallCmd.parse(text)
                            if (d != null) {
                                callUntil = 0L
                                answer(d)
                                cr.reset()
                            }
                        }
                    }
                    continue
                }

                val fin = mr.acceptWaveForm(buf, n)
                val text = try {
                    if (fin) {
                        JSONObject(mr.result).optString("text")
                    } else {
                        JSONObject(mr.partialResult).optString("partial")
                    }
                } catch (e: Exception) {
                    ""
                }
                if (text.isEmpty()) continue
                if (fin) Lg.add(this, "[ru] $text")
                val cmd = Cmd.parse(text)
                if (cmd != null) {
                    val t2 = System.currentTimeMillis()
                    if (t2 - lastHit > 1500) {
                        lastHit = t2
                        val ok = Torch.set(this, cmd)
                        val what = if (cmd) "yoqildi" else "o'chirildi"
                        Lg.add(this, "BUYRUQ: fonar $what" + if (ok) "" else " (xato)")
                        mr.reset()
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
            try {
                mainRec?.close()
            } catch (e: Throwable) {
            }
            try {
                callRec?.close()
            } catch (e: Throwable) {
            }
            try {
                model?.close()
            } catch (e: Throwable) {
            }
            if (wl?.isHeld == true) wl?.release()
        }
    }

    override fun onDestroy() {
        running = false
        CallBus.listener = null
        CallBus.endListener = null
        thread?.interrupt()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Throwable) {
        }
        Lg.add(this, "Xizmat to'xtadi")
        super.onDestroy()
    }
}

class MainActivity : AppCompatActivity() {
    private lateinit var info: TextView
    private lateinit var permText: TextView
    private val h = Handler(Looper.getMainLooper())
    private var torchOn = false

    private val perms = arrayOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.ANSWER_PHONE_CALLS
    )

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

        val hint = TextView(this)
        hint.text = "Buyruqlar:\nвключи фонарик / выключи фонарик\nQo'ng'iroqda: возьми / сбрось"
        root.addView(hint)

        fun btn(t: String, a: () -> Unit) {
            val b = Button(this)
            b.text = t
            b.setOnClickListener { a() }
            root.addView(b)
        }
        btn("1. Ruxsat berish") {
            ActivityCompat.requestPermissions(this, perms, 1)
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

        permText = TextView(this)
        root.addView(permText)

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
        val ok = perms.count {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        permText.text = "Ruxsatlar: $ok / ${perms.size}"
        val f = Lg.file(this)
        info.text = if (f.exists()) f.readText().takeLast(2500) else "Log bo'sh"
    }
}<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-permission android:name="android.permission.RECORD_AUDIO"/>
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE"/>
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS"/>
    <uses-permission android:name="android.permission.WAKE_LOCK"/>
    <uses-permission android:name="android.permission.READ_PHONE_STATE"/>
    <uses-permission android:name="android.permission.READ_CALL_LOG"/>
    <uses-permission android:name="android.permission.READ_CONTACTS"/>
    <uses-permission android:name="android.permission.ANSWER_PHONE_CALLS"/>
    <application
        android:label="VoiceCmd"
        android:theme="@style/Theme.AppCompat.Light.DarkActionBar">
        <activity android:name=".MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>
        <service
            android:name=".ListenService"
            android:exported="false"
            android:foregroundServiceType="microphone"/>
        <receiver android:name=".CallReceiver" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.PHONE_STATE"/>
            </intent-filter>
        </receiver>
    </application>
</manifest>name: Build APK
on:
  push:
    branches: [main]
  workflow_dispatch:
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: 17
      - uses: gradle/actions/setup-gradle@v4
        with:
          gradle-version: 8.9
      - name: Download voice model
        run: |
          mkdir -p app/src/main/assets tmp
          curl -L -o ru.zip https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip
          unzip -q ru.zip -d tmp
          mv tmp/vosk-model-small-ru-0.22 app/src/main/assets/model-ru
      - run: gradle assembleDebug
      - uses: actions/upload-artifact@v4
        with:
          name: voicecmd-apk
          path: app/build/outputs/apk/debug/app-debug.apk
