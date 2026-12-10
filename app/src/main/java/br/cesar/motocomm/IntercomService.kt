package br.cesar.motocomm

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.PowerManager
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Serviço que fica rodando com a tela apagada:
 *  - liga os dois celulares por Wi-Fi Direct (padrão) ou Bluetooth (reserva)
 *  - capta a voz pelo microfone do fone e manda para o outro celular
 *  - toca no fone a voz que chega do outro celular
 *  - reconecta sozinho se a conexão cair
 */
@SuppressLint("MissingPermission")
class IntercomService : Service() {

    companion object {
        const val ACTION_HOST = "br.cesar.motocomm.HOST"
        const val ACTION_JOIN = "br.cesar.motocomm.JOIN"
        const val ACTION_STOP = "br.cesar.motocomm.STOP"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_CODE = "code"
        const val EXTRA_MODE = "mode"

        // Música
        const val ACTION_MUSIC_FILES = "br.cesar.motocomm.MUSIC_FILES"
        const val ACTION_MUSIC_CAPTURE = "br.cesar.motocomm.MUSIC_CAPTURE"
        const val ACTION_MUSIC_STOP = "br.cesar.motocomm.MUSIC_STOP"
        const val ACTION_MUSIC_PAUSE = "br.cesar.motocomm.MUSIC_PAUSE"
        const val ACTION_MUSIC_NEXT = "br.cesar.motocomm.MUSIC_NEXT"
        const val ACTION_MUSIC_PREV = "br.cesar.motocomm.MUSIC_PREV"
        const val EXTRA_URIS = "uris"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val MODE_WIFI = "wifi"
        const val MODE_BT = "bt"

        /** Porta usada na rede Wi-Fi Direct entre os dois celulares. */
        private const val WIFI_PORT = 50505
        /** No Android, o celular que cria a rede Wi-Fi Direct sempre fica com este endereço. */
        private const val GROUP_OWNER_IP = "192.168.49.1"

        fun formatCode(code: String) = if (code.length == 6) code.substring(0, 3) + " " + code.substring(3) else code

        /** Identificador do app no Bluetooth (igual nos dois celulares). */
        val SERVICE_UUID: UUID = UUID.fromString("8f3c1a52-6b7e-4d2a-9c1f-3e5b7a9d0c11")
        val SERVICE_UUID_INSECURE: UUID = UUID.fromString("8f3c1a52-6b7e-4d2a-9c1f-3e5b7a9d0c12")

        private const val MAGIC = 0x4D4F544F // "MOTO"
        private const val PROTOCOL_VERSION = 1
        private const val TYPE_AUDIO = 1
        private const val TYPE_KEEPALIVE = 2
        private const val TYPE_PING = 3          // mede o tempo de ida e volta pelo Bluetooth
        private const val TYPE_PONG = 4
        private const val TYPE_MUSIC = 5         // música compartilhada (mono 16 kHz, μ-law)
        private const val MAX_QUEUE = 3          // ~60 ms: acima disso descarta para não acumular atraso
        // Só descarta áudio se a ida e volta passar disso (engasgo sério). Antes era 250 ms,
        // o que derrubava todo o áudio no Wi-Fi Direct quando ele entrava em economia de energia.
        private const val MAX_RTT_MS = 900
        private const val GATE_HANG_FRAMES = 30  // mantém aberto ~600 ms depois que você para de falar
        private const val CHANNEL_ID = "intercom"

        // Estado lido pela tela (MainActivity)
        /** Número da versão: aparece no topo do app. */
        const val VERSION = "2.1"

        @Volatile var status: String = "Desligado (versão $VERSION)"
            private set
        @Volatile var running = false
            private set
        @Volatile var connected = false
            private set
        @Volatile var micLevel = 0
            private set
        @Volatile var transmitting = false
            private set

        // Ajustes vindos da tela
        @Volatile var micMuted = false
        @Volatile var gateThreshold = 700
        @Volatile var economyMode = false
        /** Quantos blocos de 20 ms de bipe de teste ainda faltam mandar. */
        @Volatile var testToneFrames = 0

        // Equalizador (valores em dB) — aplicado no som que você ESCUTA
        @Volatile var eqBass = 0
        @Volatile var eqMid = 0
        @Volatile var eqTreble = 0
        @Volatile var eqVolume = 0
        @Volatile var eqVersion = 0
        /** Ganho aplicado no seu microfone antes de transmitir (1.0 = normal). */
        @Volatile var micGain = 1.0
        /** Microfone sempre aberto (ignora o filtro de vento). */
        @Volatile var alwaysOpen = false

        // Mixer (0.0 a 1.0) e música
        @Volatile var voiceVolume = 0.8f
        @Volatile var musicVolume = 0.5f
        /** Abaixa a música quando alguém fala. */
        @Volatile var duckingEnabled = true
        /** Você está falando agora (voz acima do filtro). */
        @Volatile var speaking = false
            private set
        @Volatile var musicStatus = ""
            private set
        /** Este celular está tocando/compartilhando música. */
        @Volatile var musicActive = false
            private set
        /** Está chegando música do outro celular. */
        @Volatile var lastRemoteMusicAt = 0L
            private set

        // Diagnóstico
        @Volatile var micSource = "-"
            private set
        /** Por onde o som está saindo de verdade agora (fone, alto-falante...). */
        @Volatile var audioRoute = "-"
            private set
        @Volatile var receivedFrames = 0L
            private set
        /** Tempo de ida e volta pelo Bluetooth (ms). */
        @Volatile var rttMs = 0
            private set
        /** Áudio esperando para tocar neste celular (ms). */
        @Volatile var playbackDelayMs = 0
            private set
        /** Blocos descartados para recuperar o atraso. */
        @Volatile var droppedFrames = 0L
            private set
    }

