package app.projector.remote

import android.content.Context
import android.os.Bundle
import android.view.HapticFeedbackConstants
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

const val VERSION = "1.1"
const val DEFAULT_HOST = "192.168.0.165"

// colours
val Bg = Color(0xFF1E1E24)
val Card = Color(0xFF2E2E36)
val Fg = Color(0xFFF6F5F4)
val Dim = Color(0xFF9A9996)
val Red = Color(0xFFE01B24)
val Blue = Color(0xFF3584E4)
val Green = Color(0xFF2EC27E)
val Orange = Color(0xFFFF7800)

enum class Conn { Connecting, Ok, Fail, Auth }

class Remote(private val ctx: Context, private val scope: CoroutineScope) {
    private val prefs = ctx.getSharedPreferences("remote", Context.MODE_PRIVATE)
    private val adb = Adb(ctx.filesDir)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(1)

    var host by mutableStateOf(prefs.getString("host", DEFAULT_HOST)!!)
    var conn by mutableStateOf(Conn.Connecting)
    var model by mutableStateOf("")
    var volume by mutableIntStateOf(-1)
    var maxVolume by mutableIntStateOf(100)
    var note by mutableStateOf("")
    private var beforeMute = 20

    fun connect() = scope.launch(io) { doConnect() }

    private fun doConnect(): Boolean {
        conn = Conn.Connecting
        return try {
            authHint()
            adb.connect(host)
            model = adb.shell("getprop ro.product.model").trim()
            conn = Conn.Ok
            readVolume()
            true
        } catch (e: Exception) {
            adb.close(); conn = Conn.Fail; false
        }
    }

    // if the connect takes long, the projector is probably asking "Allow USB debugging?"
    private fun authHint() = scope.launch {
        delay(2500)
        if (conn == Conn.Connecting) conn = Conn.Auth
    }

    /** Run a command, reconnecting once if the connection dropped. */
    fun run(cmd: String, after: (String) -> Unit = {}) = scope.launch(io) {
        val out = try {
            if (!adb.connected && !doConnect()) return@launch
            adb.shell(cmd)
        } catch (e: Exception) {
            adb.close()
            if (!doConnect()) return@launch
            try { adb.shell(cmd) } catch (e: Exception) { adb.close(); conn = Conn.Fail; return@launch }
        }
        after(out)
    }

    fun key(code: Int) = run("input keyevent $code")

    private fun readVolume() {
        val out = adb.shell("media volume --stream 3 --get")
        Regex("volume is (\\d+) in range \\[0\\.\\.(\\d+)]").find(out)?.let {
            volume = it.groupValues[1].toInt(); maxVolume = it.groupValues[2].toInt()
        }
    }

    fun changeVolume(v: Int) {
        val nv = v.coerceIn(0, maxVolume)
        volume = nv
        run("media volume --show --stream 3 --set $nv")
    }

    fun step() = (maxVolume / 20).coerceAtLeast(1)

    fun mute() {
        if (volume > 0) { beforeMute = volume; changeVolume(0) } else changeVolume(beforeMute)
    }

    fun powerOff() = run(POWER_OFF) { note = "已发送关机" }

    fun openYoutubu() = run("am start -n app.youtubu.tv/.MainActivity")

    fun saveHost(h: String) {
        host = h.trim(); prefs.edit().putString("host", host).apply(); scope.launch(io) { adb.close(); doConnect() }
    }

