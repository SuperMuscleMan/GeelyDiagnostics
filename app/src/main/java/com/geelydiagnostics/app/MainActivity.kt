package com.geelydiagnostics.app

import android.app.*
import android.content.*
import android.os.*
import android.provider.MediaStore
import android.widget.*
import androidx.activity.ComponentActivity
import com.geelydiagnostics.app.vehicle.mapping.VehicleProfile
import com.geelydiagnostics.app.vehicle.property.CarPropertySnapshot
import com.geelydiagnostics.app.vehicle.property.VehicleDataSection
import com.geelydiagnostics.app.vehicle.repository.UnifiedVehicleRepository
import com.geelydiagnostics.app.vehicle.vhal.VhalGatewayBackend
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal object ProbeSignals {
    private val vendor = setOf(0x21401DA3, 0x21601DC8, 0x21403196, 0x21401CEF,
        0x21401254, 0x21401B70, 0x21401B72, 0x21401BAA, 0x21401BAD,
        0x21401BB3, 0x21401BED, 0x21401D34, 0x21401D35, 0x21603157)
    private val standard = setOf(0x11600305, 0x11400401, 0x11400400, 0x11600207,
        0x11600301, 0x11600307, 0x1160030C)
    private val ecarx = setOf(0x100100, 0x100900, 0x200200, 0x100A00, 0x100600,
        0x100800, 0x101800, 0x101900, 0x101A00, 0x100F00, 0x201600,
        0x201700, 0x200100, 0x101F00, 0x102000, 0x102100, 0x102200)
    fun vhal(id: Int) = id in vendor || id in standard || id in 0x21401DA0..0x21401DBF
    fun accepts(s: CarPropertySnapshot): Boolean =
        s.section == VehicleDataSection.PARAMETER && when(s.source.name) {
            "ECARX" -> s.sourceSignalId in ecarx
            "VHAL" -> vhal(s.sourceSignalId)
            else -> false
        }
}

internal class ProbeRecorder(private val context: Context, private val finished: (String) -> Unit,
    private val requestStop: () -> Unit) {
    private val queue = ArrayBlockingQueue<String>(8192)
    private val lost = AtomicLong()
    private val sequence = AtomicLong()
    @Volatile private var stopping = false
    @Volatile private var failed = false
    private val session = UUID.randomUUID().toString()
    private val file = File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
        ?: context.filesDir, "L6PowerProbe-" + System.currentTimeMillis() + ".jsonl")
    private val writer = Thread({ writeLoop() }, "L6ProbeWriter")
    init { writer.start() }
    @Synchronized fun record(s: CarPropertySnapshot) {
        if (stopping || !ProbeSignals.accepts(s)) return
        val raw = s.rawValue?.text
        val bits = if (s.valueKind == "float") raw?.toFloatOrNull()?.toRawBits() else null
        val row = JSONObject().apply {
            put("kind", "sample"); put("seq", sequence.incrementAndGet())
            put("wallMs", System.currentTimeMillis()); put("elapsedNs", SystemClock.elapsedRealtimeNanos())
            put("receivedAtMs", s.receivedAtMillis ?: JSONObject.NULL)
            put("sourceTimestampNs", s.sourceTimestampNanos ?: JSONObject.NULL)
            put("source", s.source.name); put("id", s.sourceSignalId)
            put("hex", "0x" + s.sourceSignalId.toUInt().toString(16))
            put("name", s.sourceSignalName); put("area", s.areaId)
            put("type", s.valueKind); put("raw", raw ?: JSONObject.NULL)
            put("float32Bits", bits ?: JSONObject.NULL)
            put("status", s.status.name); put("autoUpdates", s.autoUpdates)
            put("display", s.displayValue); put("error", s.error)
        }
        if (!queue.offer(row.toString())) lost.incrementAndGet()
        if (s.sourceSignalId in setOf(0x21401DA3, 0x100100, 0x200200, 0x100A00)) {
            PowerProbeService.latest[s.sourceSignalId] = s.status.name + " / " + (raw ?: "--")
        }
    }
    @Synchronized fun recordStatus(ecarx: String, vhal: String) {
        if (stopping) return
        val row = JSONObject().put("kind", "sourceStatus")
            .put("seq", sequence.incrementAndGet()).put("wallMs", System.currentTimeMillis())
            .put("elapsedNs", SystemClock.elapsedRealtimeNanos())
            .put("ecarx", ecarx).put("vhal", vhal)
        if (!queue.offer(row.toString())) lost.incrementAndGet()
    }
    @Synchronized fun finish() { stopping = true }
    private fun writeLoop() {
        var count = 0L
        var bytes = 0L
        try {
            file.parentFile?.mkdirs()
            file.bufferedWriter(Charsets.UTF_8).use { out ->
                fun line(s: String) {
                    out.write(s); out.newLine()
                    bytes += s.toByteArray(Charsets.UTF_8).size + 1
                }
                line(JSONObject().put("kind","header").put("schema",1).put("session",session)
                    .put("profile","FS12").put("backend","HIDL").put("readOnly",true)
                    .put("wallMs",System.currentTimeMillis()).toString())
                var lastFlush = SystemClock.elapsedRealtime()
                while (!stopping || queue.isNotEmpty()) {
                    val entry = queue.poll(250, TimeUnit.MILLISECONDS)
                    if (entry != null) {
                        if (bytes < 64L * 1024 * 1024) { line(entry); count++ }
                        else {
                            lost.incrementAndGet()
                            if (!failed) { failed = true; requestStop() }
                        }
                    }
                    if (SystemClock.elapsedRealtime() - lastFlush >= 1000) {
                        out.flush(); lastFlush = SystemClock.elapsedRealtime()
                        PowerProbeService.status = "记录中：$count 条，丢弃 ${lost.get()} 条"
                    }
                }
                line(JSONObject().put("kind","footer").put("written",count)
                    .put("dropped",lost.get()).put("wallMs",System.currentTimeMillis()).toString())
                out.flush()
            }
            val location = runCatching { publish() }.getOrElse { file.absolutePath }
            finished("已保存 $count 条；丢弃 ${lost.get()} 条\n$location")
        } catch (e: Exception) {
            synchronized(this) { stopping = true }
            requestStop()
            finished("写入失败：${e.message}\n可能保留部分文件：${file.absolutePath}")
        }
    }
    private fun publish(): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,file.name)
            put(MediaStore.MediaColumns.MIME_TYPE,"application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH,"Download/L6PowerProbe")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values))
        try {
            requireNotNull(resolver.openOutputStream(uri,"w")).use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
            check(resolver.update(uri,ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING,0)
            },null,null)>0)
        } catch (e: Exception) { resolver.delete(uri,null,null); throw e }
        return "Download/L6PowerProbe/" + file.name
    }
}