    private lateinit var audioManager: AudioManager
    private var adapter: BluetoothAdapter? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var tone: ToneGenerator? = null

    @Volatile private var serverSockets: List<BluetoothServerSocket> = emptyList()
    @Volatile private var socket: Closeable? = null
    @Volatile private var tcpServer: ServerSocket? = null

    // Wi-Fi Direct
    private var p2p: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    @Volatile private var groupReady = false
    @Volatile private var p2pJoined = false

    // Música: a fila é tocada pelo alto-falante; a saída manda para o outro celular
    private val musicQueue = ArrayBlockingQueue<ShortArray>(8)
    @Volatile private var sessionOut: DataOutputStream? = null
    @Volatile private var musicSource: MusicSource? = null
    @Volatile private var currentMode = MODE_WIFI

    /** Uma conexão pronta com o outro celular, seja por Wi-Fi ou Bluetooth. */
    private class Link(val input: InputStream, val output: OutputStream, val peerName: String, val closeable: Closeable)
    @Volatile private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        adapter = getSystemService(BluetoothManager::class.java)?.adapter
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MUSIC_FILES -> {
                val uris: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(EXTRA_URIS)
                }
                if (!uris.isNullOrEmpty()) {
                    startMusic(FileMusicSource(this, uris, { deliverMusic(it, true) }, { musicStatus = it }))
                }
            }
            ACTION_MUSIC_CAPTURE -> startCapture(intent)
            ACTION_MUSIC_STOP -> stopMusic()
            ACTION_MUSIC_PAUSE -> musicSource?.togglePause()
            ACTION_MUSIC_NEXT -> musicSource?.next()
            ACTION_MUSIC_PREV -> musicSource?.previous()
            ACTION_HOST, ACTION_JOIN -> {
                goForeground()
                stopEverything()
                startEverything(
                    host = intent.action == ACTION_HOST,
                    address = intent.getStringExtra(EXTRA_ADDRESS),
                    code = intent.getStringExtra(EXTRA_CODE) ?: "",
                    mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_WIFI
                )
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopEverything()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- ciclo

    private fun startEverything(host: Boolean, address: String?, code: String, mode: String) {
        running = true
        currentMode = mode
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "motocomm:intercom")
            .apply { acquire() }
        tone = try { ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70) } catch (e: Exception) { null }
        if (mode == MODE_WIFI) {
            // Tira o Wi-Fi da economia de energia enquanto conversa (menos atraso e menos engasgo)
            wifiLock = try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val lockMode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wm.createWifiLock(lockMode, "motocomm:wifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (e: Exception) {
                null
            }
        }

        val t = thread(start = false, name = "conexao") {
            while (alive()) {
                var mine: Closeable? = null
                try {
                    val link = when {
                        mode == MODE_WIFI && host -> wifiAccept(code)
                        mode == MODE_WIFI -> wifiConnect(code)
                        host -> btAccept()
                        else -> btConnect(address)
                    } ?: continue
                    mine = link.closeable
                    socket = mine
                    runSession(link)
                } catch (e: Exception) {
                    if (alive()) {
                        setStatus(
                            (if (connected) "Conexão perdida" else "Erro: ${e.message ?: e.javaClass.simpleName}") +
                                ". Tentando de novo…"
                        )
                    }
                } finally {
                    closeQuietly(mine)
                    if (socket === mine) socket = null
                    if (connected && mine != null) {
                        connected = false
                        beep(false)
                    }
                }
                if (alive()) sleep(1500)
            }
        }
        worker = t // precisa ser antes do start(), senão alive() falha no começo
        t.start()
    }

    /**
     * True só para a thread de conexão atual. Se o usuário apertar AGUARDAR/CONECTAR de novo,
     * a thread antiga percebe que foi substituída e para sozinha.
     */
    private fun alive() = running && Thread.currentThread() === worker

    private fun stopEverything() {
        running = false
        stopMusic()
        serverSockets.forEach { closeQuietly(it) }
        serverSockets = emptyList()
        closeQuietly(socket)
        socket = null
        closeQuietly(tcpServer)
        tcpServer = null
        // Desfaz a rede Wi-Fi Direct (sem esperar resposta: estamos na thread principal)
        try {
            val m = p2p
            val c = p2pChannel
            if (m != null && c != null && (groupReady || p2pJoined)) m.removeGroup(c, null)
        } catch (_: Exception) {}
        groupReady = false
        p2pJoined = false
        worker?.join(2000)
        worker = null
        releaseAudioRoute()
        tone?.release()
        tone = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wifiLock = null
        connected = false
        transmitting = false
        micLevel = 0
        audioRoute = "-"
        setStatus("Desligado (versão $VERSION)")
    }

    /** Bluetooth, lado "piloto": abre a porta e espera o outro celular conectar. */
    private fun btAccept(): Link {
        val s = btWaitForPeer()
        return Link(s.inputStream, s.outputStream, s.remoteDevice.name ?: "o outro celular", s)
    }

    /** Bluetooth, lado "garupa". */
    private fun btConnect(address: String?): Link? {
        val s = btConnectToPeer(address) ?: return null
        return Link(s.inputStream, s.outputStream, s.remoteDevice.name ?: "o outro celular", s)
    }

    private fun btWaitForPeer(): BluetoothSocket {
        val a = adapter ?: throw IOException("Bluetooth indisponível")
        // Abre duas "portas": uma segura (pareada) e uma aberta. A primeira que conectar vale.
        val secure = a.listenUsingRfcommWithServiceRecord("MotoComm", SERVICE_UUID)
        val insecure = try {
            a.listenUsingInsecureRfcommWithServiceRecord("MotoComm aberto", SERVICE_UUID_INSECURE)
        } catch (e: IOException) {
            null
        }
        val servers = listOfNotNull(secure, insecure)
        serverSockets = servers
        setStatus("Aguardando o outro celular conectar…\nNo outro celular: CONECTAR e escolha ${a.name ?: "este celular"}")

        val result = ArrayBlockingQueue<Any>(servers.size)
        servers.forEach { srv ->
            thread(name = "porta") {
                try { result.offer(srv.accept()) } catch (e: IOException) { result.offer(e) }
            }
        }
        try {
            var failures = 0
            while (true) {
                val r = result.take()
                if (r is BluetoothSocket) return r
                failures++
                if (failures >= servers.size) throw (r as IOException)
            }
        } finally {
            servers.forEach { closeQuietly(it) }
            serverSockets = emptyList()
        }
    }

    /** Lado "garupa": tenta conectar no celular escolhido (modo seguro, depois aberto). */
    private fun btConnectToPeer(address: String?): BluetoothSocket? {
        val a = adapter ?: throw IOException("Bluetooth indisponível")
        val device = a.getRemoteDevice(address ?: throw IOException("Nenhum celular escolhido"))
        val name = device.name ?: "o outro celular"
        setStatus("Conectando em $name…")
        // Parar uma busca em andamento deixa a conexão mais rápida, mas no Android 12+
        // isso exige outra permissão. Se não der, segue sem parar a busca.
        try { if (a.isDiscovering) a.cancelDiscovery() } catch (_: SecurityException) {}

        var lastError = ""
        val attempts = listOf(
            { device.createRfcommSocketToServiceRecord(SERVICE_UUID) },
            { device.createInsecureRfcommSocketToServiceRecord(SERVICE_UUID_INSECURE) }
        )
        for (make in attempts) {
            if (!running) return null
            val s = try { make() } catch (e: IOException) { lastError = e.message ?: "erro"; continue }
            try {
                s.connect()
                return s
            } catch (e: IOException) {
                closeQuietly(s)
                lastError = e.message ?: e.javaClass.simpleName
            }
        }
        setStatus("Não conectou em $name ($lastError).\nO outro celular está em AGUARDAR? Tentando de novo…")
        sleep(3000)
        return null
    }

    // ---------------------------------------------------------------- música

    private fun startMusic(source: MusicSource) {
        stopMusic()
        musicQueue.clear()
        musicSource = source
        musicActive = true
        source.start()
    }

    private fun stopMusic() {
        musicSource?.stop()
        musicSource = null
        musicActive = false
        musicStatus = ""
        musicQueue.clear()
    }

    /** Recebe a autorização de captura vinda da tela e começa a compartilhar o som do celular. */
    private fun startCapture(intent: Intent) {
        if (Build.VERSION.SDK_INT < 29) {
            musicStatus = "Compartilhar o som precisa de Android 10+"
            return
        }
        val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (data == null) return
        try {
            // O Android exige este "tipo" no serviço antes de liberar a captura
            startForeground(
                1, buildNotification(status.lineSequence().first()),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
            val manager = getSystemService(MediaProjectionManager::class.java)
            val projection = manager.getMediaProjection(code, data)
            if (projection == null) {
                musicStatus = "Autorização de captura recusada"
                return
            }
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (musicSource is CaptureMusicSource) {
                        musicActive = false
                        musicStatus = ""
                    }
                }
            }, Handler(mainLooper))
            // O próprio app de música já toca neste celular; aqui só mandamos para o outro.
            startMusic(CaptureMusicSource(projection, { deliverMusic(it, false) }, { musicStatus = it }))
        } catch (e: Exception) {
            musicStatus = "Não deu para compartilhar o som: ${e.message ?: "erro"}"
        }
    }

    /** Entrega um bloco de música: toca aqui (se for o caso) e manda para o outro celular. */
    private fun deliverMusic(block: ShortArray, playHere: Boolean) {
        if (playHere) {
            while (musicQueue.size >= 6) musicQueue.poll()
            musicQueue.offer(block)
        }
        // Pelo Bluetooth antigo não cabe música junto com a voz: só no Wi-Fi Direct
        if (currentMode != MODE_WIFI) return
        val out = sessionOut ?: return
        val enc = ByteArray(block.size) { MuLaw.encode(block[it]) }
        try {
            synchronized(out) {
                out.writeByte(TYPE_MUSIC)
                out.writeShort(enc.size)
                out.write(enc)
                out.flush()
            }
        } catch (_: IOException) {
        }
    }

    // ---------------------------------------------------------------- Wi-Fi Direct
    //
    // O piloto cria uma rede Wi-Fi Direct cujo nome e senha saem do código de 6 dígitos.
    // A garupa, sabendo o código, entra direto nessa rede (sem procurar, sem janela de confirmação).
    // Depois os dois conversam por uma conexão TCP comum dentro dessa rede.
    // Não usa roteador nem internet: a rede existe só entre os dois celulares.

    private fun groupName(code: String) = "DIRECT-MC-MotoComm$code"
    private fun groupPass(code: String) = "MotoComm-$code-garupa"

    private fun p2pInit(): Pair<WifiP2pManager, WifiP2pManager.Channel> {
        if (Build.VERSION.SDK_INT < 29) throw IOException("O modo Wi-Fi precisa de Android 10 ou mais novo")
        val m = p2p ?: (getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
            ?: throw IOException("Este celular não tem Wi-Fi Direct")).also { p2p = it }
        val c = p2pChannel ?: (m.initialize(this, mainLooper, null)
            ?: throw IOException("Não consegui iniciar o Wi-Fi Direct. O Wi-Fi está ligado?")).also { p2pChannel = it }
        return m to c
    }

    private fun p2pConfig(code: String): WifiP2pConfig =
        WifiP2pConfig.Builder()
            .setNetworkName(groupName(code))
            .setPassphrase(groupPass(code))
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
            .build()

    /** Chama uma função do Wi-Fi Direct e espera a resposta. Devolve null se deu certo, ou o erro. */
    private fun p2pCall(block: (WifiP2pManager.ActionListener) -> Unit): String? {
        val latch = CountDownLatch(1)
        var error: String? = "o Wi-Fi Direct não respondeu"
        try {
            block(object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    error = null
                    latch.countDown()
                }

                override fun onFailure(reason: Int) {
                    error = when (reason) {
                        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct não suportado"
                        WifiP2pManager.BUSY -> "Wi-Fi ocupado, tente de novo"
                        else -> "erro interno ($reason). O Wi-Fi está ligado?"
                    }
                    latch.countDown()
                }
            })
        } catch (e: SecurityException) {
            return "falta a permissão de Dispositivos por perto"
        }
        latch.await(10, TimeUnit.SECONDS)
        return error
    }

    /** Endereço do piloto na rede Wi-Fi Direct, se a rede já estiver formada. */
    private fun p2pOwnerAddress(m: WifiP2pManager, c: WifiP2pManager.Channel): InetAddress? {
        val latch = CountDownLatch(1)
        var address: InetAddress? = null
        try {
            m.requestConnectionInfo(c) { info ->
                if (info != null && info.groupFormed) address = info.groupOwnerAddress
                latch.countDown()
            }
        } catch (_: Exception) {
            return null
        }
        latch.await(3, TimeUnit.SECONDS)
        return address
    }

    /** Wi-Fi, lado "piloto": cria a rede e espera a garupa. */
    private fun wifiAccept(code: String): Link {
        if (code.length != 6) throw IOException("Código inválido")
        if (!groupReady) {
            setStatus("Criando a rede Wi-Fi Direct…")
            val (m, c) = p2pInit()
            p2pCall { m.removeGroup(c, it) } // limpa uma rede antiga, se houver
            sleep(700)
            if (!alive()) throw IOException("parado")
            val err = p2pCall { m.createGroup(c, p2pConfig(code), it) }
            if (!alive()) throw IOException("parado")
            if (err != null) throw IOException("não consegui criar a rede Wi-Fi Direct: $err")
            groupReady = true
        }
        val server = tcpServer ?: ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(WIFI_PORT))
        }.also { tcpServer = it }

        setStatus("Aguardando a garupa conectar…\nCódigo do piloto: ${formatCode(code)}")
        val s = server.accept()
        s.tcpNoDelay = true // manda cada pedacinho de voz na hora, sem juntar
        return Link(s.getInputStream(), s.getOutputStream(), "a garupa (Wi-Fi Direct)", s)
    }

    /** Wi-Fi, lado "garupa": entra na rede do piloto pelo código e conecta. */
    private fun wifiConnect(code: String): Link? {
        if (code.length != 6) throw IOException("Digite o código de 6 dígitos do piloto")
        val (m, c) = p2pInit()
        if (!p2pJoined) {
            setStatus("Procurando o piloto (código ${formatCode(code)})…")
            p2pCall { m.removeGroup(c, it) }
            sleep(500)
            if (!alive()) return null
            val err = p2pCall { m.connect(c, p2pConfig(code), it) }
            if (!alive()) return null
            if (err != null) {
                setStatus("Wi-Fi Direct: $err\nTentando de novo…")
                sleep(3000)
                return null
            }
            p2pJoined = true
        }

        // A rede leva alguns segundos para formar. Tenta conectar por até 25 s.
        val deadline = System.currentTimeMillis() + 25_000
        var lastError = ""
        while (alive() && System.currentTimeMillis() < deadline) {
            val target = p2pOwnerAddress(m, c) ?: InetAddress.getByName(GROUP_OWNER_IP)
            val s = Socket()
            try {
                s.connect(InetSocketAddress(target, WIFI_PORT), 2000)
                s.tcpNoDelay = true
                return Link(s.getInputStream(), s.getOutputStream(), "o piloto (Wi-Fi Direct)", s)
            } catch (e: IOException) {
                closeQuietly(s)
                lastError = e.message ?: e.javaClass.simpleName
                sleep(1000)
            }
        }
        p2pJoined = false // na próxima volta refaz a entrada na rede
        setStatus(
            "Não achei o piloto ($lastError).\n" +
                "Confira o código e se o piloto está em AGUARDAR. Tentando de novo…"
        )
        sleep(2000)
        return null
    }

    // ---------------------------------------------------------------- sessão

    private fun runSession(link: Link) {
        val out = DataOutputStream(BufferedOutputStream(link.output, 4096))
        val inp = DataInputStream(BufferedInputStream(link.input, 8192))
        val myRate = if (economyMode) 8000 else 16000

        // Apresentação: confere se o outro lado é o MotoComm e combina a taxa de áudio
        synchronized(out) {
            out.writeInt(MAGIC)
            out.writeByte(PROTOCOL_VERSION)
            out.writeInt(myRate)
            out.flush()
        }
        if (inp.readInt() != MAGIC) throw IOException("O outro aparelho não é o MotoComm")
        inp.readUnsignedByte()
        val peerRate = inp.readInt()
        if (peerRate != 8000 && peerRate != 16000) throw IOException("Taxa de áudio inválida")

        val peerName = link.peerName
        connected = true
        setStatus("Conectado com $peerName\nProcurando o fone…")
        val headset = routeAudioToHeadset()
        setStatus(
            "Conectado com $peerName" +
                if (headset) "\n🎧 Áudio no fone"
                else "\n⚠ Fone não respondeu: usando o alto-falante\nDisponíveis: ${availableRouteNames()}"
        )
        beep(true)

        rttMs = 0
        playbackDelayMs = 0
        droppedFrames = 0
        sessionOut = out
        val active = AtomicBoolean(true)
        val queue = ArrayBlockingQueue<ShortArray>(MAX_QUEUE + 4)
        val mic = thread(name = "microfone") { micLoop(out, myRate, active) }
        val player = thread(name = "alto-falante") { playLoop(queue, peerRate, active) }
        // Vigia o fone a conversa inteira: se o som sair do fone (ou o fone chegar depois),
        // tenta colocar de volta no fone sozinho.
        thread(name = "vigia-fone") {
            var onHeadset = headset
            while (running && active.get()) {
                sleep(3000)
                if (!running || !active.get()) break
                updateRouteName()
                val now = isOnHeadset()
                if (!now && headsetPresent()) {
                    val ok = routeAudioToHeadset()
                    if (ok != onHeadset) {
                        onHeadset = ok
                        setStatus(
                            "Conectado com $peerName" +
                                if (ok) "\n🎧 Áudio no fone" else "\n⚠ Fone não respondeu: usando o alto-falante"
                        )
                    }
                } else if (now != onHeadset) {
                    onHeadset = now
                    setStatus("Conectado com $peerName" + if (now) "\n🎧 Áudio no fone" else "\n⚠ Usando o alto-falante")
                }
            }
        }

        try {
            while (running && active.get()) {
                val type = inp.readUnsignedByte()
                val len = inp.readUnsignedShort()
                val buf = ByteArray(len)
                inp.readFully(buf)
                when (type) {
                    TYPE_AUDIO -> {
                        val pcm = ShortArray(len) { MuLaw.decode(buf[it]) }
                        while (queue.size >= MAX_QUEUE) { queue.poll(); droppedFrames++ }
                        queue.offer(pcm)
                    }
                    TYPE_MUSIC -> {
                        val pcm = ShortArray(len) { MuLaw.decode(buf[it]) }
                        while (musicQueue.size >= 6) musicQueue.poll()
                        musicQueue.offer(pcm)
                        lastRemoteMusicAt = System.currentTimeMillis()
                    }
                    TYPE_PING -> synchronized(out) {
                        // devolve na hora o mesmo carimbo de tempo
                        out.writeByte(TYPE_PONG)
                        out.writeShort(len)
                        out.write(buf)
                        out.flush()
                    }
                    TYPE_PONG -> if (len == 8) {
                        val sentAt = java.nio.ByteBuffer.wrap(buf).long
                        rttMs = (System.currentTimeMillis() - sentAt).toInt().coerceAtLeast(0)
                    }
                }
                // TYPE_KEEPALIVE: só prova que a conexão está viva
            }
        } finally {
            active.set(false)
            if (sessionOut === out) sessionOut = null
            closeQuietly(link.closeable)
            mic.join(1500)
            player.join(1500)
            transmitting = false
        }
    }

    /** Microfone do fone → ganho → filtro de voz → compressão → Bluetooth. */
    private fun openRecorder(source: Int, rate: Int, frame: Int): Pair<AudioRecord, List<android.media.audiofx.AudioEffect>>? {
        return try {
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(
                source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf, frame * 2 * 4)
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return null
            }
            val effects = if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) listOfNotNull(
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId) else null,
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId) else null,
                if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(rec.audioSessionId) else null
            ) else emptyList()
            effects.forEach { try { it.enabled = true } catch (_: Exception) {} }
            rec.startRecording()
            Pair(rec, effects)
        } catch (e: Exception) {
            null
        }
    }

    private fun micLoop(out: DataOutputStream, rate: Int, active: AtomicBoolean) {
        val frame = rate / 50 // 20 ms
        // Se o microfone "de chamada" entregar só silêncio (acontece em alguns Samsung/Xiaomi),
        // troca automaticamente para as outras fontes.
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION to "chamada",
            MediaRecorder.AudioSource.MIC to "normal",
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "voz"
        )
        var sourceIndex = 0
        var opened = openRecorder(sources[0].first, rate, frame)
        micSource = sources[0].second

        val pcm = ShortArray(frame)
        val previous = ShortArray(frame)
        var hasPrevious = false
        val enc = ByteArray(frame)
        var hang = 0
        var wasOpen = false
        var lastSent = System.currentTimeMillis()
        var phase = 0.0
        var silentFrames = 0

        fun send(samples: ShortArray, n: Int) {
            for (i in 0 until n) enc[i] = MuLaw.encode(samples[i])
            synchronized(out) {
                out.writeByte(TYPE_AUDIO)
                out.writeShort(n)
                out.write(enc, 0, n)
                out.flush()
            }
        }

        var lastPing = 0L
        fun sendPingIfNeeded() {
            val now = System.currentTimeMillis()
            if (now - lastPing >= 500) {
                lastPing = now
                val ts = java.nio.ByteBuffer.allocate(8).putLong(now).array()
                synchronized(out) {
                    out.writeByte(TYPE_PING)
                    out.writeShort(8)
                    out.write(ts)
                    out.flush()
                }
                lastSent = now
            }
        }

        fun sendKeepAliveIfNeeded() {
            if (System.currentTimeMillis() - lastSent > 1000) {
                synchronized(out) {
                    out.writeByte(TYPE_KEEPALIVE)
                    out.writeShort(0)
                    out.flush()
                }
                lastSent = System.currentTimeMillis()
            }
        }

        fun switchSource(): Boolean {
            opened?.let { (r, fx) ->
                try { r.stop() } catch (_: Exception) {}
                fx.forEach { it.release() }
                r.release()
            }
            opened = null
            while (opened == null && sourceIndex < sources.size - 1) {
                sourceIndex++
                opened = openRecorder(sources[sourceIndex].first, rate, frame)
                micSource = sources[sourceIndex].second
            }
            silentFrames = 0
            return opened != null
        }

        try {
            if (opened == null && !switchSource()) {
                micSource = "ERRO: microfone indisponível"
            }
            while (running && active.get()) {
                val rec = opened?.first
                val n = if (rec != null) rec.read(pcm, 0, frame) else {
                    // sem microfone: ainda deixa o bipe de teste funcionar
                    sleep(20); pcm.fill(0); frame
                }
                if (n <= 0) continue

                // Detecta microfone mudo (amostras todas ~zero por 2 segundos)
                var peak = 0
                for (i in 0 until n) { val a = kotlin.math.abs(pcm[i].toInt()); if (a > peak) peak = a }
                if (rec != null && !micMuted) {
                    if (peak < 4) silentFrames++ else silentFrames = 0
                    if (silentFrames > 100 && sourceIndex < sources.size - 1) switchSource()
                }

                // Ganho do microfone (ajustável no equalizador)
                val g = micGain
                if (g != 1.0) {
                    for (i in 0 until n) pcm[i] = (pcm[i] * g).coerceIn(-32767.0, 32767.0).toInt().toShort()
                }

                // Bipe de teste: troca o som do microfone por um tom de 880 Hz
                val testing = testToneFrames > 0
                if (testing) {
                    testToneFrames--
                    for (i in 0 until n) {
                        pcm[i] = (sin(phase) * 8000).toInt().toShort()
                        phase += 2 * PI * 880 / rate
                    }
                }

                var sum = 0.0
                for (i in 0 until n) sum += pcm[i] * pcm[i].toDouble()
                val rms = sqrt(sum / n).toInt()
                micLevel = rms

                val loud = testing || (!micMuted && (alwaysOpen || rms >= gateThreshold))
                if (loud) hang = GATE_HANG_FRAMES else if (hang > 0) hang--
                val open = testing || (!micMuted && (loud || hang > 0))
                transmitting = open
                speaking = testing || (!micMuted && rms >= gateThreshold)

                sendPingIfNeeded()
                // Se o Bluetooth está engasgado (ida e volta alta), não empilha mais áudio:
                // descarta este bloco para o atraso não crescer.
                val congested = rttMs > MAX_RTT_MS
                if (open && congested) {
                    droppedFrames++
                } else if (open) {
                    // manda os 20 ms anteriores para não cortar o começo da palavra
                    if (!wasOpen && hasPrevious) send(previous, frame)
                    send(pcm, n)
                    lastSent = System.currentTimeMillis()
                } else {
                    System.arraycopy(pcm, 0, previous, 0, frame)
                    hasPrevious = n == frame
                    sendKeepAliveIfNeeded()
                }
                wasOpen = open
            }
        } catch (e: Exception) {
            closeQuietly(socket) // derruba a leitura para reconectar
        } finally {
            active.set(false)
            transmitting = false
            speaking = false
            micLevel = 0
            opened?.let { (r, fx) ->
                try { r.stop() } catch (_: Exception) {}
                fx.forEach { it.release() }
                r.release()
            }
        }
    }

    /** Bluetooth → fila curta (evita acumular atraso) → fone. */
    private fun playLoop(queue: ArrayBlockingQueue<ShortArray>, rate: Int, active: AtomicBoolean) {
        val frame = rate / 50
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuf, frame * 2 * 3))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        val eq = Equalizer(rate)
        val mix = ShortArray(frame)
        val bufferMs = track.bufferSizeInFrames * 1000 / rate
        var duck = 1f
        var lastVoiceAt = 0L
        try {
            track.play()
            // Toca SEM PARAR (silêncio quando não chega nada). A própria escrita no alto-falante
            // marca o ritmo de 20 ms, e assim voz e música são misturadas no mesmo bloco.
            while (running && active.get()) {
                val voice = queue.poll()
                val music = musicQueue.poll()
                val now = System.currentTimeMillis()
                if (voice != null) {
                    receivedFrames++
                    lastVoiceAt = now
                    eq.update(eqBass, eqMid, eqTreble, eqVolume, eqVersion)
                    eq.process(voice)
                }
                // Música abaixa (para ~25%) quando alguém fala
                val talking = now - lastVoiceAt < 400 || speaking
                val duckTarget = if (duckingEnabled && talking) 0.25f else 1f
                val voiceGain = voiceVolume * 1.5f
                val musicGain = musicVolume * 1.2f
                for (i in 0 until frame) {
                    duck += (duckTarget - duck) * 0.003f
                    var sample = 0f
                    if (voice != null && i < voice.size) sample += voice[i] * voiceGain
                    if (music != null) {
                        val j = if (rate == 8000) i * 2 else i
                        if (j < music.size) sample += music[j] * musicGain * duck
                    }
                    mix[i] = sample.coerceIn(-32767f, 32767f).toInt().toShort()
                }
                playbackDelayMs = queue.size * 20 + bufferMs
                track.write(mix, 0, frame)
            }
        } catch (_: Exception) {
        } finally {
            try { track.stop() } catch (_: Exception) {}
            track.release()
        }
    }

    // ---------------------------------------------------------------- áudio do fone

    private fun isHeadsetType(type: Int) =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET

    /** O som está MESMO no fone agora? (confere com o sistema, não confia só no pedido) */
    private fun isOnHeadset(): Boolean = try {
        if (Build.VERSION.SDK_INT >= 31) {
            audioManager.communicationDevice?.type?.let { isHeadsetType(it) } == true
        } else {
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn
        }
    } catch (_: Exception) {
        false
    }

    /** Existe algum fone Bluetooth ligado no celular (mesmo que só para mídia)? */
    private fun headsetPresent(): Boolean = try {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            isHeadsetType(it.type) || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
    } catch (_: Exception) {
        false
    }

    private fun updateRouteName() {
        audioRoute = currentRouteName()
    }

    /**
     * Manda microfone e som para o fone Bluetooth (modo ligação) e CONFIRMA que ficou lá.
     * Se não conseguir, usa o ALTO-FALANTE (e não o auricular, que é baixo demais).
     */
    private fun routeAudioToHeadset(): Boolean {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        // Volume de ligação em ~80%, para não ficar baixo demais
        try {
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val target = (maxVol * 0.8).toInt()
            if (audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL) < target) {
                audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, target, 0)
            }
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= 31) {
            // Plano A: pede o fone ao sistema e espera até 2 s para confirmar
            repeat(6) {
                val device = audioManager.availableCommunicationDevices.firstOrNull { isHeadsetType(it.type) }
                if (device != null && audioManager.setCommunicationDevice(device)) {
                    repeat(10) {
                        if (isOnHeadset()) { updateRouteName(); return true }
                        sleep(200)
                    }
                }
                sleep(300)
            }
            // Plano B: jeito antigo de abrir o canal de ligação no fone
            try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}
            @Suppress("DEPRECATION")
            run { audioManager.startBluetoothSco() }
            repeat(15) {
                if (isOnHeadset()) { updateRouteName(); return true }
                sleep(200)
            }
            @Suppress("DEPRECATION")
            run { audioManager.stopBluetoothSco() }
            useSpeaker()
            updateRouteName()
            return false
        } else {
            @Suppress("DEPRECATION")
            run {
                audioManager.isSpeakerphoneOn = false
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                var waited = 0
                while (!audioManager.isBluetoothScoOn && waited < 3000) { sleep(300); waited += 300 }
            }
            val ok = isOnHeadset()
            if (!ok) useSpeaker()
            updateRouteName()
            return ok
        }
    }

    private fun typeName(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "auricular do celular"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "alto-falante"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "fone BT (chamada)"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "fone BT (só mídia)"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "fone BT LE"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "fone com fio"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "fone USB"
        else -> "tipo $type"
    }

    private fun currentRouteName(): String = try {
        if (Build.VERSION.SDK_INT >= 31) audioManager.communicationDevice?.let { typeName(it.type) } ?: "?"
        else {
            @Suppress("DEPRECATION")
            when {
                audioManager.isBluetoothScoOn -> "fone BT (chamada)"
                audioManager.isSpeakerphoneOn -> "alto-falante"
                else -> "auricular do celular"
            }
        }
    } catch (_: Exception) {
        "?"
    }

    /** Lista o que o celular oferece, para diagnosticar quando o fone não aparece. */
    private fun availableRouteNames(): String = try {
        val list = if (Build.VERSION.SDK_INT >= 31) audioManager.availableCommunicationDevices
        else audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val a2dpOnly = outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP } &&
            list.none { isHeadsetType(it.type) }
        list.map { typeName(it.type) }.distinct().joinToString(", ") +
            if (a2dpOnly) "\n➜ O fone está só em MÍDIA: ative CHAMADAS nas configurações do Bluetooth" else ""
    } catch (e: Exception) {
        "?"
    }

    private fun useSpeaker() {
        if (Build.VERSION.SDK_INT >= 31) {
            audioManager.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { audioManager.setCommunicationDevice(it) }
        } else {
            @Suppress("DEPRECATION")
            run { audioManager.isSpeakerphoneOn = true }
        }
    }

    private fun releaseAudioRoute() {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                audioManager.clearCommunicationDevice()
            }
            @Suppress("DEPRECATION")
            run {
                audioManager.isSpeakerphoneOn = false
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
    }

    private fun beep(ok: Boolean) {
        try {
            tone?.startTone(if (ok) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_NACK, 300)
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- notificação

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "Intercomunicador", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, IntercomService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle("MotoComm")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Desligar", stop).build())
            .build()
    }

    private fun goForeground() {
        val n = buildNotification("Iniciando…")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                1, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(1, n)
        }
    }

    private fun setStatus(text: String) {
        status = text
        if (running) {
            try {
                getSystemService(NotificationManager::class.java).notify(1, buildNotification(text.lineSequence().first()))
            } catch (_: Exception) {
            }
        }
    }

    // ---------------------------------------------------------------- utilidades

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    private fun closeQuietly(c: java.io.Closeable?) {
        try { c?.close() } catch (_: Exception) {}
    }
}
