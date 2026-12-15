package ru.omoda.autopilot

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.Executors

/** Тестовый климат: непроверенные ID, монитор изменений и поиск ID. Ничего отсюда не переносится в обычный экран без проверки. */
class ClimateTestActivity : Activity() {
    private val apk = "/system/priv-app/CarService/CarService.apk"
    private val loader by lazy { dalvik.system.PathClassLoader(apk, ClassLoader.getSystemClassLoader()) }
    private val worker = Executors.newCachedThreadPool()
    private var link: Link? = null
    private var scanView: TextView? = null
    @Volatile private var monitoring = false
    private val monLog = ArrayDeque<String>()
    private val screenLog = ArrayDeque<String>()

    private class Link(
        val prop: Any,
        val getProp: Method,
        val setProp: Method,
        val cpvCtor: Constructor<*>,
        val getValue: Method,
        val getStatus: Method
    )

    @Volatile private var writeEnabled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        root.addView(TextView(this).apply { text = "Состояние климата"; textSize = 22f })
        // Текущее состояние: обновляется каждые 2 секунды, только чтение
        stateView = TextView(this).apply { textSize = 16f; text = "читаю..." }
        root.addView(stateView)
        root.addView(button("МОНИТОР (жмите кнопку на штатной панели)") { toggleMonitor() })
        root.addView(button("МОНИТОР: только стекло и зеркала") { toggleMonitor(Regex("DEFROST|MIRROR|ERM|REAR_VIEW|WINDSHIELD", RegexOption.IGNORE_CASE)) })
        root.addView(button("ТЕСТ: питание + диагностика (прогнать дважды)") { testPower() })
        root.addView(button("ДАМП: carrepair (ОЖ/температура)") { dumpPackage("com.mega.carrepair", omodaTempRegex, "omoda_carrepair.txt") })
        root.addView(button("ДАМП: engineeringmode (ОЖ/температура)") { dumpPackage("com.mega.engineeringmode", omodaTempRegex, "omoda_engmode.txt") })
        root.addView(button("ДАМП: Driving+VehicleBody (CarService)") { dumpDomains("/system/priv-app/CarService/CarService.apk", "omoda_driving_body.txt") })
        root.addView(button("СПИСОК СВОЙСТВ МАШИНЫ В ФАЙЛ (только чтение)") {
            worker.execute {
                val text = CarProps.registryDump() + "\n--- getPropertyList ---\n" + CarProps.propertyList()
                val f = java.io.File("/sdcard/Download/omoda_props.txt")
                f.writeText(text)
                setScan("список свойств записан: ${f.path} (${text.length} символов)")
            }
        })
        root.addView(button("ДАМП ЭКРАНА (службы доступности, только чтение)") {
            worker.execute {
                val svc = LpA11y.instance
                val text = if (svc == null) "служба доступности не подключена" else svc.dumpWindows()
                java.io.File("/sdcard/Download/omoda_a11y.txt").writeText(text)
                setScan("дамп экрана записан: omoda_a11y.txt (${text.length} симв.)")
            }
        })
        root.addView(button("КОНФИГ КОМПЛЕКТАЦИИ: УРОВНИ И ЗОНЫ (только чтение)") {
            worker.execute {
                val cfg = intArrayOf(
                    856687103, 856687104, 856686641, 856686699, 856686939, 856687453,
                    856687135, 856687226, 856687240, 856687242
                )
                val sb = StringBuilder()
                for (id in cfg) sb.append("$id (0x${Integer.toHexString(id)}) = ${CarProps.get(id, 0)} статус=${CarProps.status(id, 0)}\n")
                java.io.File("/sdcard/Download/omoda_config_gears.txt").writeText(sb.toString())
                setScan("конфиг комплектации записан: omoda_config_gears.txt")
            }
        })
        root.addView(button("ОСТАНОВИТЬ МОНИТОР") {
            monitoring = false
            setScan("Монитор остановлен")
        })
        scanView = TextView(this).apply { textSize = 15f; text = "" }
        root.addView(scanView)
        setContentView(ScrollView(this).apply { addView(root) })
        stateHandler.post(statePoll)
    }

    private lateinit var stateView: TextView
    private val stateHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Что сейчас читает машина по основным устройствам. «нет чтения» — машина не отдаёт значение. */
    private val stateItems = listOf(
        Triple("Подогрев водителя", CarIds.SEAT_HEAT_DRV, 16),
        Triple("Подогрев пассажира", CarIds.SEAT_HEAT_PASS, 64),
        Triple("Подогрев задний левый", CarIds.SEAT_HEAT_RL, 256),
        Triple("Подогрев задний правый", CarIds.SEAT_HEAT_RR, 1024),
        Triple("Вентиляция водителя", CarIds.SEAT_VENT_DRV, 16),
        Triple("Вентиляция пассажира", CarIds.SEAT_VENT_PASS, 64),
        Triple("Обогрев руля", CarIds.STEER_HEAT, 1024),
        Triple("Заднее стекло", CarIds.REAR_DEFROST, 1024),
        Triple("Кондиционер A/C", CarIds.AC, 1024),
        Triple("SYNC", CarIds.SYNC, 1024),
        Triple("Лобовой запрос обдува", CarIds.FRONT_DEFROST, 0),
        Triple("Стандартный HVAC: водитель (зона 1)", CarIds.HVAC_SEAT_TEMPERATURE, 1),
        Triple("Стандартный HVAC: пассажир (зона 4)", CarIds.HVAC_SEAT_TEMPERATURE, 4),
        Triple("Быстрый прогрев ID_AC_FAST_HEAT (зона 0)", 33554521, 0),
        Triple("Быстрый прогрев ID_AC_FAST_HEAT (зона 1024)", 33554521, 1024),
        Triple("Вентиляция водителя ID_SEAT_VENT_FRONTLEFT", 33554573, 16),
        Triple("RDSignal AC_FAST_HEAT (кнопка дока, 0x6E000052)", 1845493842, 0),
        Triple("Signal FRONT_GLASS_HEAT (0x67000062)", CarIds.SIG_FRONT_GLASS_HEAT, 0),
        Triple("Signal FRONT_GLASS_HEAT (зона 1024)", CarIds.SIG_FRONT_GLASS_HEAT, 1024),
        Triple("Signal SEAT_HEAT_FRONT_LEFT_REQUEST", CarIds.SIG_SEAT_HEAT_FRONT_LEFT_REQUEST, 0),
        Triple("Signal STEERING_HEAT_REQUEST", CarIds.SIG_STEERING_HEAT_REQUEST, 0),
        Triple("Signal SHU подогрев водителя", CarIds.SIG_SHU_SEAT_HEAT_FRONT_LEFT, 0),
        Triple("Signal SHU подогрев пассажира", CarIds.SIG_SHU_SEAT_HEAT_FRONT_RIGHT, 0),
        Triple("Signal SHU вентиляция водителя", 1728053435, 0),
        Triple("Signal SHU вентиляция пассажира", 1728053436, 0),
        Triple("Signal SEAT_VENT_FRONT_LEFT_REQUEST", CarIds.SIG_SEAT_VENT_FRONT_LEFT_REQUEST, 0)
    )

    private val statePoll = object : Runnable {
        override fun run() {
            worker.execute {
                val text = stateItems.joinToString("\n") { (name, id, area) ->
                    val v = CarProps.get(id, area)
                    val st = CarProps.status(id, area)
                    // Печатаем и класс значения: SHU может отдавать составной объект, а не число
                    "$name: ${v?.toString() ?: "нет чтения"} [st=$st ${v?.javaClass?.simpleName ?: "-"}]"
                }
                runOnUiThread { stateView.text = text }
            }
            stateHandler.postDelayed(this, 2000L)
        }
    }

    override fun onResume() {
        super.onResume()
        stateHandler.removeCallbacks(statePoll)
        stateHandler.post(statePoll)
    }

    override fun onPause() {
        // Уходя с экрана, останавливаем монитор и опрос состояния: ничего не должно работать в фоне
        monitoring = false
        stateHandler.removeCallbacks(statePoll)
        super.onPause()
    }

    override fun onDestroy() {
        stateHandler.removeCallbacksAndMessages(null)
        monitoring = false
        worker.shutdownNow()
        super.onDestroy()
    }

    /** Полный дамп доменов Driving и VehicleBody, включая вложенные классы (только чтение). */
    private fun dumpDomains(apkPath: String, outName: String) {
        worker.execute {
            try {
                val cl = dalvik.system.PathClassLoader(apkPath, ClassLoader.getSystemClassLoader())
                val sb = StringBuilder()
                fun dumpClass(c: Class<*>) {
                    sb.append("== ").append(c.name).append('\n')
                    for (f in c.declaredFields) {
                        if (!Modifier.isStatic(f.modifiers)) continue
                        f.isAccessible = true
                        val v = try { f.get(null) } catch (e: Throwable) { "?" }
                        sb.append(f.name).append(" = ").append(v).append('\n')
                    }
                }
                for (cn in listOf("mega.car.config.Driving", "mega.car.config.VehicleBody")) {
                    dumpClass(Class.forName(cn, false, cl))
                }
                @Suppress("DEPRECATION")
                val df = dalvik.system.DexFile(apkPath)
                val inner = java.util.Collections.list(df.entries())
                    .filter { it.startsWith("mega.car.config.Driving$") || it.startsWith("mega.car.config.VehicleBody$") }
                df.close()
                for (n in inner) {
                    val c = try { Class.forName(n, false, cl) } catch (e: Throwable) { continue }
                    dumpClass(c)
                }
                val file = java.io.File("/sdcard/Download/$outName")
                file.writeText(sb.toString())
                setScan("дамп готов: ${file.path}, вложенных классов ${inner.size}")
            } catch (e: Throwable) {
                setScan("ошибка дампа: $e")
            }
        }
    }

    private val omodaTempRegex = Regex("TEMP|COOLANT|WATER|ECT|ENG_|ENGINE|OIL", RegexOption.IGNORE_CASE)

    /** Питание: 4 чтения 12 В, ГУ и зажигание, плюс диагностика 150995023 (только чтение). Файл дописывается: прогнать дважды. */
    private fun testPower() {
        worker.execute {
            val ids = intArrayOf(
                67108902,   // Driving.ID_DRIVER_INFO_STS_LOW_BATTERY_VOLT
                83886083,   // ID_EP_LV_BATT_VOL
                754974728,  // IPC_POWER_VOLTAGE
                67108891,   // Driving.ID_DRIVER_INFO_STS_VEH_POWER
                150995023   // VehicleBody.ID_VEHICLE_DIAGNOSIS_NOTIFICATION (не трогать 150995022)
            )
            val out = StringBuilder("--- ${System.currentTimeMillis()}\n")
            for (id in ids) out.append("$id = ${CarProps.get(id, 0)} st=${CarProps.status(id, 0)}\n")
            val file = java.io.File("/sdcard/Download/omoda_power_test.txt")
            file.appendText(out.toString())
            setScan("питание записано, файл ${file.path}")
        }
    }

    /** Дамп статических int-полей классов приложения по регулярке имён полей (только чтение). */
    private fun dumpPackage(pkg: String, filter: Regex, outName: String) {
        worker.execute {
            try {
                val apk = packageManager.getApplicationInfo(pkg, 0).sourceDir
                val cl = dalvik.system.PathClassLoader(apk, ClassLoader.getSystemClassLoader())
                @Suppress("DEPRECATION")
                val df = dalvik.system.DexFile(apk)
                val names = java.util.Collections.list(df.entries())
                df.close()
                val sb = StringBuilder("== $pkg\n")
                var hits = 0
                for (n in names) {
                    val c = try { Class.forName(n, false, cl) } catch (e: Throwable) { continue }
                    for (f in c.declaredFields) {
                        if (!Modifier.isStatic(f.modifiers) || f.type != Int::class.javaPrimitiveType) continue
                        if (!filter.containsMatchIn(f.name)) continue
                        f.isAccessible = true
                        sb.append(n).append('.').append(f.name).append(" = ").append(f.getInt(null)).append('\n')
                        hits++
                    }
                }
                val file = java.io.File("/sdcard/Download/$outName")
                file.writeText(sb.toString())
                setScan("дамп $pkg: совпадений $hits, файл ${file.path}")
            } catch (e: Throwable) {
                setScan("ошибка дампа $pkg: $e")
            }
        }
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 16f
            setOnClickListener { onClick() }
        }

    private fun setScan(msg: String) {
        runOnUiThread { scanView?.text = msg }
    }

    /**
     * Запись без автовозврата: читаем исходное значение и статус, запоминаем исходное, пишем новое,
     * читаем обратно. Вернуть можно кнопкой «Вернуть исходное». Прочитанное значение — не доказательство реакции машины.
     */
    private fun write(id: Int, area: Int, v: Any) {
        if (!writeEnabled) {
            setScan("запись выключена: нажмите «ЗАПИСЬ: ВЫКЛ», чтобы разрешить")
            return
        }
        worker.execute {
            try {
                val l = link ?: connect().also { link = it }
                val before = l.getProp.invoke(l.prop, id, area)
                if (before == null || (l.getStatus.invoke(before) as Int) != 0) {
                    setScan("Запись отменена: свойство недоступно (id=$id, зона=$area)")
                    return@execute
                }
                val old = l.getValue.invoke(before)
                if (old != null) {
                    synchronized(savedOld) { savedOld.putIfAbsent("$id/$area", Triple(id, area, old)) }
                }
                l.setProp.invoke(l.prop, l.cpvCtor.newInstance(id, area, v))
                Thread.sleep(1500)
                val seen = l.getProp.invoke(l.prop, id, area)?.let { l.getValue.invoke(it) }
                setScan("записано $v (id=$id, зона=$area), прочитано обратно: $seen, исходное: $old")
            } catch (e: Throwable) {
                link = null
                setScan("ошибка записи: ${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}: ${e.cause?.message ?: e.message}")
            }
        }
    }

    /** Только чтение: снимок всех int-свойств в диапазонах, где могут быть обогревы. Ничего не пишет. */

    /** Все ID_ из классов mega.* в CarService, с именами (как у монитора). */

    private fun show(msg: String) {
        ClimateLog.line(msg)
        val text = synchronized(screenLog) {
            screenLog.addLast(msg)
            while (screenLog.size > 25) screenLog.removeFirst()
            screenLog.joinToString("\n")
        }
        setScan(text)
    }

    /** Показывает, какие ID климата меняются при нажатии на штатной панели. */
    private fun toggleMonitor(filter: Regex? = null) {
        if (monitoring) {
            monitoring = false
            setScan("Монитор остановлен")
            return
        }
        monitoring = true
        synchronized(monLog) { monLog.clear() }
        setScan("Монитор запущен: нажмите кнопку на штатной панели и ждите строку")
        worker.execute {
            val allNames = try {
                val cl = dalvik.system.PathClassLoader(apk, ClassLoader.getSystemClassLoader())
                @Suppress("DEPRECATION")
                val df = dalvik.system.DexFile(apk)
                val classNames = java.util.Collections.list(df.entries()).filter { it.startsWith("mega.") }
                df.close()
                classNames.filter { !it.contains("fuel", true) && !it.contains("network", true) }.flatMap { cn ->
                    try {
                        Class.forName(cn, false, cl).declaredFields
                            .filter {
                                Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType &&
                                    it.name.startsWith("ID_") && !it.name.contains("FUEL", true) && !it.name.contains("NETWORK", true) && !it.name.contains("EP_MOTOR_SPEED", true)
                            }
                            .map { f -> f.isAccessible = true; "${cn.removePrefix("mega.car.config.")}.${f.name}" to (f.get(null) as Int) }
                    } catch (e: Throwable) {
                        emptyList()
                    }
                }
            } catch (e: Throwable) {
                monitoring = false
                setScan("ошибка списка ID: $e")
                return@execute
            }
            val l = try {
                link ?: connect().also { link = it }
            } catch (e: Throwable) {
                monitoring = false
                setScan("нет связи с машиной: $e")
                return@execute
            }
            // Узкий режим: только имена, подходящие под фильтр
            val names = allNames.filter { filter == null || filter.containsMatchIn(it.first) }
            setScan("Свойств в мониторе: ${names.size}")
            // Все зоны, которые встречались в тестах: у передних сидений состояние может лежать в других зонах
            val areas = intArrayOf(0, 1, 2, 4, 8, 16, 32, 64, 80, 128, 256, 512, 1024)
            val last = HashMap<String, String>()
            var pass = 0
            while (monitoring) {
                pass++
                if (pass == 2) setScan("Базовый проход готов: можно нажимать штатную кнопку")
                for ((name, id) in names) {
                    for (a in areas) {
                        val cur = try {
                            val got = l.getProp.invoke(l.prop, id, a)
                            if (got == null) "null" else {
                                val st = l.getStatus.invoke(got) as Int
                                if (st != 0) "статус$st" else l.getValue.invoke(got).toString()
                            }
                        } catch (e: Throwable) {
                            "ошибка"
                        }
                        val prev = last["$id/$a"]
                        if (prev != null && prev != cur && cur != "ошибка") {
                            val text = synchronized(monLog) {
                                monLog.addFirst("$name зона=0x${Integer.toHexString(a)}: $prev → $cur")
                                while (monLog.size > 40) monLog.removeLast()
                                monLog.joinToString("\n")
                            }
                            setScan("МОНИТОР (жмите кнопку на штатной панели):\n$text")
                        }
                        last["$id/$a"] = cur
                    }
                }
                // Пауза между проходами: без неё монитор без остановки грузит службу машины и мешает записям
                Thread.sleep(1500)
            }
        }
    }

    /** Исходные значения до тестовых записей: для кнопки «вернуть исходное». Автовозврата нет. */
    private val savedOld = LinkedHashMap<String, Triple<Int, Int, Any>>()

    /** ServiceManager → mega.car.CarService (ICar) → getCarService(PROPERTY_SERVICE) → ICarProperty. */
    private fun connect(): Link {
        val cl = loader
        val mega = Class.forName("mega.car.MegaCar", true, cl)
        fun constStr(name: String): String =
            mega.getDeclaredField(name).also { it.isAccessible = true }.get(null).toString()
        val svc = constStr("CAR_SERVICE_BINDER_SERVICE_NAME")
        val propSvc = constStr("PROPERTY_SERVICE")
        val carBinder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, svc) as android.os.IBinder
        val iCar = Class.forName("mega.car.ICar\$Stub", true, cl)
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, carBinder)
        val propBinder = Class.forName("mega.car.ICar", true, cl)
            .getMethod("getCarService", String::class.java).invoke(iCar, propSvc) as android.os.IBinder
        val iProp = Class.forName("mega.car.hardware.property.ICarProperty", true, cl)
        val prop = Class.forName("mega.car.hardware.property.ICarProperty\$Stub", true, cl)
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, propBinder)!!
        val cpv = Class.forName("mega.car.hardware.CarPropertyValue", true, cl)
        return Link(
            prop = prop,
            getProp = iProp.getMethod("getProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType),
            setProp = iProp.getMethod("setProperty", cpv),
            cpvCtor = cpv.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Any::class.java),
            getValue = cpv.getMethod("getValue"),
            getStatus = cpv.getMethod("getStatus")
        )
    }
}
