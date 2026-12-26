package com.nubira.aldl

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.GridLayout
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
    private lateinit var tvHeaderTitle: TextView
    private lateinit var cardsGrid: GridLayout
    private lateinit var tvLog: TextView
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
        supportActionBar?.hide()

        val mainBg = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            setPadding(24, 36, 24, 24)
        }

        // Верхняя плашка статуса
        val topCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeCardBg("#161B22", "#30363D")
            setPadding(28, 22, 28, 22)
        }
        val titleApp = TextView(this).apply {
            text = "DAEWOO NUBIRA X20SED"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#58A6FF"))
        }
        tvStatus = TextView(this).apply {
            text = "● Адаптер FTDI не подключен"
            textSize = 14f
            setTextColor(Color.parseColor("#F85149"))
            setPadding(0, 6, 0, 0)
        }
        topCard.addView(titleApp)
        topCard.addView(tvStatus)
        mainBg.addView(topCard)

        // Панель кнопок управления
        val btnGrid = GridLayout(this).apply {
            columnCount = 2
            setPadding(0, 18, 0, 12)
        }

        fun addStyledBtn(label: String, bgHex: String, onClick: () -> Unit): Button {
            val btn = Button(this).apply {
                text = label
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                background = makeCardBg(bgHex, "#484F58")
                setPadding(16, 24, 16, 24)
                setOnClickListener { onClick() }
            }
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(8, 8, 8, 8)
            }
            btnGrid.addView(btn, lp)
            return btn
        }

        addStyledBtn("🔌 ПОДКЛЮЧИТЬ", "#1F6FEB") { connectUsb() }
        addStyledBtn("🚗 ДВИГАТЕЛЬ", "#238636") { startPolling("ENGINE") }
        addStyledBtn("⚙️ АКПП 4T40E", "#8957E5") { startPolling("AT") }
        addStyledBtn("🛞 БЛОК АБС", "#D29922") { startPolling("ABS") }
        addStyledBtn("⏹ СТОП ОПРОС", "#30363D") {
            running = false
            currentMode = "NONE"
            tvHeaderTitle.text = "Опрос остановлен"
            log("Опрос остановлен")
        }
        btnRec = addStyledBtn("⏺ ЛОГ: ВЫКЛ", "#21262D") { toggleRecording() }
                addStyledBtn("🗑 СБРОС ОШИБОК", "#B62324") { clearAllErrors() }

        mainBg.addView(btnGrid)

        // Заголовок активного раздела
        tvHeaderTitle = TextView(this).apply {
            text = "Нажмите «ПОДКЛЮЧИТЬ» и выберите блок"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#C9D1D9"))
            setPadding(8, 12, 8, 12)
        }
        mainBg.addView(tvHeaderTitle)

        // Прокручиваемая область с карточками датчиков
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val scrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        cardsGrid = GridLayout(this).apply {
            columnCount = 2
        }
        scrollContent.addView(cardsGrid)

        tvLog = TextView(this).apply {
            text = "Журнал событий:\n"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(12, 24, 12, 12)
        }
        scrollContent.addView(tvLog)
        scroll.addView(scrollContent)
        mainBg.addView(scroll)

        setContentView(mainBg)

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }
    }

    private fun makeCardBg(fillHex: String, strokeHex: String): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            setStroke(2, Color.parseColor(strokeHex))
            cornerRadius = 22f
        }
    }

    private fun renderCards(items: List<Triple<String, String, String>>) {
        runOnUiThread {
            cardsGrid.removeAllViews()
            for ((title, value, accentHex) in items) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = makeCardBg("#161B22", "#30363D")
                    setPadding(22, 18, 22, 18)
                }
                val tvT = TextView(this).apply {
                    text = title
                    textSize = 12f
                    setTextColor(Color.parseColor("#8B949E"))
                }
                val tvV = TextView(this).apply {
                    text = value
                    textSize = 18f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor(accentHex))
                    setPadding(0, 6, 0, 0)
                }
                card.addView(tvT)
                card.addView(tvV)

                val lp = GridLayout.LayoutParams().apply {
                    width = 0
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(8, 8, 8, 8)
                }
                cardsGrid.addView(card, lp)
            }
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
            btnRec.text = "⏹ ЗАПИСЬ ИДЁТ"
            btnRec.background = makeCardBg("#DA3633", "#F85149")
            log("Лог пишется в Download/${logFile?.name}")
        } else {
            btnRec.text = "⏺ ЛОГ: ВЫКЛ"
            btnRec.background = makeCardBg("#21262D", "#484F58")
            log("Лог сохранён")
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
            tvStatus.text = "● Адаптер FTDI не найден!"
            tvStatus.setTextColor(Color.parseColor("#F85149"))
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
            tvStatus.text = "● FTDI подключен (8192 8N1)"
            tvStatus.setTextColor(Color.parseColor("#3FB950"))
            log("Связь с адаптером установлена")
        } catch (e: Exception) {
            tvStatus.text = "● Ошибка: ${e.message}"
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

    private fun sendRead(req: ByteArray, waitMs: Long = 120): ByteArray {
        val p = port ?: return ByteArray(0)
        return try {
            p.purgeHwBuffers(true, true)
            p.write(req, 100)
            Thread.sleep(waitMs)
            val buf = ByteArray(512)
            val n = p.read(buf, 140)
            if (n > req.size) buf.copyOfRange(req.size, n) else ByteArray(0)
        } catch (e: Exception) {
            ByteArray(0)
        }
    }

    private fun findPacketFlexible(raw: ByteArray, expectedId: Int, minSize: Int): ByteArray? {
        if (raw.size < minSize) return null
        for (i in 0..(raw.size - minSize)) {
            val b0 = raw.get(i).toInt() and 0xFF
            val b2 = raw.get(i + 2).toInt() and 0xFF
            if (b0 == expectedId && b2 == 0x01) {
                return raw.copyOfRange(i, raw.size)
            }
        }
        return null
    }

    private fun silenceEngineForAT() {
        // Глушим фоновый обмен двигателя (0xF4) и АБС (0xF9) в общей линии M
        sendRead(buildAldlCmd(0xF4, 0x08), 45)
        Thread.sleep(25)
        sendRead(buildAldlCmd(0xF9, 0x08), 45)
        Thread.sleep(25)
    }
        private fun decodeDaewooErrors(b5: Int, b6: Int, b7: Int): String {
        if ((b5 or b6 or b7) == 0) return "НЕТ ОШИБОК"
        val list = mutableListOf<String>()
        // Байт 5 (основные датчики)
        if ((b5 and 0x01) != 0) list.add("13: Нет сигнала Лямбды")
        if ((b5 and 0x02) != 0) list.add("14: Высокая темп. ОЖ")
        if ((b5 and 0x04) != 0) list.add("15: Обрыв датчика ОЖ")
        if ((b5 and 0x08) != 0) list.add("21: Высокий сигнал ДПДЗ")
        if ((b5 and 0x10) != 0) list.add("22: Низкий сигнал ДПДЗ")
        if ((b5 and 0x20) != 0) list.add("23: Обрыв датчика воздуха")
        if ((b5 and 0x40) != 0) list.add("24: Нет сигнала скорости")
        if ((b5 and 0x80) != 0) list.add("25: Высокая темп. воздуха")
        // Байт 6 (ДАД, зажигание, смесь)
        if ((b6 and 0x01) != 0) list.add("33: Высокое давление ДАД")
        if ((b6 and 0x02) != 0) list.add("34: Низкое давление ДАД")
        if ((b6 and 0x04) != 0) list.add("35: Ошибка РХХ (холостой ход)")
        if ((b6 and 0x08) != 0) list.add("41: Ошибка катушки/ДПКВ")
        if ((b6 and 0x10) != 0) list.add("42: Ошибка УОЗ (зажигание)")
        if ((b6 and 0x20) != 0) list.add("43: Датчик детонации")
        if ((b6 and 0x40) != 0) list.add("44: Бедная смесь (Лямбда)")
        if ((b6 and 0x80) != 0) list.add("45: Богатая смесь (Лямбда)")
        // Байт 7 (питание, форсунки, ЭБУ)
        if ((b7 and 0x01) != 0) list.add("51: Ошибка ПЗУ (прошивки)")
        if ((b7 and 0x02) != 0) list.add("53: Высокое напряжение АКБ")
        if ((b7 and 0x04) != 0) list.add("54: Ошибка потенциометра CO")
        if ((b7 and 0x08) != 0) list.add("55: Неисправность ЭБУ")
        if ((b7 and 0x10) != 0) list.add("61: Клапан продувки адсорбера")
        if ((b7 and 0x20) != 0) list.add("62: Клапан ЕГР")
        if ((b7 and 0x40) != 0) list.add("63: Ошибка цепи форсунок")
        if ((b7 and 0x80) != 0) list.add("64: Обрыв цепи зажигания")
        return if (list.isEmpty()) "Код %02X %02X %02X".format(b5, b6, b7) else list.joinToString(", ")
    }
    private fun clearAllErrors() {
        if (port == null) {
            connectUsb()
            return
        }
        val wasRunning = running
        val prevMode = currentMode
        running = false

        thread {
            try {
                Thread.sleep(200)
                log("Отправка команды сброса ошибок (Mode 0x0A)...")
                // Очистка ошибок в ЭБУ двигателя (0xF4)
                sendRead(buildAldlCmd(0xF4, 0x0A), 120)
                Thread.sleep(60)
                // Очистка ошибок в АКПП 4T40E (0xFA)
                sendRead(buildAldlCmd(0xFA, 0x0A), 120)
                Thread.sleep(60)
                // Очистка ошибок в блоке АБС (0xF9)
                sendRead(buildAldlCmd(0xF9, 0x0A), 120)

                log("Ошибки во всех блоках (ЭБУ, АКПП, АБС) очищены!")
                runOnUiThread {
                    tvHeaderTitle.text = "Ошибки сброшены (Мотор / АКПП / АБС)"
                }
                Thread.sleep(1000)
                if (wasRunning && prevMode != "NONE") {
                    runOnUiThread { startPolling(prevMode) }
                }
            } catch (e: Exception) {
                log("Ошибка сброса: ${e.message}")
            }
        }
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

        runOnUiThread {
            tvHeaderTitle.text = when (mode) {
                "ENGINE" -> "ДВИГАТЕЛЬ X20SED (ПОЛНАЯ ТЕЛЕМЕТРИЯ)"
                "AT" -> "АКПП 4T40E (ДИАГНОСТИКА В РЕАЛЬНОМ ВРЕМЕНИ)"
                "ABS" -> "БЛОК АБС (ДАТЧИКИ КОЛЁС И ОШИБКИ)"
                else -> ""
            }
        }

        thread {
            var silenceCounter = 0
            while (running && port != null) {
                try {
                    when (currentMode) {
                        "ENGINE" -> {
                            val raw = sendRead(buildAldlCmd(0xF4, 0x01, 0x00), 115)
                            val d = findPacketFlexible(raw, 0xF4, 52)
                            if (d != null && (d.get(1).toInt() and 0xFF) == 0x92) {
                                fun b(idx: Int) = d.get(idx).toInt() and 0xFF
                                val hex = d.joinToString(" ") { "%02X".format(it) }
                                writeHexToFile("0xF4_ENG", hex)

                                val cool = b(11) * 0.75 - 40.0
                                val iat = b(12) * 0.75 - 40.0
                                val mapKpa = b(13) * 0.369 + 10.0
                                val volt = b(14) / 17.0
                                val tpsV = b(15) * 5.0 / 255.0
                                val tpsPct = ((b(15) - 25).coerceAtLeast(0) * 100) / 185
                                val rpm = b(16) * 25
                                val o2Mv = (b(17) * 4.42).toInt()
                                val speed = b(18)
                                val iacNow = b(22)
                                val rpmDes = (b(23) * 12.5).toInt()
                                val injMs = ((b(39) shl 8) or b(40)) / 256.0
                                val blm = b(44)
                                val fan1 = if ((b(49) and 0x20) != 0) "ВКЛ" else "ВЫКЛ"

                                val coolColor = if (cool > 101.0) "#F85149" else if (cool < 80.0) "#58A6FF" else "#3FB950"

                                renderCards(listOf(
                                    Triple("Температура ОЖ", "%.1f °C".format(cool), coolColor),
                                    Triple("Обороты (ХХ $rpmDes)", "$rpm об/м", "#58A6FF"),
                                    Triple("Бортсеть АКБ", "%.1f В".format(volt), if (volt < 12.8) "#F85149" else "#3FB950"),
                                    Triple("Скорость авто", "$speed км/ч", "#58A6FF"),
                                    Triple("Темп. воздуха (IAT)", "%.1f °C".format(iat), "#C9D1D9"),
                                    Triple("Давление ДАД (MAP)", "%.1f кПа".format(mapKpa), "#D2A8FF"),
                                    Triple("Дроссель (TPS)", "%.2f В ($tpsPct%%)".format(tpsV), "#79C0FF"),
                                    Triple("Лямбда-зонд (O2)", "$o2Mv мВ", "#FFA657"),
                                    Triple("Время впрыска", "%.2f мс".format(injMs), "#7EE787"),
                                    Triple("Шаги РХХ (IAC)", "$iacNow шаг.", "#C9D1D9"),
                                    Triple("Коррекция BLM", "$blm (128=идеал)", "#79C0FF"),
                                    Triple("Вентилятор ОЖ", fan1, if (fan1 == "ВКЛ") "#FFA657" else "#8B949E")
                                ))
                            }
                        }

                                                   "AT" -> {
                            val raw = sendRead(buildAldlCmd(0xFA, 0x01, 0x00), 120)
                            val rawHex = raw.joinToString(" ") { "%02X".format(it) }
                            val d = findPacketFlexible(raw, 0xFA, 24)
                            if (d != null) {
                                fun b(idx: Int) = d.get(idx).toInt() and 0xFF
                                val hex = d.joinToString(" ") { "%02X".format(it) }
                                writeHexToFile("0xFA_AT", hex)

                                val errByte = b(3) or b(4)
                                val voltAt = b(5) / 10.0
                                val atfTempC = b(6) * 0.75 - 40.0
                                val selByte = b(8)
                                val gearStr = when (selByte) {
                                    0x44 -> "P / N (Паркинг)"
                                    0x04 -> "R (Задний ход)"
                                    0x55 -> "D (Драйв)"
                                    0x33 -> "3 передача"
                                    0x22 -> "2 передача"
                                    0x11 -> "1 передача"
                                    else -> "Режим 0x%02X".format(selByte)
                                }
                                val turbRpm = (b(15) shl 8) or b(16)
                                val atfColor = if (atfTempC > 105.0) "#F85149" else if (atfTempC < 40.0) "#58A6FF" else "#3FB950"

                                renderCards(listOf(
                                    Triple("Температура масла ATF", "%.1f °C".format(atfTempC), atfColor),
                                    Triple("Положение селектора", gearStr, "#D2A8FF"),
                                    Triple("Обороты турбины", "$turbRpm об/м", "#58A6FF"),
                                    Triple("Питание блока АКПП", "%.1f В".format(voltAt), "#3FB950"),
                                    Triple("Коды ошибок АКПП", if (errByte == 0) "ОШИБОК НЕТ" else "КОД 0x%02X".format(errByte), if (errByte == 0) "#3FB950" else "#F85149"),
                                    Triple("Статус связи 4T40E", "АКТИВНА (0xFA)", "#3FB950")
                                ))
                            } else {
                                renderCards(listOf(
                                    Triple("Статус АКПП 4T40E", "Ожидание окна...", "#FFA657"),
                                    Triple("Сырой ответ шины", if (rawHex.isEmpty()) "Пусто" else rawHex.take(36), "#8B949E")
                                ))
                            }
                        }


                        "ABS" -> {
                            if (silenceCounter % 4 == 0) {
                                silenceEngineForAT()
                            }
                            silenceCounter++

                            val raw = sendRead(buildAldlCmd(0xF9, 0x01, 0x00), 120)
                            val d = findPacketFlexible(raw, 0xF9, 28)
                            if (d != null && (d.get(1).toInt() and 0xFF) == 0x72) {
                                fun b(idx: Int) = d.get(idx).toInt() and 0xFF
                                val hex = d.joinToString(" ") { "%02X".format(it) }
                                writeHexToFile("0xF9_ABS", hex)

                                val err1 = b(3); val err2 = b(4); val err3 = b(5)
                                val errStr = if ((err1 or err2 or err3) == 0) "ОШИБОК НЕТ" else "%02X %02X %02X".format(err1, err2, err3)
                                val wFL = b(14)
                                val wFR = b(15)
                                val wRL = b(16)
                                val wRR = b(17)
                                val vehSpd = b(18)
                                val voltAbs = b(26) / 10.0

                                renderCards(listOf(
                                    Triple("Переднее ЛЕВОЕ (ПЛ)", "$wFL км/ч", "#58A6FF"),
                                    Triple("Переднее ПРАВОЕ (ПП)", "$wFR км/ч", "#58A6FF"),
                                    Triple("Заднее ЛЕВОЕ (ЗЛ)", "$wRL км/ч", "#79C0FF"),
                                    Triple("Заднее ПРАВОЕ (ЗП)", "$wRR км/ч", "#79C0FF"),
                                    Triple("Расчётная скорость", "$vehSpd км/ч", "#3FB950"),
                                    Triple("Питание блока АБС", "%.1f В".format(voltAbs), "#C9D1D9"),
                                    Triple("Статус ошибок АБС", errStr, if (errStr.startsWith("ОШИБОК")) "#3FB950" else "#F85149")
                                ))
                            }
                        }
                    }
                    Thread.sleep(160)
                } catch (e: Exception) {
                    log("Err: ${e.message}")
                    Thread.sleep(350)
                }
            }
        }
    }

    private fun log(msg: String) {
        runOnUiThread {
            tvLog.append("$msg\n")
        }
    }

    override fun onDestroy() {
        running = false
        try { port?.close() } catch (e: Exception) {}
        try { unregisterReceiver(usbReceiver) } catch (e: Exception) {}
        super.onDestroy()
    }
}
