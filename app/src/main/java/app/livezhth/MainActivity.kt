package app.livezhth

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
    }

    @Composable
    private fun Screen() {
        val running by Bus.running.collectAsState()
        val paused by Bus.paused.collectAsState()
        val status by Bus.status.collectAsState()
        val error by Bus.error.collectAsState()
        val level by Bus.level.collectAsState()
        val route by Bus.route.collectAsState()
        val hint by Bus.hint.collectAsState()
        val lines by Bus.lines.collectAsState()

        var key by remember { mutableStateOf(prefs.groqKey) }
        var topic by remember { mutableStateOf(prefs.topic) }
        var glossary by remember { mutableStateOf(prefs.glossary) }
        var speak by remember { mutableStateOf(prefs.speak) }
        var rate by remember { mutableStateOf(prefs.rate) }
        var gain by remember { mutableStateOf(prefs.micGain) }
        var showSettings by remember { mutableStateOf(!running && prefs.groqKey.isBlank()) }
        var showZh by remember { mutableStateOf(true) }

        val askPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
            if (r[Manifest.permission.RECORD_AUDIO] == true) TranslatorService.start(this)
            else Bus.error.value = "ต้องอนุญาตให้ใช้ไมโครโฟนก่อน"
        }

        fun begin() {
            if (key.isBlank()) { Bus.error.value = "ใส่ Groq API key ก่อน (ตั้งค่า)"; showSettings = true; return }
            prefs.groqKey = key.trim(); prefs.topic = topic; prefs.glossary = glossary
            prefs.speak = speak; prefs.rate = rate; prefs.micGain = gain
            val need = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
            if (need.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) TranslatorService.start(this)
            else askPerms.launch(need.toTypedArray())
        }

        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!running) {
                    Button(onClick = { begin() }, Modifier.weight(1f)) { Text("เริ่มแปล") }
                } else {
                    Button(onClick = { TranslatorService.stop(this@MainActivity) }, Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("หยุด") }
                    OutlinedButton(onClick = { TranslatorService.togglePause(this@MainActivity) }, Modifier.weight(1f)) {
                        Text(if (paused) "ต่อ" else "พัก")
                    }
                }
                OutlinedButton(onClick = { showSettings = !showSettings }) { Text(if (showSettings) "ปิดตั้งค่า" else "ตั้งค่า") }
            }

            Text(status, fontSize = 16.sp)
            LinearProgressIndicator(progress = { level }, Modifier.fillMaxWidth())
            if (route.isNotEmpty()) Text(route, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (running && hint.isNotEmpty()) Text(hint, fontSize = 13.sp, color = Color(0xFFB26A00))
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 14.sp)

            if (showSettings) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(key, { key = it; prefs.groqKey = it.trim() }, Modifier.fillMaxWidth(),
                        label = { Text("Groq API key") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    OutlinedTextField(topic, { topic = it; prefs.topic = it }, Modifier.fillMaxWidth(),
                        label = { Text("หัวข้อประชุม (บรรทัดเดียว ช่วยให้แม่นขึ้น)") })
                    OutlinedTextField(glossary, { glossary = it; prefs.glossary = it }, Modifier.fillMaxWidth(),
                        label = { Text("คำศัพท์ ชื่อคน บริษัท (เช่น 王总 = คุณหวัง)") }, minLines = 4)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("อ่านเสียงไทยเข้าหูฟัง")
                        Switch(speak, { speak = it; prefs.speak = it })
                    }
                    Text("ความไวไมค์ ${"%.1f".format(gain)}x (ถ้าไม่ค่อยจับเสียง เพิ่มขึ้น / ถ้าจับเสียงรบกวนมั่ว ลดลง)")
                    Slider(gain, { gain = it; prefs.micGain = it }, valueRange = 1f..8f)
                    Text("ความเร็วเสียง ${"%.2f".format(rate)}x")
                    Slider(rate, { rate = it; prefs.rate = it }, valueRange = 0.8f..1.5f)
                    TextButton(onClick = {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }) { Text("ปิดการประหยัดแบตเตอรี่ของแอปนี้ (กันระบบฆ่าแอปตอนจอดับ)") }
                    TextButton(onClick = {
                        try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
                        catch (e: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                    }) { Text("ตั้งค่าเสียงอ่าน / ดาวน์โหลดเสียงไทย") }
                    Text("ใส่ key แล้วตั้งค่าอื่นๆ ก่อนกดเริ่ม (แก้ระหว่างแปลจะมีผลตอนเริ่มครั้งหน้า)", fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { showZh = !showZh }) { Text(if (showZh) "ซ่อนจีน" else "แสดงจีน") }
                }
                LazyColumn(Modifier.weight(1f), reverseLayout = true, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(lines.asReversed(), key = { it.id }) { l ->
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(10.dp)) {
                                if (showZh) Text(l.zh, fontSize = 13.sp,
                                    color = if (l.low) Color(0xFFB26A00) else MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(if (l.th.isEmpty()) "…" else l.th, fontSize = 20.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
