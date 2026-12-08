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

        // Botão de bipe de teste (logo abaixo de MUDO / DESLIGAR)
        val row = muteButton.parent as LinearLayout
        val column = row.parent as LinearLayout
        val density = resources.displayMetrics.density
        val testButton = Button(this).apply {
            text = "🔔 MANDAR BIPE DE TESTE"
            textSize = 18f
            backgroundTintList = ColorStateList.valueOf(Color.rgb(106, 27, 154))
            setOnClickListener {
                if (IntercomService.connected) {
                    IntercomService.testToneFrames = 50 // 1 segundo
                    Toast.makeText(this@MainActivity, "Bipe enviado: o outro deve ouvir no fone", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, "Conecte os celulares primeiro", Toast.LENGTH_SHORT).show()
                }
            }
        }
        column.addView(
            testButton, column.indexOfChild(row) + 1,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (72 * density).toInt()).apply {
                topMargin = (8 * density).toInt()
            }
        )

        findViewById<Button>(R.id.btnHost).setOnClickListener {
            if (ready()) startIntercom(IntercomService.ACTION_HOST, null)
        }
        findViewById<Button>(R.id.btnJoin).setOnClickListener {
            if (ready()) chooseDevice()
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
                "\nMic: ${IntercomService.micSource}  ·  " +
                    (if (receiving) "🔊 Recebendo voz do outro" else "Sem som chegando do outro") +
                    "\n⏱ Atraso estimado: ~${IntercomService.rttMs / 2 + IntercomService.playbackDelayMs + 60} ms" +
                    "  (BT ida+volta ${IntercomService.rttMs} ms · descartes ${IntercomService.droppedFrames})"
            } else ""
        muteButton.text = if (IntercomService.micMuted) "TIRAR DO MUDO" else "MUDO"
    }

    // ---------------------------------------------------------------- permissões e Bluetooth

    private fun neededPermissions(): List<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) list += Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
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
            Toast.makeText(this, "Libere Bluetooth e microfone para o app funcionar", Toast.LENGTH_LONG).show()
            askPermissions()
            return false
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
                startIntercom(IntercomService.ACTION_JOIN, address)
            }
            .show()
    }

    private fun startIntercom(action: String, address: String?) {
        val i = Intent(this, IntercomService::class.java).setAction(action)
        if (address != null) i.putExtra(IntercomService.EXTRA_ADDRESS, address)
        startForegroundService(i)
    }
}
