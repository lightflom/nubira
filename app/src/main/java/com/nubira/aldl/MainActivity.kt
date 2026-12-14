package com.nubira.aldl

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.nubira.aldl.USB_PERMISSION"
    }

    private var port: UsbSerialPort? = null
    private lateinit var tvStatus: TextView
    private lateinit var tvData: TextView
    private lateinit var tvLog: TextView
    private lateinit var svLog: ScrollView
    private lateinit var btnRec: Button

    @Volatile private var running = false
    @Volatile private var currentMode = "NONE"
    @Volatile private var isRecording = false
    private var logFile: File? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ACTION_USB_PERMISSION == intent.action) {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                if (granted) connectUsb() else log("Отказ в доступе к USB")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            setBackgroundColor(Color.parseColor("#121212"))
        }

        tvStatus = TextView(this).apply {
            text = "Статус: Не подключено"
            textSize = 15f
            setTextColor(Color.parseColor("#FFB74D"))
            setPadding(0, 0, 0, 10)
        }
        root.addView(tvStatus)

        root.addView(Button(this).apply {
            text = "1. Подключить FTDI (8192)"
            setOnClickListener { connectUsb() }
        })
        root.addView(Button(this).apply {
            text = "2. Двигатель X20SED (0xF4)"
            setOnClickListener { startPolling("ENGINE") }
        })
        root.addView(Button(this).apply {
            text = "3. АКПП 4T40E (0xFA) - Темп. ATF"
            setOnClickListener { startPolling("AT") }
        })
        root.addView(Button(this).apply {
            text = "4. АБС (0xF9) - Колёса на ходу"
            setOnClickListener { startPolling("ABS") }
        })
        root.addView(Button(this).apply {
            text = "5. СТОП опрос"
            setOnClickListener {
                running = false
                currentMode = "NONE"
                log("Опрос остановлен")
            }
        })

        btnRec = Button(this).apply {
            text = "6. ЗАПИСЬ ЛОГА: ВЫКЛ"
            setBackgroundColor(Color.parseColor("#37474F"))
            setTextColor(Color.WHITE)
            setOnClickListener { toggleRecording() }
        }
        root.addView(btnRec)

        tvData = TextView(this).apply {
            text = "Нажмите 1, затем выберите блок..."
            textSize = 15f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#81C784"))
            setPadding(0, 16, 0, 16)
        }
        root.addView(tvData)

        svLog = ScrollView(this)
        tvLog = TextView(this).apply {
            text = "Лог событий:\n"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#B0BEC5"))
        }
        svLog.addView(tvLog)
        root.addView(svLog)

        setContentView(root)

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }
    }

    private fun toggleRecording() {
        isRecording = !isRecording
        if (isRecording) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "Nubira_HEX_$stamp.txt"
            logFile = try {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!dir.exists()) dir.mkdirs()
                File(dir, fileName)
            } catch (e: Exception) {
                File(getExternalFilesDir(null), fileName)
            }
            btnRec.text = "6. ЗАПИСЬ ЛОГА: ВКЛ (ИДЁТ ЗАПИСЬ)"
            btnRec.setBackgroundColor(Color.parseColor("#B71C1C"))
            log("Запись в: ${logFile?.absolutePath}")
        } else {
            btnRec.text = "6. ЗАПИСЬ ЛОГА: ВЫКЛ"
            btnRec.setBackgroundColor(Color.parseColor("#37474F"))
            log("Файл сохранён: ${logFile?.name}")
        }
    }

    private fun writeHexToFile(tag: String, hex: String) {
        if (!isRecording) return
        try {
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            logFile?.appendText("$ts [$tag] $hex\n")
        } catch (_: Exception) {}
    }

    private fun connectUsb() {
        val mgr = getSystemService(Context.USB_SERVICE) as UsbManager
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(mgr)
        if (drivers.isEmpty()) {
            tvStatus.text = "Статус: FTDI не найден!"
            return
        }
        val drv = drivers.get(0)
        if (!mgr.hasPermission(drv.device)) {
            val intent = Intent(ACTION_USB_PERMISSION).apply { setPackage(packageName) }
            val fl = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            mgr.requestPermission(drv.device, PendingIntent.getBroadcast(this, 0, intent, fl))
            return
        }
        val conn = mgr.openDevice(drv.device) ?: return
        try {
            running = false
            Thread.sleep(100)
            port?.close()
            port = drv.ports.get(0)
            port?.open(conn)
            port?.setParameters(8192, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port?.dtr = true
            port?.rts = true
            tvStatus.text = "Статус: FTDI подключен (8192 8N1)"
            log("Порт открыт успешно")
        } catch (e: Exception) {
            tvStatus.text = "Ошибка порта: ${e.message}"
        }
    }
    private fun buildAldlCmd(id: Int, mode: Int, param: Int? = null): ByteArray {
        return if (param == null) {
            val len = 0x56
            val chk = (0x100 - ((id + len + mode) and 0xFF)) and 0xFF
            byteArrayOf(id.toByte(), len.toByte(), mode.toByte(), chk.toByte())
        } else {
            val len = 0x57
            val chk = (0x100 - ((id + len + mode + param) and 0xFF)) and 0xFF
            byteArrayOf(id.toByte(), len.toByte(), mode.toByte(), param.toByte(), chk.toByte())
        }
    }

    private fun sendRead(req: ByteArray, waitMs: Long = 110): ByteArray {
        val p = port ?: return ByteArray(0)
        return try {
            p.purgeHwBuffers(true, true)
            p.write(req, 100)
            Thread.sleep(waitMs)
            val buf = ByteArray(256)
            val n = p.read(buf, 120)
            if (n > req.size) buf.copyOfRange(req.size, n) else ByteArray(0)
        } catch (e: Exception) {
            ByteArray(0)
        }
    }

    private fun findPacket(raw: ByteArray, expectedId: Int, minLen: Int): ByteArray? {
        if (raw.size < minLen) return null
        for (i in 0..(raw.size - minLen)) {
            if ((raw.get(i).toInt() and 0xFF) == expectedId && (raw.get(i + 2).toInt() and 0xFF) == 0x01) {
                return raw.copyOfRange(i, raw.size)
            }
        }
        return null
    }

    private fun silenceBusForSubModules() {
        sendRead(buildAldlCmd(0xF4, 0x08), 55)
        Thread.sleep(35)
        sendRead(buildAldlCmd(0xFA, 0x08), 55)
        Thread.sleep(35)
    }

    private fun startPolling(mode: String) {
        if (port == null) {
            connectUsb()
            return
        }
        running = false
        Thread.sleep(200)
        currentMode = mode
        running = true

        thread {
            if (mode == "AT" || mode == "ABS") {
                silenceBusForSubModules()
            }

            while (running && port != null) {
                try {
                    when (currentMode) {
                        "ENGINE" -> {
                            val raw = sendRead(buildAldlCmd(0xF4, 0x01, 0x00), 115)
                            val d = findPacket(raw, 0xF4, 45)
                            if (d != null) {
                                fun b(idx: Int) = d.get(idx).toInt() and 0xFF
                                val hex = d.joinToString(" ") { "%02X".format(it) }
                                writeHexToFile("0xF4_ENG", hex)

                                val errCount = (if (b(5) != 0) 1 else 0) + (if (b(6) != 0) 1 else 0) + (if (b(7) != 0) 1 else 0)
                                val cool = b(11) * 0.75 - 40.0
                                val iat = b(12) * 0.75 - 40.0
                                val mapKpa = b(13) * 0.369 + 10.0
                                val rpm = b(14) * 25
                                val volt = b(15) / 10.0
                                val tpsV = b(16) * 5.0 / 255.0
                                val o2Mv = (b(17) * 4.42).toInt()
                                val speed = b(18)
                                val iacNow = b(23)
                                val injMs = ((b(29) shl 8) or b(30)) / 65.535
                                val blm = b(31)

                                updateData(
                                    "=== ДВИГАТЕЛЬ X20SED (0xF4) ===\n" +
                                    "ОЖ (Coolant):   %.1f °C | Воздух: %.1f °C\n".format(cool, iat) +
                                    "Обороты:        $rpm об/мин\n" +
                                    "ДАД (MAP):      %.1f кПа | ДПДЗ: %.2f В\n".format(mapKpa, tpsV) +
                                    "Лямбда-зонд:    $o2Mv мВ | РХХ: $iacNow\n" +
                                    "Впрыск:         %.2f мс | BLM: $blm\n".format(injMs) +
                                    "Бортсеть:       %.1f В | Скорость: $speed км/ч\n".format(volt) +
                                    "Ошибки ЭБУ:     $errCount (${"%02X %02X %02X".format(b(5), b(6), b(7))})"
                                )
                            } else {
                                updateData("Двигатель (0xF4): ожидание ответа...")
                            }
                        }

                        "AT" -> {
                            var d: ByteArray? = null
                            for (attempt in 1..3) {
                                val raw = sendRead(buildAldlCmd(0xFA, 0x01, 0x00), 120)
                                d = findPacket(raw, 0xFA, 20)
                                if (d != null) break
                                silenceBusForSubModules()
                            }
                            if (d != null) {
                                fun b(idx: Int) = d.get(idx).toInt() and 0xFF
                                val hex = d.joinToString(" ") { "%02X".format(it) }
                                writeHexToFile("0xFA_AT", hex)

                                val errByte = b(3) or b(4)
                                val voltAt = b(5) / 10.0
                                val atfTempC = b(6) * 0.75 - 40.0
                                val selByte = b(8)
                                val gearStr = when (selByte) {
                                    0x44 -> "P / N"
                                    0x04 -> "R"
                                    0x55 -> "D"
                                    else -> "2 / 1 (0x%02X)".format(selByte)
                                }
                                val turbRpm = (b(15) shl 8) or b(16)

                                updateData(
                                    "=== АКПП 4T40E (0xFA) ===\n" +
                                    "Темп. масла ATF: %.1f °C\n".format(atfTempC) +
                                    "Селектор:        $gearStr\n" +
                                    "Обороты турбины: $turbRpm об/мин\n" +
                                    "Питание АКПП:    %.1f В\n".format(voltAt) +
                                    "Ошибки АКПП:     0x%02X (00 = чисто)\n".format(errByte) +
                                    "HEX: $hex"
                                )
                            } else {
                                updateData("АКПП (0xFA): повтор подключения...")
                            }
                        }

                        "ABS" -> {
                            val raw = sendRead(buildAldlCmd(0xF9, 0x01, 0x00), 115)
                            val d = findPacket(raw, 0xF9, 25)
                            if (d != null) {
                                fun b(idx: Int) = d.get(idx).toInt() and 0xFF
                                val hex = d.joinToString(" ") { "%02X".format(it) }
                                writeHexToFile("0xF9_ABS", hex)

                                val err1 = b(3)
                                val err2 = b(4)
                                val err3 = b(5)
                                // Проверяем обе возможные группы байтов скорости колёс в Kelsey-Hayes ABS
                                val s1 = "${b(10)} | ${b(11)} | ${b(12)} | ${b(13)}"
                                val s2 = "${b(14)} | ${b(15)} | ${b(16)} | ${b(17)}"
                                val voltAbs = b(28) / 10.0

                                updateData(
                                    "=== БЛОК АБС (0xF9) ===\n" +
                                    "Ошибки АБС: %02X %02X %02X (00 = чисто)\n".format(err1, err2, err3) +
                                    "Колёса (группа 1): $s1\n" +
                                    "Колёса (группа 2): $s2\n" +
                                    "Питание АБС: %.1f В\n".format(voltAbs) +
                                    "HEX: $hex"
                                )
                            } else {
                                updateData("АБС (0xF9): нет ответа...")
                            }
                        }
                    }
                    Thread.sleep(160)
                } catch (e: Exception) {
                    log("Err: ${e.message}")
                    Thread.sleep(400)
                }
            }
        }
    }

    private fun updateData(text: String) {
        runOnUiThread { tvData.text = text }
    }

    private fun log(msg: String) {
        runOnUiThread {
            tvLog.append("$msg\n")
            svLog.post { svLog.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    override fun onDestroy() {
        running = false
        try { port?.close() } catch (e: Exception) {}
        try { unregisterReceiver(usbReceiver) } catch (e: Exception) {}
        super.onDestroy()
    }
}

