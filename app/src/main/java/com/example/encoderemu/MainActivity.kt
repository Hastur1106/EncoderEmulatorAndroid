package com.example.encoderemu

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.*
import kotlin.math.roundToInt
import kotlin.random.Random

private const val UDP_PORT = 4210
private const val HTTP_PORT = 8080
private val DISCOVER_TOKEN = "DISCOVER_ENCODER".toByteArray()
private const val PREF = "emu_prefs"
private val uiTick = mutableStateOf(0)

data class LedState(var r:Int=0, var g:Int=128, var b:Int=255, var brightness:Int=255)
data class AppState(
    var id:String = "ANDROID-${Random.nextInt(1000,9999)}",
    var ip:String = "0.0.0.0",
    var lever:Int = 50,
    var calibrated:Boolean = true,
    var calibMin:Int = 0,
    var calibMax:Int = 100,
    var led:LedState = LedState()
)

// ---- Tiny HTTP Server (GET only) ----
class TinyHttpServer(private val state: AppState, private val ctx: Context, private val onChanged:()->Unit) {
    private var job: Job? = null

    fun start() {
        job = CoroutineScope(Dispatchers.IO).launch {
            val server = ServerSocket(HTTP_PORT)
            try {
                while (isActive) {
                    val s = server.accept()
                    launch {
                        s.use { handleClient(it) }
                    }
                }
            } finally { try { server.close() } catch (_:Throwable) {} }
        }
    }

    fun stop() { job?.cancel() }

    private fun handleClient(sock: Socket) {
        sock.soTimeout = 2500
        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
        val writer = PrintWriter(sock.getOutputStream())
        val reqLine = reader.readLine() ?: return
        // Drain headers
        var line: String?
        do { line = reader.readLine() } while (line != null && line.isNotEmpty())

        val parts = reqLine.split(" ")
        if (parts.size < 2) { write400(writer); return }
        val uri = try { URI("http://x${parts[1]}") } catch (_:Throwable) { write400(writer); return }

        when (uri.path) {
            "/api" -> {
                writeJSON(writer, buildStateJson())
            }
            "/setcolor" -> {
                val q = parseQuery(uri.rawQuery)
                val r = q["r"]?.toIntOrNull(); val g = q["g"]?.toIntOrNull(); val b = q["b"]?.toIntOrNull()
                if (r==null || g==null || b==null) { write400(writer); return }
                state.led.r = r.coerceIn(0,255); state.led.g = g.coerceIn(0,255); state.led.b = b.coerceIn(0,255)
                onChanged()
                if (q["save"] == "1") savePrefs()
                writeJSON(writer, buildStateJson())
            }
            "/setbrightness" -> {
                val q = parseQuery(uri.rawQuery)
                val v = q["v"]?.toIntOrNull() ?: run { write400(writer); return }
                state.led.brightness = v.coerceIn(0,255)
                onChanged()
                if (q["save"] == "1") savePrefs()
                writeJSON(writer, buildStateJson())
            }
            "/saveled" -> {
                savePrefs()
                writeJSON(writer, buildStateJson())
            }
            else -> write404(writer)
        }
    }

    private fun buildStateJson(): String {
        val raw = ((state.lever / 100f) * (state.calibMax - state.calibMin) + state.calibMin).roundToInt()
        val mapped = state.lever.coerceIn(0,100)
        // ESP8266実機に合わせたフィールド構成
        return """{
  "raw": $raw,
  "calibrated_value": $mapped,
  "calibrated": ${if (state.calibrated) "true" else "false"},
  "calib_min": ${state.calibMin},
  "calib_max": ${state.calibMax},
  "r": ${state.led.r}, "g": ${state.led.g}, "b": ${state.led.b},
  "brightness": ${state.led.brightness}
}"""
    }

    private fun parseQuery(q:String?): Map<String,String> {
        if (q.isNullOrEmpty()) return emptyMap()
        return q.split("&").mapNotNull {
            val i = it.indexOf("="); if (i<=0) null else
            URLDecoder.decode(it.substring(0,i), "UTF-8") to URLDecoder.decode(it.substring(i+1), "UTF-8")
        }.toMap()
    }

    private fun writeJSON(w:PrintWriter, body:String) {
        val bytes = body.toByteArray(Charsets.UTF_8).size
        w.print("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: $bytes\r\nConnection: close\r\n\r\n")
        w.print(body); w.flush()
    }
    private fun write400(w:PrintWriter) {
        w.print("HTTP/1.1 400 Bad Request\r\nContent-Length: 3\r\nConnection: close\r\n\r\nBAD"); w.flush()
    }
    private fun write404(w:PrintWriter) {
        w.print("HTTP/1.1 404 Not Found\r\nContent-Length: 9\r\nConnection: close\r\n\r\nNOT FOUND"); w.flush()
    }