    /** Scan the phone's WiFi /24 for an open ADB port. */
    fun search() = scope.launch(io) {
        conn = Conn.Connecting; note = "正在局域网里找投影仪…"
        val mine = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress!! }
            .firstOrNull { it.startsWith("192.168.") || it.startsWith("10.") || it.startsWith("172.") }
        if (mine == null) { note = "手机没连 WiFi"; conn = Conn.Fail; return@launch }
        val prefix = mine.substringBeforeLast('.')
        val found = coroutineScope {
            (1..254).map { i ->
                async(Dispatchers.IO) {
                    val ip = "$prefix.$i"
                    if (ip == mine) null else try {
                        Socket().use { it.connect(InetSocketAddress(ip, 5555), 600) }; ip
                    } catch (e: Exception) { null }
                }
            }.awaitAll().filterNotNull()
        }
        if (found.isEmpty()) { note = "没找到。投影仪开着吗？网络调试打开了吗？"; conn = Conn.Fail; return@launch }
        host = found.first(); prefs.edit().putString("host", host).apply()
        note = "找到 $host"
        doConnect()
    }

    companion object {
        // JmGO ignores an injected KEYCODE_POWER; KEYCODE_SLEEP (223) puts it into standby (tested 2026-12-02)
        const val POWER_OFF = "input keyevent 223"
    }
}

class MainActivity : ComponentActivity() {
    private lateinit var remote: Remote

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        remote = Remote(applicationContext, MainScope())
        setContent { Screen(remote) }
    }

    override fun onResume() {
        super.onResume()
        if (remote.conn != Conn.Ok) remote.connect()
    }
}

@Composable
fun Screen(r: Remote) {
    var confirmOff by remember { mutableStateOf(false) }
    var editHost by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().background(Bg)) {
        Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StatusBar(r) { editHost = true }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Btn("关机", Red, Modifier.weight(1f).height(88.dp), big = true) { confirmOff = true }
                Btn("打开油图布", Orange, Modifier.weight(1f).height(88.dp), big = true) { r.openYoutubu() }
            }
            Spacer(Modifier.height(16.dp))
            Label("儿歌")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Btn("⏮ 上一首", Card, Modifier.weight(1f).height(64.dp)) { r.key(88) }
                Btn("⏯ 暂停/播放", Card, Modifier.weight(1.2f).height(64.dp)) { r.key(85) }
                Btn("下一首 ⏭", Card, Modifier.weight(1f).height(64.dp)) { r.key(87) }
            }
            Spacer(Modifier.height(16.dp))
            Label("音量")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Btn("－", Card, Modifier.weight(1f).height(64.dp), big = true) { r.changeVolume(r.volume - r.step()) }
                Box(Modifier.weight(1.2f).height(64.dp).clip(RoundedCornerShape(16.dp)).background(Card).clickable { r.mute() },
                    contentAlignment = Alignment.Center) {
                    BasicText(if (r.volume < 0) "–" else if (r.volume == 0) "静音" else "${r.volume}",
                        style = TextStyle(color = if (r.volume == 0) Dim else Fg, fontSize = 26.sp, fontWeight = FontWeight.Bold))
                }
                Btn("＋", Card, Modifier.weight(1f).height(64.dp), big = true) { r.changeVolume(r.volume + r.step()) }
            }
            BasicText("点中间数字 = 静音 / 取消静音", style = TextStyle(color = Dim, fontSize = 12.sp), modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(16.dp))
            Label("遥控器")
            DPad(r)
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Btn("↩ 返回", Card, Modifier.weight(1f).height(56.dp)) { r.key(4) }
                Btn("⌂ 主页", Card, Modifier.weight(1f).height(56.dp)) { r.key(3) }
            }
        }
        if (confirmOff) Confirm(
            "关掉投影仪？", "关机后要用遥控器开机。",
            yes = "关机", onYes = { confirmOff = false; r.powerOff() }, onNo = { confirmOff = false },
        )
        if (editHost) HostDialog(r) { editHost = false }
    }
}

