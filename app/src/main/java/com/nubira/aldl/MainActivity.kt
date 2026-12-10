package com.nubira.aldl

import android.app.PendingIntent
import android.content.*
import android.graphics.*
import android.hardware.usb.*
import android.os.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import com.hoho.android.usbserial.driver.*
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    private val ACTION_USB_PERMISSION = "com.nubira.aldl.USB_PERMISSION"
    private var port: UsbSerialPort? = null
    private lateinit var tvStatus: TextView
    private lateinit var tvData: TextView
    private lateinit var tvLog: TextView
    @Volatile private var running = false
    @Volatile private var currentMode = "NONE"

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                if (ACTION_USB_PERMISSION == intent.action) {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted) connectUsb() else log("Отказ в доступе к USB")
                }
            } catch (e: Exception) {
                log("Ошибка receiver: ${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            runOnUiThread { log("CRASH: ${e.javaClass.simpleName}: ${e.message}") }
        }

        val scroll = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 28, 28, 28)
            setBackgroundColor(Color.parseColor("#121212"))
        }
        tvStatus = TextView(this).apply { text = "Статус: Не подключено"; textSize = 17f; setTextColor(Color.parseColor("#FFB74D")) }
        tvData = TextView(this).apply { text = "Выберите режим..."; textSize = 15f; typeface = Typeface.MONOSPACE; setTextColor(Color.parseColor("#81C784")); setPadding(0, 20, 0, 20) }
        tvLog = TextView(this).apply { text = "Лог HEX:\n"; textSize = 12f; typeface = Typeface.MONOSPACE; setTextColor(Color.parseColor("#B0BEC5")) }

        layout.addView(tvStatus)
        layout.addView(Button(this).apply { text = "1. Подключить FTDI"; setOnClickListener { safeRun { connectUsb() } } })
        layout.addView(Button(this).apply { text = "2. Двигатель (0xF4)"; setOnClickListener { safeRun { startPolling("ENGINE") } } })
        layout.addView(Button(this).apply { text = "3. АКПП 4T40E (0xF5/0xF6)"; setOnClickListener { safeRun { startPolling("AT") } } })
        layout.addView(Button(this).apply { text = "4. АБС (0xF1/0xF3)"; setOnClickListener { safeRun { startPolling("ABS") } } })
        layout.addView(Button(this).apply { text = "5. Airbag SRS (5-baud H/L)"; setOnClickListener { safeRun { readAirbag() } } })
        layout.addView(Button(this).apply { text = "6. Автопоиск (8192+10400)"; setOnClickListener { safeRun { scanAllIds() } } })
        layout.addView(Button(this).apply { text = "СТОП"; setOnClickListener { running = false; currentMode = "NONE"; log("Стоп") } })
        layout.addView(tvData)
        layout.addView(tvLog)
        scroll.addView(layout)
        setContentView(scroll)

        try {
            val f = IntentFilter(ACTION_USB_PERMISSION)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(usbReceiver, f, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(usbReceiver, f)
            }
        } catch (e: Exception) {
            log("Ошибка регистрации USB: ${e.message}")
        }
    }

    private fun safeRun(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            log("Ошибка кнопки: ${e.javaClass.simpleName} - ${e.message}")
        }
    }

    private fun connectUsb() {
        val mgr = getSystemService(Context.USB_SERVICE) as UsbManager
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(mgr)
        if (drivers.isEmpty()) {
            tvStatus.text = "Статус: FTDI не найден!"
            log("Устройств USB: ${mgr.deviceList.size}")
            return
        }
        val drv = drivers[0]
        if (!mgr.hasPermission(drv.device)) {
            val intent = Intent(ACTION_USB_PERMISSION).apply { setPackage(packageName) }
            val fl = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, intent, fl)
            mgr.requestPermission(drv.device, pi)
            log("Запрошено разрешение USB...")
            return
        }
        val conn = mgr.openDevice(drv.device)
        if (conn == null) {
            tvStatus.text = "Статус: Не удалось открыть USB устройство"
            return
        }
        try {
            port?.close()
        } catch (_: Exception) {}

        try {
            port = drv.ports[0]
            port?.open(conn)
            port?.setParameters(8192, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port?.dtr = true
            port?.rts = true
            tvStatus.text = "Статус: FTDI подключен (8192)"
            log("Порт FTDI открыт успешно!")
        } catch (e: Exception) {
            tvStatus.text = "Ошибка порта: ${e.message}"
            log("Ошибка открытия порта: ${e.message}")
        }
    }

    private fun reqAldl(id: Byte): ByteArray {
        val len: Byte = 0x57
        val chk = ((0x100 - ((id.toInt() + len.toInt() + 1) and 0xFF)) and 0xFF).toByte()
        return byteArrayOf(id, len, 0x01, 0x00, chk)
    }

    private fun sendRead(req: ByteArray, waitMs: Long = 110): ByteArray {
        val p = port ?: return ByteArray(0)
        p.read(ByteArray(256), 10)
        p.write(req, 100)
        Thread.sleep(waitMs)
        val buf = ByteArray(256)
        val n = p.read(buf, 150)
        return if (n > req.size) buf.copyOfRange(req.size, n) else ByteArray(0)
    }

    private fun fiveBaud(addr: Int): ByteArray {
        val p = port ?: return ByteArray(0)
        p.setParameters(10400, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        p.setBreak(true); Thread.sleep(200)
        for (i in 0 until 8) { p.setBreak(((addr shr i) and 1) == 0); Thread.sleep(200) }
        p.setBreak(false); Thread.sleep(300)
        val buf = ByteArray(64)
        val n = p.read(buf, 400)
        return if (n > 0) buf.copyOf(n) else ByteArray(0)
    }

    private fun readAirbag() {
        if (port == null) { connectUsb(); return }
        running = false
        thread {
            try {
                updateData("Airbag: 5-baud init...")
                for (a in listOf(0x15, 0x58, 0x16)) {
                    val r = fiveBaud(a)
                    if (r.isNotEmpty()) {
                        val h = r.joinToString(" ") { "%02X".format(it) }
                        log("SRS 0x%02X -> $h".format(a))
                        updateData("AIRBAG (0x%02X):\n$h".format(a))
                        port?.setParameters(8192, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                        return@thread
                    }
                }
                port?.setParameters(8192, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                updateData("Airbag: нет ответа (нужен пин H/L)")
            } catch (e: Exception) {
                log("Err SRS: ${e.message}")
            }
        }
    }

    private fun startPolling(mode: String) {
        if (port == null) { connectUsb(); return }
        running = false
        Thread.sleep(150)
        port?.setParameters(8192, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        currentMode = mode
        running = true
        thread {
            while (running) {
                try {
                    when (currentMode) {
                        "ENGINE" -> {
                            val r = sendRead(reqAldl(0xF4.toByte()))
                            if (r.size >= 35) {
                                fun b(i: Int) = r[i].toInt() and 0xFF
                                val cool = b(4) * 0.75 - 40.0
                                val iat = b(5) * 0.75 - 40.0
                                val map = b(6) * 0.369 + 10.0
                                val tps = b(8) * 5.0 / 255.0
                                val rpm = b(11) * 25
                                val o2 = (b(12) * 4.42).toInt()
                                val spd = b(13)
                                val volt = b(16) / 10.0
                                val iac = b(19)
                                val iacD = b(20)
                                val rpmD = (b(21) * 12.5).toInt()
                                val inj = ((b(23) shl 8) or b(24)) / 65.535
                                val blm = b(26)
                                val intV = b(28)
                                val cl = if ((b(31) and 1) != 0) "ДА" else "НЕТ"
                                val rl = if ((b(31) and 2) != 0) "Богатая" else "Бедная"
                                updateData("ДВИГАТЕЛЬ (0xF4):\nОЖ: %.1f°C | Воздух: %.1f°C\nОб: $rpm (жел $rpmD) | Скор: $spd\nMAP: %.1f кПа | TPS: %.2f В\nЛямбда: $o2 мВ ($rl)\nПетля: $cl | Int/BLM: $intV/$blm\nВпрыск: %.2f мс | РХХ: $iac/$iacD\nБортсеть: %.1f В".format(cool, iat, map, tps, inj, volt))
                            }
                        }
                        "AT" -> {
                            var r = sendRead(reqAldl(0xF5.toByte())); var id = "0xF5"
                            if (r.size < 8) { r = sendRead(reqAldl(0xF6.toByte())); id = "0xF6" }
                            if (r.size >= 10) {
                                val h = r.joinToString(" ") { "%02X".format(it) }
                                val t1 = (r[4].toInt() and 0xFF) * 0.75 - 40.0
                                val t2 = (r[5].toInt() and 0xFF) - 40
updateData("АКПП 4T40E ($id):\nATF1: %.1f°C | ATF2: $t2°C\nHEX: $h".format(t1))
} else updateData("АКПП: нет ответа 0xF5/0xF6")
}
"ABS" -> {
var r = sendRead(reqAldl(0xF1.toByte())); var id = "0xF1"
if (r.size < 6) { r = sendRead(reqAldl(0xF3.toByte())); id = "0xF3" }
if (r.size >= 6) updateData("АБС ($id):\n" + r.joinToString(" ") { "%02X".format(it) })
else updateData("АБС: нет ответа 0xF1/0xF3")
}
}
Thread.sleep(150)
} catch (e: Exception) {
log("Err: ${e.message}")
Thread.sleep(500)
}
}
}
}
private fun scanAllIds() {
if (port == null) { connectUsb(); return }
running = false
thread {
try {
log("=== Поиск 8192 ===")
port?.setParameters(8192, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
for (id in 0xF0..0xFE) {
val r = sendRead(reqAldl(id.toByte()), 100)
if (r.isNotEmpty()) log("8192 ID 0x%02X -> ${r.joinToString(" ") { "%02X".format(it) }}".format(id))
}
log("=== Поиск 10400 ===")
port?.setParameters(10400, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
for (a in listOf(0x10, 0x18, 0x28, 0x33, 0x58)) {
val k = byteArrayOf(0x81.toByte(), a.toByte(), 0xF1.toByte(), 0x81.toByte(), ((0x81 + a + 0xF1 + 0x81) and 0xFF).toByte())
val r = sendRead(k, 120)
if (r.isNotEmpty()) log("10400 ADDR 0x%02X -> ${r.joinToString(" ") { "%02X".format(it) }}".format(a))
}
port?.setParameters(8192, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
log("=== Готово ===")
} catch (e: Exception) {
log("Err scan: ${e.message}")
}
}
}
private fun updateData(t: String) = runOnUiThread { tvData.text = t }
private fun log(m: String) = runOnUiThread { tvLog.append("$m\n") }
override fun onDestroy() {
running = false
try { port?.close() } catch (: Exception) {}
try { unregisterReceiver(usbReceiver) } catch (: Exception) {}
super.onDestroy()
}
}