class PowerProbeService : Service() {
    companion object {
        @Volatile var status = "未开始"
        @Volatile var active = false
        @Volatile var sourceInfo = "ECARX / HIDL：未连接"
        val latest = java.util.concurrent.ConcurrentHashMap<Int,String>()
    }
    private var repository: UnifiedVehicleRepository? = null
    private var recorder: ProbeRecorder? = null
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { stopSelf() }
    private var lastSourceInfo = ""
    private val sourceRefresh = object : Runnable {
        override fun run() {
            val r = repository ?: return
            val state = r.state.value
            val e = state.ecarxParameterStatus.name + " / " + state.ecarxParameterDetail
            val v = state.vhalStatus.name + " / " + state.vhalDetail
            sourceInfo = "ECARX: " + e + "\nHIDL: " + v
            if (sourceInfo != lastSourceInfo) {
                lastSourceInfo = sourceInfo
                recorder?.recordStatus(e, v)
            }
            handler.postDelayed(this, 1000)
        }
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        if (active) { if (repository == null) stopSelf(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("probe","动力采集",NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this,1,Intent(this,PowerProbeService::class.java)
            .setAction("STOP"),PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this,2,Intent(this,MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        startForeground(1,Notification.Builder(this,"probe").setContentTitle("L6PowerProbe")
            .setContentText("只读采集中，最长30分钟").setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentIntent(open).addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel,"停止",stop).build())
            .setOngoing(true).build())
        active = true; latest.clear(); status = "连接 FS12 / HIDL..."
        sourceInfo = "正在连接"; lastSourceInfo = ""
        try {
            val sink = ProbeRecorder(applicationContext,
                { result -> handler.post { status = result; active = false } },
                { handler.post { stopSelf() } })
            recorder = sink
            repository = UnifiedVehicleRepository(applicationContext, sink::record, ProbeSignals::vhal)
            repository!!.start(VehicleProfile.FS12, VhalGatewayBackend.HIDL)
            handler.post(sourceRefresh)
            handler.postDelayed(timeout,30*60*1000L)
        } catch(e: Throwable) { status = "连接失败：${e.message}"; stopSelf() }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(sourceRefresh)
        runCatching { repository?.close() }
        repository = null
        recorder?.finish() ?: run { active = false }
        recorder = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

class MainActivity : ComponentActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var output: TextView
    private lateinit var start: Button
    private lateinit var stop: Button
    private val refresh = object : Runnable {
        override fun run() {
            output.text = PowerProbeService.status + "\n" + PowerProbeService.sourceInfo + "\n\n" +
                listOf(0x21401DA3 to "厂商 RPM raw", 0x100100 to "ECARX 车速 raw",
                    0x200200 to "ECARX PRND raw", 0x100A00 to "SOC raw").joinToString("\n") {
                    it.second + " : " + (PowerProbeService.latest[it.first] ?: "--")
                }
            start.isEnabled = !PowerProbeService.active
            stop.isEnabled = PowerProbeService.active
            handler.postDelayed(this,500)
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32,32,32,32) }
        body.addView(TextView(this).apply { text = "L6PowerProbe 0.1"; textSize = 30f })
        body.addView(TextView(this).apply { text = "银河 L6 · FS12 · HIDL 2.0 + ECARX\n只读研究版。停车后开始/停止；行驶时请勿操作。日志最多64 MiB、30分钟。"; textSize = 18f })
        start = Button(this).apply { text = "开始记录"; setOnClickListener {
            startForegroundService(Intent(this@MainActivity,PowerProbeService::class.java))
        } }
        stop = Button(this).apply { text = "停止并导出"; setOnClickListener {
            stopService(Intent(this@MainActivity,PowerProbeService::class.java))
        } }
        body.addView(start); body.addView(stop)
        output = TextView(this).apply { textSize = 20f }; body.addView(output)
        setContentView(ScrollView(this).apply { addView(body) })
    }
    override fun onStart() { super.onStart(); handler.post(refresh) }
    override fun onStop() { handler.removeCallbacks(refresh); super.onStop() }
}
