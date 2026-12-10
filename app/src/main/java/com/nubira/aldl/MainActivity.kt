package com.nubira.aldl

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.nubira.aldl.USB_PERMISSION"
    }

    private lateinit var tvData: TextView
    private lateinit var tvLog: TextView
    private lateinit var svLog: ScrollView
    private lateinit var btnConnect: Button
    private lateinit var btnScan: Button

    private var port: UsbSerialPort? = null
    @Volatile private var running = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ACTION_USB_PERMISSION == intent.action) {
                synchronized(this) {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        device?.let { openDevice(it) }
                    } else {
                        log("Доступ к USB-адаптеру отклонён пользователем")
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvData = findViewById(R.id.tvData)
        tvLog = findViewById(R.id.tvLog)
        svLog = findViewById(R.id.svLog)
        btnConnect = findViewById(R.id.btnConnect)
        btnScan = findViewById(R.id.btnScan)

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        btnConnect.setOnClickListener { connectUsb() }
        btnScan.setOnClickListener { scanBus() }
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        try {
            port?.close()
        } catch (_: Exception) {}
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {}
    }

    private fun connectUsb() {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager)
        if (drivers.isEmpty()) {
            log("K-Line адаптер не найден. Проверьте OTG и питание.")
            return
        }
        val driver = drivers[0]
        if (!manager.hasPermission(driver.device)) {
            val intent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(packageName)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, intent, flags)
            manager.requestPermission(driver.device, pi)
            return
        }
        openDevice(driver.device)
    }

    private fun openDevice(device: UsbDevice) {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager)
        val driver = drivers.firstOrNull { it.device.deviceId == device.deviceId } ?: return
        val connection = manager.openDevice(driver.device)
        if (connection == null) {
            log("Не удалось открыть USB соединение")
            return
        }

        try {
            port?.close()
            port = driver.ports[0]
            port?.open(connection)
            // Стандарт для Daewoo Nubira (ITMS-6F / IEFI-6): 8192 бод, 8N1
            port?.setParameters(8192, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port?.dtr = true
            port?.rts = true
            log("Порт открыт: 8192 бод (FTDI OK)")
            startPolling()
        } catch (e: Exception) {
            log("Ошибка открытия порта: ${e.message}")
        }
    }

    private fun checksum8192(bytes: ByteArray): Byte {
        var sum = 0
        for (b in bytes) {
            sum += (b.toInt() and 0xFF)
        }
        return ((256 - (sum and 0xFF)) and 0xFF).toByte()
    }

    private fun checksumKwp(bytes: ByteArray): Byte {
        var sum = 0
        for (b in bytes) {
            sum += (b.toInt() and 0xFF)
        }
        return (sum and 0xFF).toByte()
    }

    private fun sendRead(req: ByteArray, timeoutMs: Int = 120): ByteArray {
        val p = port ?: return ByteArray(0)
        return try {
            p.purgeHwBuffers(true, true)
            p.write(req, 100)
            Thread.sleep(timeoutMs.toLong())
            val buf = ByteArray(256)
            val len = p.read(buf, 100)
            if (len > 0) buf.copyOf(len) else ByteArray(0)
        } catch (e: Exception) {
            ByteArray(0)
        }
    }

    private fun startPolling() {
        if (running) return
        running = true
        Thread {
            // Запрос Mode 1 для ЭБУ Daewoo (ID 0xF4, длина 0x57, Mode 0x01, Message 0x00)
            val payload = byteArrayOf(0xF4.toByte(), 0x57.toByte(), 0x01.toByte(), 0x00.toByte())
            val req = payload + checksum8192(payload)

            while (running && port != null) {
                try {
                    val resp = sendRead(req, 110)
                    // Ищем начало ответа ЭБУ: заголовок 0xF4 и байт Mode 0x01
                    val replyStart = findAldlReply(resp, req.size)
                    if (replyStart != -1) {
                        val data = resp.copyOfRange(replyStart, resp.size)
                        parseAldl(data)
                    } else {
                        updateData("Нет ответа от ЭБУ (проверьте зажигание)")
                    }
                    Thread.sleep(150)
                } catch (e: Exception) {
                    log("Ошибка опроса: ${e.message}")
                    Thread.sleep(500)
                }
            }
        }.start()
    }

    // Отсекаем эхо нашего запроса и ищем реальный заголовок ответа от блока (0xF4, <длина>, 0x01)
    private fun findAldlReply(resp: ByteArray, minOffset: Int): Int {
        if (resp.size < minOffset + 10) return -1
        for (i in minOffset until resp.size - 3) {
            if ((resp[i].toInt() and 0xFF) == 0xF4 && (resp[i + 2].toInt() and 0xFF) == 0x01) {
                return i
            }
        }
        return -1
    }

    private fun parseAldl(d: ByteArray) {
        if (d.size < 25) return
        val coolantRaw = d[7].toInt() and 0xFF
        val tempC = coolantRaw * 0.75 - 40.0
        val rpm = (d[11].toInt() and 0xFF) * 25
        val volt = (d[17].toInt() and 0xFF) / 10.0
        val speed = d[12].toInt() and 0xFF

        val text = String.format(
            "ОЖ: %.1f °C | Обороты: %d об/мин\nНапряжение: %.1f В | Скорость: %d км/ч",
            tempC, rpm, volt, speed
        )
        updateData(text)
    }

    private fun scanBus() {
        val wasRunning = running
        running = false
        Thread {
            try {
                Thread.sleep(200)
                log("=== Поиск на 8192 бод (ALDL) ===")
                port?.setParameters(8192, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                for (id in listOf(0xF4, 0xF5, 0xF7, 0xFA, 0x10, 0x20, 0x58)) {
                    val p = byteArrayOf(id.toByte(), 0x56.toByte(), 0x01.toByte())
                    val req = p + checksum8192(p)
                    val r = sendRead(req, 120)
                    if (r.size > req.size) {
                        val ans = r.copyOfRange(req.size, r.size)
                        log("8192 ID 0x%02X -> %s".format(id, ans.joinToString(" ") { "%02X".format(it) }))
                    }
                }

                log("=== Поиск 10400 бод (KWP2000 Fast Init) ===")
                port?.setParameters(10400, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                for (target in listOf(0x10, 0x18, 0x28, 0x33, 0x58)) {
                    // Fast Init: 25мс в 0, 25мс в 1
                    port?.setBreak(true)
                    Thread.sleep(25)
                    port?.setBreak(false)
                    Thread.sleep(25)

                    val kPayload = byteArrayOf(0x81.toByte(), target.toByte(), 0xF1.toByte(), 0x81.toByte())
                    val kReq = kPayload + checksumKwp(kPayload)
                    val r = sendRead(kReq, 150)
                    if (r.size > kReq.size) {
                        val ans = r.copyOfRange(kReq.size, r.size)
                        log("KWP 0x%02X -> %s".format(target, ans.joinToString(" ") { "%02X".format(it) }))
                    }
                }

                log("=== Сканирование завершено ===")
                port?.setParameters(8192, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                if (wasRunning) {
                    startPolling()
                }
            } catch (e: Exception) {
                log("Ошибка сканирования: ${e.message}")
            }
        }.start()
    }

    private fun updateData(text: String) {
        runOnUiThread {
            tvData.text = text
}
}
private fun log(msg: String) {
runOnUiThread {
tvLog.append("$msg\n")
svLog.post { svLog.fullScroll(ScrollView.FOCUS_DOWN) }
}
}
}
