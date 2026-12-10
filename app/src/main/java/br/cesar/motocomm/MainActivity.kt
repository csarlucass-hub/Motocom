package br.cesar.motocomm

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.text.InputFilter
import android.text.InputType
import android.widget.EditText
import android.widget.RadioButton
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

@SuppressLint("MissingPermission", "SetTextI18n")
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var statusText: TextView
    private lateinit var levelBar: ProgressBar
    private lateinit var levelText: TextView
    private lateinit var muteButton: Button
    private lateinit var filterText: TextView
    private lateinit var codeText: TextView
    private lateinit var batteryButton: Button
    private lateinit var hostButton: Button
    private lateinit var joinButton: Button

    /** Modo de conexão escolhido: Wi-Fi Direct (padrão) ou Bluetooth. */
    private val mode: String
        get() = if (Build.VERSION.SDK_INT >= 29) prefs.getString("modo", IntercomService.MODE_WIFI)!!
        else IntercomService.MODE_BT

    /** Código de 6 dígitos deste celular quando ele é o piloto (gerado uma vez). */
    private val myCode: String
        get() {
            val saved = prefs.getString("meuCodigo", null)
            if (saved != null && saved.length == 6) return saved
            val fresh = (100000 + java.util.Random().nextInt(900000)).toString()
            prefs.edit().putString("meuCodigo", fresh).apply()
            return fresh
        }

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 150)
        }
    }

    private val adapter: BluetoothAdapter?
        get() = getSystemService(BluetoothManager::class.java)?.adapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        title = "MotoComm v${IntercomService.VERSION}"
        prefs = getSharedPreferences("motocomm", MODE_PRIVATE)

        statusText = findViewById(R.id.status)
        levelBar = findViewById(R.id.level)
        levelText = findViewById(R.id.levelText)
        muteButton = findViewById(R.id.btnMute)
        filterText = findViewById(R.id.filterText)
        levelBar.max = 2000

        codeText = findViewById(R.id.codeText)
        batteryButton = findViewById(R.id.btnBattery)
        hostButton = findViewById(R.id.btnHost)
        joinButton = findViewById(R.id.btnJoin)

        findViewById<Button>(R.id.btnTest).setOnClickListener {
            if (IntercomService.connected) {
                IntercomService.testToneFrames = 50 // 1 segundo
                Toast.makeText(this, "Bipe enviado: o outro deve ouvir no fone", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Conecte os celulares primeiro", Toast.LENGTH_SHORT).show()
            }
        }

        // Escolha do modo de conexão
        val rbWifi = findViewById<RadioButton>(R.id.rbWifi)
        val rbBt = findViewById<RadioButton>(R.id.rbBt)
        if (Build.VERSION.SDK_INT < 29) {
            rbWifi.isEnabled = false
            rbWifi.text = "Wi-Fi Direct (precisa de Android 10+)"
        }
        if (mode == IntercomService.MODE_WIFI) rbWifi.isChecked = true else rbBt.isChecked = true
        rbWifi.setOnCheckedChangeListener { _, checked ->
            if (checked) { prefs.edit().putString("modo", IntercomService.MODE_WIFI).apply(); updateModeUi() }
        }
        rbBt.setOnCheckedChangeListener { _, checked ->
            if (checked) { prefs.edit().putString("modo", IntercomService.MODE_BT).apply(); updateModeUi() }
        }
        updateModeUi()

        batteryButton.setOnClickListener { askBatteryExemption() }

        hostButton.setOnClickListener {
            if (!ready()) return@setOnClickListener
            if (mode == IntercomService.MODE_WIFI) startIntercom(IntercomService.ACTION_HOST, null, myCode)
            else startIntercom(IntercomService.ACTION_HOST, null, null)
        }
        joinButton.setOnClickListener {
            if (!ready()) return@setOnClickListener
            if (mode == IntercomService.MODE_WIFI) askCodeAndJoin() else chooseDevice()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            startService(Intent(this, IntercomService::class.java).setAction(IntercomService.ACTION_STOP))
        }
        muteButton.setOnClickListener {
            IntercomService.micMuted = !IntercomService.micMuted
            refresh()
        }
        findViewById<Button>(R.id.btnPair).setOnClickListener {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }

        // Filtro de vento / sensibilidade
        val seek = findViewById<SeekBar>(R.id.filter)
        seek.progress = prefs.getInt("filtro2", 10)
        applyFilter(seek.progress)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = applyFilter(p)
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {
                prefs.edit().putInt("filtro2", s?.progress ?: 10).apply()
            }
        })

        // Modo econômico
        val economy = findViewById<CheckBox>(R.id.economy)
        economy.isChecked = prefs.getBoolean("economico", false)
        IntercomService.economyMode = economy.isChecked
        economy.setOnCheckedChangeListener { _, checked ->
            IntercomService.economyMode = checked
            prefs.edit().putBoolean("economico", checked).apply()
            if (IntercomService.running) {
                Toast.makeText(this, "Vale na próxima conexão", Toast.LENGTH_SHORT).show()
            }
        }

        buildEqualizerSection(economy.parent as LinearLayout, economy)

        askPermissions()
    }

    // ---------------------------------------------------------------- equalizador

    private fun buildEqualizerSection(column: LinearLayout, after: android.view.View) {
        val density = resources.displayMetrics.density
        var index = column.indexOfChild(after) + 1

        fun add(v: android.view.View, topDp: Int = 0) {
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (topDp * density).toInt() }
            column.addView(v, index++, lp)
        }

        fun label(text: String, size: Float = 16f, color: Int = Color.WHITE) = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
        }

        // Microfone sempre aberto
        val alwaysOpen = CheckBox(this).apply {
            text = "Microfone sempre aberto (sem filtro de vento)"
            textSize = 15f
            setTextColor(Color.WHITE)
            buttonTintList = ColorStateList.valueOf(Color.WHITE)
            isChecked = prefs.getBoolean("sempreAberto", false)
            IntercomService.alwaysOpen = isChecked
            setOnCheckedChangeListener { _, c ->
                IntercomService.alwaysOpen = c
                prefs.edit().putBoolean("sempreAberto", c).apply()
            }
        }
        add(alwaysOpen, 8)

        add(label("🎚 Equalizador", 22f), 24)
        add(label("Ajusta o som que VOCÊ escuta. Cada celular tem o seu.", 12f, Color.rgb(154, 164, 174)))

        // nome, chave, mínimo dB, máximo dB, padrão
        data class Ctrl(val name: String, val key: String, val min: Int, val max: Int, val def: Int, val onChange: (Int) -> Unit)
        val controls = listOf(
            Ctrl("Graves", "eqGraves", -12, 12, 0) { IntercomService.eqBass = it },
            Ctrl("Médios (voz)", "eqMedios", -12, 12, 3) { IntercomService.eqMid = it },
            Ctrl("Agudos", "eqAgudos", -12, 12, 0) { IntercomService.eqTreble = it },
            Ctrl("Volume extra", "eqVolume", 0, 18, 0) { IntercomService.eqVolume = it },
            Ctrl("Ganho do MEU microfone", "micGanho", -6, 18, 0) {
                IntercomService.micGain = Math.pow(10.0, it / 20.0)
            }
        )
        val seeks = mutableListOf<Pair<SeekBar, Ctrl>>()
        for (c in controls) {
            val title = label("")
            val bar = SeekBar(this).apply { max = c.max - c.min }
            fun show(db: Int) {
                title.text = "${c.name}: ${if (db > 0) "+" else ""}$db dB"
            }
            val saved = prefs.getInt(c.key, c.def).coerceIn(c.min, c.max)
            bar.progress = saved - c.min
            show(saved)
            c.onChange(saved)
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val db = p + c.min
                    show(db)
                    c.onChange(db)
                    IntercomService.eqVersion++
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    prefs.edit().putInt(c.key, (sb?.progress ?: 0) + c.min).apply()
                }
            })
            add(title, 12)
            add(bar)
            seeks += bar to c
        }
        IntercomService.eqVersion++

        val reset = Button(this).apply {
            text = "Zerar equalizador"
            setOnClickListener {
                for ((bar, c) in seeks) {
                    bar.progress = c.def - c.min
                    prefs.edit().putInt(c.key, c.def).apply()
                }
            }
        }
        add(reset, 12)
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
        updateBatteryUi()
    }

    // ---------------------------------------------------------------- modo, código e bateria

    private fun updateModeUi() {
        if (mode == IntercomService.MODE_WIFI) {
            codeText.text = "Seu código de piloto: ${IntercomService.formatCode(myCode)}\n" +
                "Wi-Fi ligado nos dois (não precisa de internet nem roteador)."
            hostButton.text = "PILOTO: AGUARDAR"
            joinButton.text = "GARUPA: CONECTAR COM CÓDIGO"
        } else {
            codeText.text = "Modo Bluetooth: pareie os dois celulares nas configurações do Bluetooth."
            hostButton.text = "AGUARDAR CONEXÃO"
            joinButton.text = "CONECTAR AO OUTRO CELULAR"
        }
    }

    private fun askCodeAndJoin() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            hint = "6 dígitos"
            textSize = 28f
            setText(prefs.getString("codigoPiloto", ""))
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Código do piloto")
            .setMessage("Digite o código que aparece no celular do piloto (só na primeira vez).")
            .setView(input)
            .setPositiveButton("Conectar") { _, _ ->
                val code = input.text.toString().filter { it.isDigit() }
                if (code.length != 6) {
                    Toast.makeText(this, "O código tem 6 dígitos", Toast.LENGTH_LONG).show()
                } else {
                    prefs.edit().putString("codigoPiloto", code).apply()
                    startIntercom(IntercomService.ACTION_JOIN, null, code)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun isBatteryExempt(): Boolean =
        getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

    private fun updateBatteryUi() {
        batteryButton.text = if (isBatteryExempt()) "✅ Otimização de bateria desligada"
        else "⚠ Otimização de bateria LIGADA: toque para desligar"
    }

    @SuppressLint("BatteryLife")
    private fun askBatteryExemption() {
        if (isBatteryExempt()) {
            Toast.makeText(this, "Já está desligada", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun applyFilter(progress: Int) {
        IntercomService.gateThreshold = 40 + progress * 12
        filterText.text = "Filtro de vento/ruído: $progress%"
    }

    private var lastReceived = 0L
    private var lastReceivedChange = 0L

    private fun refresh() {
        val rx = IntercomService.receivedFrames
        val now = System.currentTimeMillis()
        if (rx != lastReceived) { lastReceived = rx; lastReceivedChange = now }
        val receiving = IntercomService.connected && now - lastReceivedChange < 700

        statusText.text = IntercomService.status
        statusText.setTextColor(
            when {
                IntercomService.connected -> Color.rgb(80, 220, 120)
                IntercomService.running -> Color.rgb(255, 200, 60)
                else -> Color.LTGRAY
            }
        )
        levelBar.progress = IntercomService.micLevel.coerceAtMost(levelBar.max)
        levelBar.secondaryProgress = IntercomService.gateThreshold.coerceAtMost(levelBar.max)
        levelText.text = when {
            IntercomService.micMuted -> "🔇 Microfone no mudo"
            !IntercomService.connected -> "Microfone: aguardando conexão"
            IntercomService.transmitting -> "🎙 Transmitindo sua voz"
            else -> "Silêncio (filtro fechado)"
        } + "   [voz ${IntercomService.micLevel} / filtro ${IntercomService.gateThreshold}]" +
            if (IntercomService.connected) {
                "\n🔈 Som saindo por: ${IntercomService.audioRoute}" +
                "\nMic: ${IntercomService.micSource}  ·  " +
                    (if (receiving) "🔊 Recebendo voz do outro" else "Sem som chegando do outro") +
                    "\n⏱ Atraso estimado: ~${IntercomService.rttMs / 2 + IntercomService.playbackDelayMs + 60} ms" +
                    "  (ida+volta ${IntercomService.rttMs} ms · descartes ${IntercomService.droppedFrames})"
            } else ""
        muteButton.text = if (IntercomService.micMuted) "TIRAR DO MUDO" else "MUDO"
    }

    // ---------------------------------------------------------------- permissões e Bluetooth

    private fun neededPermissions(): List<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) list += Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT >= 33) {
            list += Manifest.permission.POST_NOTIFICATIONS
            list += Manifest.permission.NEARBY_WIFI_DEVICES // Wi-Fi Direct (Android 13+)
        } else if (Build.VERSION.SDK_INT >= 29) {
            list += Manifest.permission.ACCESS_FINE_LOCATION // Wi-Fi Direct (Android 10 a 12)
        }
        return list
    }

    private fun missingPermissions() =
        neededPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    private fun askPermissions() {
        val missing = missingPermissions()
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    private fun ready(): Boolean {
        val missing = missingPermissions().filter { it != Manifest.permission.POST_NOTIFICATIONS }
        if (missing.isNotEmpty()) {
            Toast.makeText(this, "Libere microfone e dispositivos por perto para o app funcionar", Toast.LENGTH_LONG).show()
            askPermissions()
            return false
        }
        if (mode == IntercomService.MODE_WIFI) {
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            if (wifi != null && !wifi.isWifiEnabled) {
                Toast.makeText(this, "Ligue o Wi-Fi (não precisa conectar em nenhuma rede)", Toast.LENGTH_LONG).show()
                if (Build.VERSION.SDK_INT >= 29) startActivity(Intent(Settings.Panel.ACTION_WIFI))
                return false
            }
            return true
        }
        val a = adapter
        if (a == null) {
            Toast.makeText(this, "Este celular não tem Bluetooth", Toast.LENGTH_LONG).show()
            return false
        }
        if (!a.isEnabled) {
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return false
        }
        return true
    }

    private fun chooseDevice() {
        val bonded = adapter?.bondedDevices?.toList().orEmpty()
        val phones = bonded.filter { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE }
        val list = phones.ifEmpty { bonded }
        if (list.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Nenhum celular pareado")
                .setMessage("Pareie os dois celulares uma vez nas configurações de Bluetooth e volte aqui.")
                .setPositiveButton("Abrir Bluetooth") { _, _ ->
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        val last = prefs.getString("ultimo", null)
        val sorted = list.sortedByDescending { it.address == last }
        val names = sorted.map { d ->
            (d.name ?: d.address) + if (d.address == last) "  (último usado)" else ""
        }
        AlertDialog.Builder(this)
            .setTitle("Escolha o outro celular")
            .setItems(names.toTypedArray()) { _, i ->
                val address = sorted[i].address
                prefs.edit().putString("ultimo", address).apply()
                startIntercom(IntercomService.ACTION_JOIN, address, null)
            }
            .show()
    }

    private fun startIntercom(action: String, address: String?, code: String?) {
        val i = Intent(this, IntercomService::class.java).setAction(action)
        i.putExtra(IntercomService.EXTRA_MODE, mode)
        if (address != null) i.putExtra(IntercomService.EXTRA_ADDRESS, address)
        if (code != null) i.putExtra(IntercomService.EXTRA_CODE, code)
        startForegroundService(i)
    }
}
