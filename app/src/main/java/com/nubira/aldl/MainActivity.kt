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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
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

    @Volatile private var running = false
    @Volatile private var currentMode = "NONE"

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
            setPadding(28, 28, 28, 28)
            setBackgroundColor(Color.parseColor("#121212"))
        }

        tvStatus = TextView(this).apply {
            text = "Статус: Не подключено"
            textSize = 16f
            setTextColor(Color.parseColor("#FFB74D"))
            setPadding(0, 0, 0, 12)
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
            text = "4. АБС (0xF9) - Ошибки и колёса"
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

        tvData = TextView(this).apply {
            text = "Нажмите 1, затем выберите блок..."
            textSize = 16f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#81C784"))
            setPadding(0, 20, 0, 20)
        }
        root.addView(tvData)

        svLog = ScrollView(this)
        tvLog = TextView(this).apply {
            text = "Лог HEX:\n"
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
    private fun buildAldlReq(id: Int): ByteArray {
        val len = 0x57
        val mode = 0x01
        val param = 0x00
        val chk = (0x100 - ((id + len + mode + param) and 0xFF)) and 0xFF
        return byteArrayOf(id.toByte(), len.toByte(), mode.toByte(), param.toByte(), chk.toByte())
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

    private fun startPolling(mode: String) {
        if (port == null) {
            connectUsb()
            return
        }
        running = false
        Thread.sleep(180)
        currentMode = mode
        running = true

        thread {
            while (running && port != null) {
                try {
                    when (currentMode) {
                        "ENGINE" -> {
                            val raw = sendRead(buildAldlReq(0xF4), 110)
                            val d = findPacket(raw, 0xF4, 45)
                            if (d != null) {
                                fun b(idx: Int) = d.get(idx).toInt() and 0xFF
                                val errCount = (if (b(5) != 0) 1 else 0) + (if (b(6) != 0) 1 else 0) + (if (b(7) != 0) 1 else 0)
                                val rpm = b(10) * 25
                                val cool = b(11) * 0.75 - 40.0
                                val tpsV = b(14) * 5.0 / 255.0
                                val tpsPct = (b(15) * 100) / 255
                                val o2Mv = (b(16) * 4.42).toInt()
                                val speed = b(17)
                                val iacNow = b(20)
                                val rpmDes = (b(21) * 12.5).toInt()
                                val mapKpa = b(25) * 0.369 + 10.0
                                val volt = b(39) / 10.0
                                val blm = b(41)
                                val injMs = ((b(48) shl 8) or b(49)) / 65.535

                                updateData(
                                    "=== ДВИГАТЕЛЬ X20SED (0xF4) ===\n" +
                                    "ОЖ (Coolant):   %.1f °C\n".format(cool) +
                                    "Обороты:        $rpm (жел. $rpmDes)\n" +
                                    "ДАД (MAP):      %.1f кПа\n".format(mapKpa) +
                                    "ДПДЗ (TPS):     %.2f В ($tpsPct%%)\n".format(tpsV) +
                                    "Лямбда-зонд:    $o2Mv мВ\n" +
                                    "Впрыск:         %.2f мс\n".format(injMs) +
                                    "РХХ (шаги):     $iacNow\n" +
                                    "Коррекция BLM:  $blm (128 = норма)\n" +
                                    "Бортсеть:       %.1f В\n".format(volt) +
                                    "Скорость:       $speed км/ч\n" +
                                    "Ошибки ЭБУ:     $errCount (${"%02X %02X %02X".format(b(5), b(6), b(7))})"
                                )
                            } else {
                                updateData("Двигатель (0xF4): ожидание ответа...")
                            }
                        }

                        "AT" -> {
                            val raw = sendRead(buildAldlReq(0xFA), 110)
                            val d = findPacket(raw, 0xFA, 20)
                            if (d != null) {
                                fun b(idx: Int) = d.get(idx).toInt() and 0xFF
                                val errByte = b(3)
                                val voltAt = b(4) / 10.0
                                val atfTempC = b(5) * 0.75 - 40.0
                                val atfTempAlt = b(6) - 40
                                val epcDuty = (b(7) * 100) / 255
                                val rangeCode = b(9)
                                val turbRpm = b(11) * 8
                                val hex = d.joinToString(" ") { "%02X".format(it) }

                                updateData(
                                    "=== АКПП 4T40E (0xFA) ===\n" +
                                    "Темп. масла ATF: %.1f °C (альт. $atfTempAlt °C)\n".format(atfTempC) +
                                    "Обороты турбины: ~$turbRpm об/мин\n" +
                                    "Питание АКПП:    %.1f В\n".format(voltAt) +
                                    "Код селектора:   0x%02X\n".format(rangeCode) +
                                    "Давление EPC:    $epcDuty%%\n" +
                                    "Ошибки АКПП:     0x%02X (00 = чисто)\n".format(errByte) +
                                    "HEX: $hex"
                                )
                            } else {
                                updateData("АКПП (0xFA): нет ответа...")
                            }
                        }

                        "ABS" -> {
                            val raw = sendRead(buildAldlReq(0xF9), 110)
                            val d = findPacket(raw, 0xF9, 20)
                            if (d != null) {
                                fun b(idx: Int) = d.get(idx).toInt() and 0xFF
                                val err1 = b(3)
                                val err2 = b(4)
                                val err3 = b(5)
                                val wFL = b(6)
                                val wFR = b(7)
                                val wRL = b(8)
                                val wRR = b(9)
                                val voltAbs = b(28) / 16.0
                                val hex = d.joinToString(" ") { "%02X".format(it) }

                                updateData(
                                    "=== БЛОК АБС (0xF9) ===\n" +
                                    "Ошибки АБС:   %02X %02X %02X (00 = чисто)\n".format(err1, err2, err3) +
                                    "Колёса (км/ч): ПЛ:$wFL | ПП:$wFR | ЗЛ:$wRL | ЗП:$wRR\n" +
                                    "Питание АБС:  %.1f В\n".format(voltAbs) +
                                    "HEX: $hex"
                                )
                            } else {
                                updateData("АБС (0xF9): нет ответа...")
                            }
                        }
                    }
                    Thread.sleep(150)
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