@Composable
fun StatusBar(r: Remote, onEdit: () -> Unit) {
    val (dot, text) = when (r.conn) {
        Conn.Ok -> Green to "已连接 ${r.model.ifBlank { "投影仪" }}"
        Conn.Connecting -> Orange to "正在连接 ${r.host}…"
        Conn.Auth -> Orange to "请在投影仪上用遥控器点「允许」"
        Conn.Fail -> Red to "连不上 ${r.host}"
    }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(10.dp))
            BasicText(text, style = TextStyle(color = Fg, fontSize = 16.sp), modifier = Modifier.weight(1f))
            BasicText("设置", style = TextStyle(color = Blue, fontSize = 16.sp),
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onEdit).padding(8.dp))
        }
        if (r.conn == Conn.Fail) {
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Btn("重试", Card, Modifier.height(44.dp).width(100.dp)) { r.connect() }
                Btn("自动查找", Blue, Modifier.height(44.dp).width(120.dp)) { r.search() }
            }
        }
        if (r.note.isNotBlank()) BasicText(r.note, style = TextStyle(color = Dim, fontSize = 13.sp), modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
fun DPad(r: Remote) {
    val s = 72.dp
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Btn("▲", Card, Modifier.size(s)) { r.key(19) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Btn("◀", Card, Modifier.size(s)) { r.key(21) }
            Spacer(Modifier.width(8.dp))
            Btn("OK", Blue, Modifier.size(s), shape = CircleShape) { r.key(23) }
            Spacer(Modifier.width(8.dp))
            Btn("▶", Card, Modifier.size(s)) { r.key(22) }
        }
        Btn("▼", Card, Modifier.size(s)) { r.key(20) }
    }
}

@Composable
fun Label(t: String) = BasicText(t, style = TextStyle(color = Dim, fontSize = 13.sp),
    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp))

@Composable
fun Btn(
    text: String, color: Color, modifier: Modifier, big: Boolean = false,
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(16.dp), onClick: () -> Unit,
) {
    val view = LocalView.current
    Box(
        modifier.clip(shape).background(color).clickable {
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onClick()
        },
        contentAlignment = Alignment.Center,
    ) {
        BasicText(text, style = TextStyle(color = Fg, fontSize = if (big) 22.sp else 17.sp,
            fontWeight = if (big) FontWeight.Bold else FontWeight.Medium, textAlign = TextAlign.Center))
    }
}

@Composable
fun Confirm(title: String, body: String, yes: String, onYes: () -> Unit, onNo: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color(0xAA000000)).clickable(onClick = onNo), contentAlignment = Alignment.Center) {
        Column(Modifier.padding(32.dp).clip(RoundedCornerShape(20.dp)).background(Card).clickable(enabled = false) {}.padding(24.dp)) {
            BasicText(title, style = TextStyle(color = Fg, fontSize = 22.sp, fontWeight = FontWeight.Bold))
            Spacer(Modifier.height(8.dp))
            BasicText(body, style = TextStyle(color = Dim, fontSize = 15.sp))
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Btn("取消", Bg, Modifier.weight(1f).height(56.dp), onClick = onNo)
                Btn(yes, Red, Modifier.weight(1f).height(56.dp), big = true, onClick = onYes)
            }
        }
    }
}

@Composable
fun HostDialog(r: Remote, onClose: () -> Unit) {
    var text by remember { mutableStateOf(r.host) }
    Box(Modifier.fillMaxSize().background(Color(0xAA000000)).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
        Column(Modifier.padding(32.dp).clip(RoundedCornerShape(20.dp)).background(Card).clickable(enabled = false) {}.padding(24.dp)) {
            BasicText("投影仪 IP 地址", style = TextStyle(color = Fg, fontSize = 20.sp, fontWeight = FontWeight.Bold))
            Spacer(Modifier.height(12.dp))
            BasicTextField(text, { text = it }, singleLine = true,
                textStyle = TextStyle(color = Fg, fontSize = 20.sp), cursorBrush = SolidColor(Fg),
                modifier = Modifier.fillMaxWidth().border(1.dp, Dim, RoundedCornerShape(10.dp)).padding(12.dp))
            Spacer(Modifier.height(8.dp))
            BasicText("投影仪「网络调试」用的地址，端口 5555。不知道就点「自动查找」。  v$VERSION",
                style = TextStyle(color = Dim, fontSize = 13.sp))
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Btn("自动查找", Bg, Modifier.weight(1f).height(52.dp)) { onClose(); r.search() }
                Btn("保存", Blue, Modifier.weight(1f).height(52.dp)) { onClose(); r.saveHost(text) }
            }
        }
    }
}