    private fun savePrefs() {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
        sp.putInt("r", state.led.r); sp.putInt("g", state.led.g); sp.putInt("b", state.led.b)
        sp.putInt("brightness", state.led.brightness)
        sp.apply()
    }
}

// ---- UDP Discovery Responder ----
class UdpResponder(private val state: AppState) {
    private var job: Job? = null
    fun start() {
        job = CoroutineScope(Dispatchers.IO).launch {
            DatagramSocket(UDP_PORT).use { sock ->
                val buf = ByteArray(2048)
                val packet = DatagramPacket(buf, buf.size)
                while (isActive) {
                    try {
                        sock.receive(packet)
                        val data = packet.data.copyOfRange(0, packet.length)
                        if (data.contentEquals(DISCOVER_TOKEN)) {
                            val resp = """{"type":"encoder","id":"${state.id}","ip":"${state.ip}"}""".toByteArray()
                            val reply = DatagramPacket(resp, resp.size, packet.address, packet.port)
                            sock.send(reply)
                        }
                    } catch (_:Throwable) { /* keep alive */ }
                }
            }
        }
    }
    fun stop() { job?.cancel() }
}

// ---- Utilities ----
fun getWifiIp(context: Context): String {
    try {
        NetworkInterface.getNetworkInterfaces().toList().forEach { nif ->
            nif.inetAddresses.toList().forEach { addr ->
                if (!addr.isLoopbackAddress && addr is Inet4Address) return addr.hostAddress
            }
        }
    } catch (_:Throwable) {}
    return try {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ipInt = wm.connectionInfo.ipAddress
        val ip = InetAddress.getByAddress(byteArrayOf(
            (ipInt and 0xff).toByte(), (ipInt shr 8 and 0xff).toByte(),
            (ipInt shr 16 and 0xff).toByte(), (ipInt shr 24 and 0xff).toByte()
        ))
        ip.hostAddress ?: "0.0.0.0"
    } catch (_:Throwable) { "0.0.0.0" }
}

@OptIn(ExperimentalMaterial3Api::class)
class MainActivity : ComponentActivity() {
    private lateinit var http: TinyHttpServer
    private lateinit var udp: UdpResponder
    private val state = AppState()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        getSharedPreferences(PREF, MODE_PRIVATE).apply {
            state.led.r = getInt("r", state.led.r)
            state.led.g = getInt("g", state.led.g)
            state.led.b = getInt("b", state.led.b)
            state.led.brightness = getInt("brightness", state.led.brightness)
        }
        state.ip = getWifiIp(this)

        http = TinyHttpServer(state, this) { 
            runOnUiThread { uiTick.value = uiTick.value + 1 }
        }.also { it.start() }
        udp  = UdpResponder(state).also { it.start() }

        setContent {
            val _force = uiTick.value
            MaterialTheme(colorScheme = darkColorScheme()) {
                val lever = remember { mutableStateOf(state.lever.toFloat()) }
                Surface(Modifier.fillMaxSize(), color = Color(0xFF121212)) {
                    Column(Modifier.padding(16.dp).fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("Encoder Emulator", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color(0xFFEEEEEE))
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text("ID: ${state.id}", color = Color(0xFFAAAAAA))
                            Text("IP: ${state.ip}:$HTTP_PORT", color = Color(0xFFAAAAAA))
                        }
                        val c = Color(state.led.r, state.led.g, state.led.b)
                        val br = state.led.brightness / 255f
                        val preview = Color((c.red*br).coerceIn(0f,1f),(c.green*br).coerceIn(0f,1f),(c.blue*br).coerceIn(0f,1f),1f)
                        Box(Modifier.fillMaxWidth().height(120.dp).background(preview), contentAlignment = Alignment.Center) {
                            Text("COLOR  R:${state.led.r} G:${state.led.g} B:${state.led.b}  BR:${state.led.brightness}", color = Color.White, fontWeight = FontWeight.SemiBold)
                        }
                        Text("Lever: ${state.lever}", color = Color(0xFFCCCCCC))
                        Slider(value = lever.value, onValueChange = { v -> lever.value = v; state.lever = v.toInt().coerceIn(0,100) }, valueRange = 0f..100f)
                        Spacer(Modifier.weight(1f))
                        Text("PC側: http://${state.ip}:$HTTP_PORT/api /setcolor /setbrightness /saveled", color = Color(0xFF888888), fontSize = 12.sp)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { http.stop() } catch (_:Throwable) {}
        try { udp.stop() } catch (_:Throwable) {}
    }
}
