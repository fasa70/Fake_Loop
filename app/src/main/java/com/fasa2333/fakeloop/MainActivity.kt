package com.fasa2333.fakeloop

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import com.fasa2333.fakeloop.ui.theme.FakeLoopTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class MainActivity : ComponentActivity() {
    private lateinit var blePeripheralManager: BlePeripheralManager

    // SharedPreferences keys
    companion object {
        private const val KEY_TARGET_JUMPS = "targetJumps"
        private const val KEY_TARGET_TIME = "targetTime"
        private const val KEY_RANDOM_ENABLED = "randomEnabled"

        private const val TARGET_BT_NAME = "LR029429BD"

        // 跳数 × 10 必须能放进 4 位十六进制（0xFFFF = 65535），所以上限 6553
        private const val MIN_VALUE = 1
        private const val MAX_JUMPS = 6553
    }

    private lateinit var prefs: SharedPreferences

    // If user chosen to start but permissions missing, remember to start after permission is granted
    private var pendingStartAfterPermission: Boolean = false

    // 修改前的蓝牙名称，退出时恢复
    private var originalBtName: String? = null

    // 广播状态（供 UI 显示）
    private var bleStatusText by mutableStateOf("正在启动蓝牙广播…")
    private var bleStatusIsError by mutableStateOf(false)
    private var bleConnectedCount by mutableStateOf(0)

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.values.all { it }
        if (allGranted) {
            if (pendingStartAfterPermission) {
                pendingStartAfterPermission = false
                setBluetoothName(TARGET_BT_NAME)
                startPeripheralIfNeeded()
            }
        } else {
            pendingStartAfterPermission = false
            bleStatusIsError = true
            bleStatusText = "未授予蓝牙权限，无法广播"
        }
    }

    private fun ensureNameAndStartIfAllowed() {
        if (!hasAllNeededPermissions()) {
            pendingStartAfterPermission = true
            bleStatusIsError = true
            bleStatusText = "等待授予蓝牙权限…"
            requestNeededPermissions()
            return
        }
        setBluetoothName(TARGET_BT_NAME)
        startPeripheralIfNeeded()
    }

    private fun startPeripheralIfNeeded() {
        if (!blePeripheralManager.isAdvertising()) {
            bleStatusIsError = false
            bleStatusText = "正在启动蓝牙广播…"
            blePeripheralManager.startPeripheral()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // 显示免责声明对话框
        AlertDialog.Builder(this)
            .setTitle("免责声明")
            .setMessage("本软件仅供蓝牙通信技术的交流与学习使用。严禁利用本软件进行任何形式的体育打卡作弊或虚假记录。因违规使用产生的一切后果由用户自行承担，开发者不承担任何法律责任。")
            .setPositiveButton("我知道了") { _, _ ->
                // 用户已确认免责声明，无需额外操作
            }
            .show()

        blePeripheralManager = BlePeripheralManager(this).apply {
            onAdvertisingChanged = { active, error ->
                bleStatusIsError = !active && error != null
                bleStatusText = when {
                    active -> "广播中 · 设备名 $TARGET_BT_NAME"
                    error != null -> "广播失败：$error"
                    else -> "广播已停止"
                }
            }
            onConnectionCountChanged = { count -> bleConnectedCount = count }
        }

        prefs = getPreferences(Context.MODE_PRIVATE)

        val savedTargetJumps = prefs.getInt(KEY_TARGET_JUMPS, 800)
        val savedTargetTime = prefs.getInt(KEY_TARGET_TIME, 400)
        val savedRandomEnabled = prefs.getBoolean(KEY_RANDOM_ENABLED, true)

        ensureNameAndStartIfAllowed()

        setContent {
            FakeLoopTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    MainContent(
                        modifier = Modifier.padding(innerPadding),
                        savedTargetJumps = savedTargetJumps,
                        savedTargetTime = savedTargetTime,
                        savedRandomEnabled = savedRandomEnabled
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 用户可能在系统设置里补授权后回到 App，此时重新尝试启动广播
        if (hasAllNeededPermissions() && !blePeripheralManager.isAdvertising()) {
            ensureNameAndStartIfAllowed()
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val toRequest = perms.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (toRequest.isNotEmpty()) {
            requestPermissionLauncher.launch(toRequest.toTypedArray())
        }
    }

    @Composable
    fun MainContent(
        modifier: Modifier = Modifier,
        savedTargetJumps: Int = 800,
        savedTargetTime: Int = 400,
        savedRandomEnabled: Boolean = true
    ) {
        val scope = rememberCoroutineScope()

        var targetJumpsText by remember { mutableStateOf(savedTargetJumps.toString()) }
        var targetTimeText by remember { mutableStateOf(savedTargetTime.toString()) }
        var targetJumpsValid by remember { mutableStateOf(savedTargetJumps) }
        var targetTimeValid by remember { mutableStateOf(savedTargetTime) }
        var jumpError by remember { mutableStateOf("") }
        var timeError by remember { mutableStateOf("") }
        var randomEnabled by remember { mutableStateOf(savedRandomEnabled) }
        var isRunning by remember { mutableStateOf(false) }
        var remainingSeconds by remember { mutableStateOf(0) }
        var runError by remember { mutableStateOf("") }

        // 校验输入，返回 (有效值, 错误信息)
        fun validate(text: String): Pair<Int?, String> {
            val v = text.toIntOrNull()
            return when {
                text.isEmpty() -> null to "输入不能为空"
                v == null -> null to "请输入有效的整数"
                v !in MIN_VALUE..MAX_JUMPS -> null to "请输入 $MIN_VALUE~$MAX_JUMPS 之间的数值"
                else -> v to ""
            }
        }

        Column(
            modifier = modifier
                .fillMaxSize()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Title
            Text(
                text = "Fake Loop",
                fontSize = 36.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.fillMaxWidth(),
            )

            // Subtitle / hint
            Text(
                text = "若小程序扫描不到设备，请检查是否给予了Fake Loop所需的权限，或在系统设置里修改设备名称为\"LR029429BD\"",
                fontSize = 12.sp,
                color = Color.Gray,
                modifier = Modifier.fillMaxWidth()
            )

            // 广播状态
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "● " + bleStatusText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (bleStatusIsError) Color(0xFFD32F2F) else Color(0xFF2E7D32)
                )
            }
            if (bleConnectedCount > 0) {
                Text(
                    text = "已连接设备：$bleConnectedCount 台",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // 1. Switch row: "为跳数增加随机值"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("为跳数增加随机值")
                Switch(checked = randomEnabled, onCheckedChange = { newVal ->
                    randomEnabled = newVal
                    prefs.edit().putBoolean(KEY_RANDOM_ENABLED, newVal).apply()
                })
            }

            // 2. 目标跳数输入框
            OutlinedTextField(
                value = targetJumpsText,
                onValueChange = { s ->
                    targetJumpsText = s
                    val (v, err) = validate(s)
                    jumpError = err
                    if (v != null) {
                        targetJumpsValid = v
                        prefs.edit().putInt(KEY_TARGET_JUMPS, v).apply()
                    }
                },
                isError = jumpError.isNotEmpty(),
                label = { Text("请输入目标跳数") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
            if (jumpError.isNotEmpty()) {
                Text(text = jumpError, color = Color.Red, fontSize = 14.sp)
            }

            // 3. 目标时间输入框
            OutlinedTextField(
                value = targetTimeText,
                onValueChange = { s ->
                    targetTimeText = s
                    val (v, err) = validate(s)
                    timeError = err
                    if (v != null) {
                        targetTimeValid = v
                        prefs.edit().putInt(KEY_TARGET_TIME, v).apply()
                    }
                },
                isError = timeError.isNotEmpty(),
                label = { Text("请输入目标时间(秒)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
            if (timeError.isNotEmpty()) {
                Text(text = timeError, color = Color.Red, fontSize = 14.sp)
            }

            if (runError.isNotEmpty()) {
                Text(text = runError, color = Color.Red, fontSize = 14.sp)
            }

            // 开始跳绳按钮
            Button(onClick = {
                if (!blePeripheralManager.isAdvertising()) {
                    runError = "蓝牙广播未启动，无法发送数据"
                    return@Button
                }
                runError = ""
                val jumps = targetJumpsValid
                val time = targetTimeValid

                isRunning = true

                // 发送开始包
                blePeripheralManager.notifySubscribers(hexStringToByteArray("6F0201000072"))

                // 初始化状态；随机偏移也不能超过协议上限
                val finalTarget = if (randomEnabled) minOf(jumps + (0..50).random(), MAX_JUMPS) else jumps
                // 提前量：在目标时间的 85% 处跑完，留出余量；到数立刻结束
                val activeSeconds = maxOf(1, (time * 0.85).roundToInt())
                var currentJumps = 0
                var remaining = time
                remainingSeconds = remaining

                scope.launch {
                    // 初始随机延迟 375~425ms，错开整秒边界
                    delay((375L..425L).random())
                    val anchorTime = System.nanoTime()

                    // 曲线参数：速率、抖动幅度（随速率放大）、疲劳系数
                    val rate = finalTarget.toDouble() / activeSeconds
                    val jitterScale = maxOf(0.5, 0.10 * rate)
                    val fatigueK = 0.02
                    var wobble = 0.0

                    var iteration = 0
                    while (remaining > 0) {
                        val cycleStartNanos = anchorTime + iteration * 1_000_000_000L

                        // 在当前秒内的 375~425ms 窗口随机发包
                        val sendOffsetNanos = (375L..425L).random() * 1_000_000L
                        val sendPointNanos = cycleStartNanos + sendOffsetNanos

                        var now = System.nanoTime()
                        var waitNanos = sendPointNanos - now
                        if (waitNanos > 0) delay(waitNanos / 1_000_000)

                        // 目标累计跳数 = 疲劳曲线 + AR(1) 慢变抖动
                        //  - 疲劳曲线：起步稍快、末尾稍慢，在 activeSeconds 处跑完 finalTarget
                        //  - AR(1)：wobble = 0.85 * 上一秒 + 小幅新扰动，避免相邻秒大起大落
                        //  - 小概率停顿：某一秒 0 跳，后面自动补回
                        val elapsed = time - remaining + 1
                        val targetCum = if (elapsed >= activeSeconds) {
                            finalTarget
                        } else {
                            val u = elapsed.toDouble() / activeSeconds
                            val shaped = finalTarget * (u + fatigueK * sin(Math.PI * u))
                            if (randomEnabled) {
                                wobble = 0.85 * wobble + (Random.nextDouble() * 2 - 1) * jitterScale
                                val paused = elapsed > 1 && Random.nextDouble() < 0.012
                                if (paused) currentJumps else (shaped + wobble).roundToInt().coerceIn(currentJumps, finalTarget)
                            } else {
                                shaped.roundToInt().coerceIn(currentJumps, finalTarget)
                            }
                        }
                        currentJumps = targetCum

                        val hexJumps = (currentJumps * 10).toString(16).padStart(4, '0').uppercase()
                        val payload = "6F040B000000${hexJumps}6930005703D802A8"
                        blePeripheralManager.notifySubscribers(hexStringToByteArray(payload))

                        remaining--
                        remainingSeconds = remaining

                        // 到数立刻结束，不再空转
                        if (currentJumps >= finalTarget) break

                        // 等待到当前周期结束，补偿到恰好 1000ms
                        val cycleEndNanos = cycleStartNanos + 1_000_000_000L
                        now = System.nanoTime()
                        waitNanos = cycleEndNanos - now
                        if (waitNanos > 0) delay(waitNanos / 1_000_000)

                        iteration++
                    }

                    // 结束
                    remainingSeconds = 0
                    isRunning = false
                }
            }, enabled = !isRunning && jumpError.isEmpty() && timeError.isEmpty()) {
                Text(if (isRunning) "剩余 ${remainingSeconds} 秒" else "开始跳绳")
            }

            // Footer
            val uriHandler = LocalUriHandler.current
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "by 风洒青泥",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "觉得好用吗？别忘了戳这里前往 GitHub，给我点个 Star 支持下我哦⭐~",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable {
                        uriHandler.openUri("https://github.com/fasa70/Fake_Loop")
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        // 退出时停止广播并恢复原蓝牙名称，避免残留占用
        blePeripheralManager.stopPeripheral()
        restoreBluetoothName()
        super.onDestroy()
    }

    @SuppressLint("MissingPermission")
    private fun setBluetoothName(name: String): Boolean {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return try {
            if (originalBtName == null) {
                originalBtName = try {
                    adapter.name
                } catch (e: SecurityException) {
                    null
                }
            }
            adapter.name = name
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun restoreBluetoothName() {
        val original = originalBtName ?: return
        if (original == TARGET_BT_NAME) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            BluetoothAdapter.getDefaultAdapter()?.name = original
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun hasAllNeededPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_ADVERTISE
            ) == PackageManager.PERMISSION_GRANTED &&
                    ActivityCompat.checkSelfPermission(
                        this,
                        Manifest.permission.BLUETOOTH_CONNECT
                    ) == PackageManager.PERMISSION_GRANTED &&
                    ActivityCompat.checkSelfPermission(
                        this,
                        Manifest.permission.BLUETOOTH_SCAN
                    ) == PackageManager.PERMISSION_GRANTED
        } else {
            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }
}
