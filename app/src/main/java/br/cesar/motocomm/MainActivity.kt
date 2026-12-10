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
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Tela do NatyCom: três abas (Início, Equalizador, Ajustes).
 * Todo o trabalho de áudio e conexão fica no IntercomService; aqui só mostramos e ajustamos.
 */
@SuppressLint("MissingPermission", "SetTextI18n", "UseSwitchCompatOrMaterialCode")
class MainActivity : Activity() {

    companion object {
        private const val REQ_FILES = 10
        private const val REQ_CAPTURE = 11
        private val PINK = Color.rgb(255, 79, 154)
        private val MUTED = Color.rgb(161, 161, 170)
        private val TEXT = Color.rgb(245, 245, 247)
        private val RING_OFF = Color.rgb(58, 58, 68)
        private val AMBER = Color.rgb(255, 193, 7)
    }

    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 150)
        }
    }

    // Abas
    private lateinit var tabs: List<ScrollView>
    private lateinit var navs: List<TextView>

    // Início
    private lateinit var tvRole: TextView
    private lateinit var statusRing: LinearLayout
    private lateinit var ivRingIcon: ImageView
    private lateinit var tvBig: TextView
    private lateinit var tvBigSub: TextView
    private lateinit var chipMode: TextView
    private lateinit var chipAudio: TextView
    private lateinit var chipDelay: TextView
    private lateinit var tvStatus: TextView
    private lateinit var codeCard: View
    private lateinit var tvCode: TextView
    private lateinit var tvMic: TextView
    private lateinit var tvRx: TextView
    private lateinit var levelBar: ProgressBar
    private lateinit var tvMusic: TextView
    private lateinit var musicControls: View
    private lateinit var btnMusicStart: Button
    private lateinit var btnHost: Button
    private lateinit var btnJoin: Button
    private lateinit var btnStop: Button
    private lateinit var btnMute: Button
    private lateinit var tvDiag: TextView

    // Ajustes
    private lateinit var tvFilter: TextView
    private lateinit var seekFilter: SeekBar
    private lateinit var tvCalib: TextView
    private lateinit var btnCalibrate: Button
    private lateinit var btnBattery: Button
    private lateinit var tvAbout: TextView

    private var role = ""
    private var lastReceived = 0L
    private var lastReceivedChange = 0L

    private val adapter: BluetoothAdapter?
        get() = getSystemService(BluetoothManager::class.java)?.adapter

    /** Modo de conexão: Wi-Fi Direct (padrão) ou Bluetooth. */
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("motocomm", MODE_PRIVATE)

        tabs = listOf(findViewById(R.id.tabHome), findViewById(R.id.tabEq), findViewById(R.id.tabSettings))
        navs = listOf(findViewById(R.id.navHome), findViewById(R.id.navEq), findViewById(R.id.navSettings))
        navs.forEachIndexed { i, nav -> nav.setOnClickListener { showTab(i) } }
        showTab(0)

        setupHome()
        setupEqualizer()
        setupSettings()
        askPermissions()
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
        updateBatteryUi()
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun showTab(index: Int) {
        tabs.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
        navs.forEachIndexed { i, nav ->
            val color = if (i == index) PINK else MUTED
            nav.setTextColor(color)
            nav.compoundDrawableTintList = ColorStateList.valueOf(color)
        }
    }

    // ================================================================ Início

    private fun setupHome() {
        findViewById<TextView>(R.id.tvVersion).text = "Naty Comunicador · v${IntercomService.VERSION}"
        tvRole = findViewById(R.id.tvRole)
        statusRing = findViewById(R.id.statusRing)
        ivRingIcon = findViewById(R.id.ivRingIcon)
        tvBig = findViewById(R.id.tvBig)
        tvBigSub = findViewById(R.id.tvBigSub)
        chipMode = findViewById(R.id.chipMode)
        chipAudio = findViewById(R.id.chipAudio)
        chipDelay = findViewById(R.id.chipDelay)
        tvStatus = findViewById(R.id.tvStatus)
        codeCard = findViewById(R.id.codeCard)
        tvCode = findViewById(R.id.tvCode)
        tvMic = findViewById(R.id.tvMic)
        tvRx = findViewById(R.id.tvRx)
        levelBar = findViewById(R.id.level)
        tvMusic = findViewById(R.id.tvMusic)
        musicControls = findViewById(R.id.musicControls)
        btnMusicStart = findViewById(R.id.btnMusicStart)
        btnHost = findViewById(R.id.btnHost)
        btnJoin = findViewById(R.id.btnJoin)
        btnStop = findViewById(R.id.btnStop)
        btnMute = findViewById(R.id.btnMute)
        tvDiag = findViewById(R.id.tvDiag)

        btnHost.setOnClickListener {
            if (!ready()) return@setOnClickListener
            role = "PILOTO"
            if (mode == IntercomService.MODE_WIFI) startIntercom(IntercomService.ACTION_HOST, null, myCode)
            else startIntercom(IntercomService.ACTION_HOST, null, null)
        }
        btnJoin.setOnClickListener {
            if (!ready()) return@setOnClickListener
            role = "GARUPA"
            if (mode == IntercomService.MODE_WIFI) askCodeAndJoin() else chooseDevice()
        }
        btnStop.setOnClickListener {
            startService(Intent(this, IntercomService::class.java).setAction(IntercomService.ACTION_STOP))
        }
        btnMute.setOnClickListener {
            IntercomService.micMuted = !IntercomService.micMuted
            refresh()
        }
        findViewById<Button>(R.id.btnTest).setOnClickListener {
            if (IntercomService.connected) {
                IntercomService.testToneFrames = 50 // 1 segundo
                toast("Bipe enviado: o outro deve ouvir no fone")
            } else {
                toast("Conecte os celulares primeiro")
            }
        }

        // Música
        btnMusicStart.setOnClickListener { startMusicFlow() }
        findViewById<Button>(R.id.btnPlayPause).setOnClickListener { musicAction(IntercomService.ACTION_MUSIC_PAUSE) }
        findViewById<Button>(R.id.btnNext).setOnClickListener { musicAction(IntercomService.ACTION_MUSIC_NEXT) }
        findViewById<Button>(R.id.btnPrev).setOnClickListener { musicAction(IntercomService.ACTION_MUSIC_PREV) }
        findViewById<Button>(R.id.btnMusicStop).setOnClickListener { musicAction(IntercomService.ACTION_MUSIC_STOP) }
    }

    private fun setRing(color: Int) {
        val ring = statusRing.background.mutate() as? GradientDrawable
        ring?.setStroke((3 * resources.displayMetrics.density).toInt(), color)
        ivRingIcon.imageTintList = ColorStateList.valueOf(color)
    }

    private fun refresh() {
        val running = IntercomService.running
        val connected = IntercomService.connected
        val now = System.currentTimeMillis()
        val rx = IntercomService.receivedFrames
        if (rx != lastReceived) { lastReceived = rx; lastReceivedChange = now }
        val receiving = connected && now - lastReceivedChange < 700

        // Anel e título
        when {
            connected -> {
                setRing(PINK)
                tvBig.text = "CONECTADA"
                tvBigSub.text = when (role) {
                    "GARUPA" -> "com o piloto"
                    "PILOTO" -> "com a garupa"
                    else -> "pronta para falar"
                }
            }
            running -> {
                setRing(AMBER)
                tvBig.text = "CONECTANDO"
                tvBigSub.text = "aguarde…"
            }
            else -> {
                setRing(RING_OFF)
                tvBig.text = "DESLIGADO"
                tvBigSub.text = "escolha piloto ou garupa"
            }
        }
        tvRole.visibility = if (running && role.isNotEmpty()) View.VISIBLE else View.GONE
        tvRole.text = role
        tvStatus.text = IntercomService.status

        // Etiquetas
        chipMode.text = if (mode == IntercomService.MODE_WIFI) "Wi-Fi Direct" else "Bluetooth"
        val route = IntercomService.audioRoute
        chipAudio.text = when {
            !connected -> "Fone: -"
            route.startsWith("fone") -> "Som no fone"
            route == "alto-falante" -> "Alto-falante"
            else -> route
        }
        chipDelay.text = if (connected) {
            "~${IntercomService.rttMs / 2 + IntercomService.playbackDelayMs + 60} ms"
        } else "Atraso -"

        // Código e botões
        codeCard.visibility =
            if (mode == IntercomService.MODE_WIFI && (!running || role == "PILOTO")) View.VISIBLE else View.GONE
        tvCode.text = IntercomService.formatCode(myCode)
        btnHost.visibility = if (running) View.GONE else View.VISIBLE
        btnJoin.visibility = if (running) View.GONE else View.VISIBLE
        btnStop.visibility = if (running) View.VISIBLE else View.GONE
        btnHost.text = if (mode == IntercomService.MODE_WIFI) "PILOTO: AGUARDAR" else "AGUARDAR CONEXÃO"
        btnJoin.text = if (mode == IntercomService.MODE_WIFI) "GARUPA: CONECTAR COM CÓDIGO" else "CONECTAR AO OUTRO CELULAR"
        btnMute.text = if (IntercomService.micMuted) "Tirar do mudo" else "Mudo"

        // Microfone
        levelBar.progress = IntercomService.micLevel.coerceAtMost(levelBar.max)
        levelBar.secondaryProgress = IntercomService.gateThreshold.coerceAtMost(levelBar.max)
        tvMic.text = when {
            IntercomService.micMuted -> "Microfone no mudo"
            !connected -> "Microfone"
            IntercomService.transmitting -> "Microfone transmitindo"
            else -> "Microfone em silêncio"
        }
        tvRx.text = if (receiving) "Recebendo voz" else ""

        // Música
        val remoteMusic = connected && now - IntercomService.lastRemoteMusicAt < 1500
        when {
            IntercomService.musicActive -> {
                tvMusic.text = IntercomService.musicStatus.ifEmpty { "🎵 Música tocando" }
                musicControls.visibility = View.VISIBLE
                btnMusicStart.visibility = View.GONE
            }
            remoteMusic -> {
                tvMusic.text = "🎵 Ouvindo a música da outra pessoa"
                musicControls.visibility = View.GONE
                btnMusicStart.visibility = View.VISIBLE
            }
            else -> {
                tvMusic.text = IntercomService.musicStatus.ifEmpty { "Música compartilhada (opcional)" }
                musicControls.visibility = View.GONE
                btnMusicStart.visibility = View.VISIBLE
            }
        }

        // Diagnóstico
        tvDiag.text = if (connected) {
            "Som saindo por: $route · Mic: ${IntercomService.micSource}\n" +
                "Voz ${IntercomService.micLevel} / filtro ${IntercomService.gateThreshold} · " +
                "ida+volta ${IntercomService.rttMs} ms · descartes ${IntercomService.droppedFrames}"
        } else ""
    }

    // ================================================================ Música

    private fun startMusicFlow() {
        if (!IntercomService.connected) {
            toast("Conecte os celulares primeiro")
            return
        }
        if (prefs.getString("fonteMusica", "files") == "capture") {
            if (Build.VERSION.SDK_INT < 29) {
                toast("Compartilhar o som precisa de Android 10 ou mais novo")
                return
            }
            val mpm = getSystemService(MediaProjectionManager::class.java)
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        } else {
            val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "audio/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            try {
                startActivityForResult(pick, REQ_FILES)
            } catch (e: Exception) {
                toast("Não achei um seletor de arquivos")
            }
        }
    }

    private fun musicAction(action: String) {
        startService(Intent(this, IntercomService::class.java).setAction(action))
    }

    @Deprecated("Activity sem AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_FILES -> {
                val uris = ArrayList<Uri>()
                val clip = data.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) uris += clip.getItemAt(i).uri
                } else {
                    data.data?.let { uris += it }
                }
                if (uris.isEmpty()) return
                for (u in uris) {
                    try {
                        contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: Exception) {}
                }
                val i = Intent(this, IntercomService::class.java).setAction(IntercomService.ACTION_MUSIC_FILES)
                i.putParcelableArrayListExtra(IntercomService.EXTRA_URIS, uris)
                startService(i)
                toast("Tocando ${uris.size} música(s) para os dois")
            }
            REQ_CAPTURE -> {
                val i = Intent(this, IntercomService::class.java).setAction(IntercomService.ACTION_MUSIC_CAPTURE)
                i.putExtra(IntercomService.EXTRA_RESULT_CODE, resultCode)
                i.putExtra(IntercomService.EXTRA_RESULT_DATA, data)
                startService(i)
                toast("Agora dê play no app de música que quiser")
            }
        }
    }

    // ================================================================ Equalizador

    private class Ctrl(
        val seek: SeekBar,
        val label: TextView,
        val key: String,
        val min: Int,
        val def: Int,
        val format: (Int) -> String,
        val onChange: (Int) -> Unit
    )

    private lateinit var eqCtrls: Map<String, Ctrl>

    private fun dbText(v: Int): String = (if (v > 0) "+" else "") + "$v dB"
    private fun pctText(v: Int): String = "$v%"

    private fun setupEqualizer() {
        val list = listOf(
            Ctrl(findViewById(R.id.seekVoice), findViewById(R.id.tvVoiceVol), "volVoz", 0, 80, ::pctText) {
                IntercomService.voiceVolume = it / 100f
            },
            Ctrl(findViewById(R.id.seekMusic), findViewById(R.id.tvMusicVol), "volMusica", 0, 50, ::pctText) {
                IntercomService.musicVolume = it / 100f
            },
            Ctrl(findViewById(R.id.seekBass), findViewById(R.id.tvBass), "eqGraves", -12, 0, ::dbText) {
                IntercomService.eqBass = it
            },
            Ctrl(findViewById(R.id.seekMid), findViewById(R.id.tvMid), "eqMedios", -12, 3, ::dbText) {
                IntercomService.eqMid = it
            },
            Ctrl(findViewById(R.id.seekTreble), findViewById(R.id.tvTreble), "eqAgudos", -12, 0, ::dbText) {
                IntercomService.eqTreble = it
            },
            Ctrl(findViewById(R.id.seekBoost), findViewById(R.id.tvBoost), "eqVolume", 0, 0, ::dbText) {
                IntercomService.eqVolume = it
            },
            Ctrl(findViewById(R.id.seekMicGain), findViewById(R.id.tvMicGain), "micGanho", -6, 0, ::dbText) {
                IntercomService.micGain = Math.pow(10.0, it / 20.0)
            }
        )
        eqCtrls = list.associateBy { it.key }
        for (c in list) {
            val saved = prefs.getInt(c.key, c.def).coerceIn(c.min, c.min + c.seek.max)
            c.seek.progress = saved - c.min
            c.label.text = c.format(saved)
            c.onChange(saved)
            c.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p + c.min
                    c.label.text = c.format(v)
                    c.onChange(v)
                    IntercomService.eqVersion++
                    prefs.edit().putInt(c.key, v).apply()
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        IntercomService.eqVersion++

        findViewById<Button>(R.id.btnEqReset).setOnClickListener {
            for (c in list) c.seek.progress = c.def - c.min
        }
        // Atalhos: graves, médios, agudos, volume extra
        findViewById<Button>(R.id.presetVoz).setOnClickListener { preset(-2, 5, 3, 3) }
        findViewById<Button>(R.id.presetVento).setOnClickListener { preset(-8, 6, 2, 6) }
        findViewById<Button>(R.id.presetGraves).setOnClickListener { preset(6, 0, 0, 0) }
        findViewById<Button>(R.id.presetMusica).setOnClickListener { preset(3, 0, 3, 0) }

        val swDuck = findViewById<Switch>(R.id.swDuck)
        swDuck.isChecked = prefs.getBoolean("abaixarMusica", true)
        IntercomService.duckingEnabled = swDuck.isChecked
        swDuck.setOnCheckedChangeListener { _, checked ->
            IntercomService.duckingEnabled = checked
            prefs.edit().putBoolean("abaixarMusica", checked).apply()
        }
    }

    private fun preset(bass: Int, mid: Int, treble: Int, boost: Int) {
        val values = mapOf("eqGraves" to bass, "eqMedios" to mid, "eqAgudos" to treble, "eqVolume" to boost)
        for ((key, v) in values) {
            val c = eqCtrls[key] ?: continue
            c.seek.progress = v - c.min
        }
        toast("Atalho aplicado")
    }

    // ================================================================ Ajustes

    private fun setupSettings() {
        tvFilter = findViewById(R.id.tvFilter)
        seekFilter = findViewById(R.id.seekFilter)
        tvCalib = findViewById(R.id.tvCalib)
        btnCalibrate = findViewById(R.id.btnCalibrate)
        btnBattery = findViewById(R.id.btnBattery)
        tvAbout = findViewById(R.id.tvAbout)
        tvAbout.text = "NatyCom ${IntercomService.VERSION} · Naty Comunicador"

        // Conexão
        val rbWifi = findViewById<RadioButton>(R.id.rbWifi)
        val rbBt = findViewById<RadioButton>(R.id.rbBt)
        if (Build.VERSION.SDK_INT < 29) {
            rbWifi.isEnabled = false
            rbWifi.text = "Wi-Fi (Android 10+)"
        }
        if (mode == IntercomService.MODE_WIFI) rbWifi.isChecked = true else rbBt.isChecked = true
        rbWifi.setOnCheckedChangeListener { _, checked ->
            if (checked) prefs.edit().putString("modo", IntercomService.MODE_WIFI).apply()
        }
        rbBt.setOnCheckedChangeListener { _, checked ->
            if (checked) prefs.edit().putString("modo", IntercomService.MODE_BT).apply()
        }

        // Filtro de vento
        seekFilter.progress = prefs.getInt("filtro2", 10)
        applyFilter(seekFilter.progress)
        seekFilter.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                applyFilter(p)
                prefs.edit().putInt("filtro2", p).apply()
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        btnCalibrate.setOnClickListener { startCalibration() }

        val swAlways = findViewById<Switch>(R.id.swAlwaysOpen)
        swAlways.isChecked = prefs.getBoolean("sempreAberto", false)
        IntercomService.alwaysOpen = swAlways.isChecked
        swAlways.setOnCheckedChangeListener { _, c ->
            IntercomService.alwaysOpen = c
            prefs.edit().putBoolean("sempreAberto", c).apply()
        }

        // Música
        val rbFiles = findViewById<RadioButton>(R.id.rbMusicFiles)
        val rbCapture = findViewById<RadioButton>(R.id.rbMusicCapture)
        if (prefs.getString("fonteMusica", "files") == "capture") rbCapture.isChecked = true else rbFiles.isChecked = true
        rbFiles.setOnCheckedChangeListener { _, c -> if (c) prefs.edit().putString("fonteMusica", "files").apply() }
        rbCapture.setOnCheckedChangeListener { _, c -> if (c) prefs.edit().putString("fonteMusica", "capture").apply() }

        // Sistema
        btnBattery.setOnClickListener { askBatteryExemption() }
        val swEconomy = findViewById<Switch>(R.id.swEconomy)
        swEconomy.isChecked = prefs.getBoolean("economico", false)
        IntercomService.economyMode = swEconomy.isChecked
        swEconomy.setOnCheckedChangeListener { _, checked ->
            IntercomService.economyMode = checked
            prefs.edit().putBoolean("economico", checked).apply()
            if (IntercomService.running) toast("Vale na próxima conexão")
        }
        findViewById<Button>(R.id.btnPair).setOnClickListener {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
    }

    private fun applyFilter(progress: Int) {
        IntercomService.gateThreshold = 40 + progress * 12
        tvFilter.text = "$progress%"
    }

    // ---------------------------------------------------------------- calibração

    private var calibrating = false

    /**
     * 3 s em silêncio (mede o ruído: vento, motor) e 3 s falando (mede a voz).
     * O filtro fica entre os dois, mais perto do ruído, para não cortar a voz.
     */
    private fun startCalibration() {
        if (calibrating) return
        if (!IntercomService.connected) {
            toast("Conecte os celulares primeiro: a calibração usa o microfone do fone")
            return
        }
        calibrating = true
        btnCalibrate.isEnabled = false
        val noise = ArrayList<Int>()
        val voice = ArrayList<Int>()
        val start = System.currentTimeMillis()
        val step = object : Runnable {
            override fun run() {
                val t = System.currentTimeMillis() - start
                val level = IntercomService.micLevel
                when {
                    t < 3000 -> {
                        noise += level
                        tvCalib.text = "🤫 Fique em silêncio… ${3 - t / 1000}"
                    }
                    t < 3500 -> tvCalib.text = "🗣 Agora fale normalmente!"
                    t < 6500 -> {
                        voice += level
                        tvCalib.text = "🗣 Falando… ${3 - (t - 3500) / 1000}"
                    }
                    else -> {
                        finishCalibration(noise, voice)
                        return
                    }
                }
                handler.postDelayed(this, 100)
            }
        }
        handler.post(step)
    }

    private fun finishCalibration(noise: List<Int>, voice: List<Int>) {
        calibrating = false
        btnCalibrate.isEnabled = true
        if (noise.isEmpty() || voice.isEmpty()) return
        val n = noise.sorted()[(noise.size * 0.9).toInt().coerceAtMost(noise.size - 1)]
        val v = voice.sorted()[(voice.size * 0.6).toInt().coerceAtMost(voice.size - 1)]
        if (v < n * 1.3 + 30) {
            tvCalib.text = "Não deu para separar a voz do ruído. Fale mais perto do microfone e tente de novo."
            return
        }
        val threshold = n + (v - n) * 0.35
        val progress = ((threshold - 40) / 12).toInt().coerceIn(0, 100)
        seekFilter.progress = progress
        applyFilter(progress)
        prefs.edit().putInt("filtro2", progress).apply()
        tvCalib.text = "✅ Pronto! Ruído $n, voz $v → filtro em $progress%"
    }

    // ================================================================ código, bateria e permissões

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
                    toast("O código tem 6 dígitos")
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
        if (!::btnBattery.isInitialized) return
        val exempt = isBatteryExempt()
        btnBattery.text = if (exempt) "Otimização de bateria: desligada ✅"
        else "Otimização de bateria: LIGADA (toque para desligar)"
        btnBattery.setTextColor(if (exempt) TEXT else PINK)
    }

    @SuppressLint("BatteryLife")
    private fun askBatteryExemption() {
        if (isBatteryExempt()) {
            toast("Já está desligada")
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun neededPermissions(): List<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) list += Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT >= 33) {
            list += Manifest.permission.POST_NOTIFICATIONS
            list += Manifest.permission.NEARBY_WIFI_DEVICES
        } else if (Build.VERSION.SDK_INT >= 29) {
            list += Manifest.permission.ACCESS_FINE_LOCATION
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
            toast("Libere microfone e dispositivos por perto para o app funcionar")
            askPermissions()
            return false
        }
        if (mode == IntercomService.MODE_WIFI) {
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            if (wifi != null && !wifi.isWifiEnabled) {
                toast("Ligue o Wi-Fi (não precisa conectar em nenhuma rede)")
                if (Build.VERSION.SDK_INT >= 29) startActivity(Intent(Settings.Panel.ACTION_WIFI))
                return false
            }
            return true
        }
        val a = adapter
        if (a == null) {
            toast("Este celular não tem Bluetooth")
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
                .setMessage("No modo Bluetooth, pareie os dois celulares uma vez nas configurações de Bluetooth.")
                .setPositiveButton("Abrir Bluetooth") { _, _ -> startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        val last = prefs.getString("ultimo", null)
        val sorted = list.sortedByDescending { it.address == last }
        val names = sorted.map { d -> (d.name ?: d.address) + if (d.address == last) "  (último usado)" else "" }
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

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
