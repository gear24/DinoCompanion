package com.example.dinocompanionapp.data


import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.viewModelScope
import com.example.dinocompanionapp.managers.DinoBatteryManager
import com.example.dinocompanionapp.managers.DinoLightingManager
import com.example.dinocompanionapp.managers.DinoModeManager
import com.example.dinocompanionapp.managers.DinoSceneManager
import com.example.dinocompanionapp.repository.DinoRepository
import com.example.dinocompanionapp.services.DinoForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

import kotlin.time.Duration.Companion.milliseconds
import com.example.dinocompanionapp.bluetooth.BluetoothManager
import com.example.dinocompanionapp.data.BtState
import com.example.dinocompanionapp.data.DinoInfo
import com.example.dinocompanionapp.data.DinoProtocol
import com.example.dinocompanionapp.data.MensajesDino
import com.example.dinocompanionapp.data.audio.MediaSessionManager
import com.example.dinocompanionapp.data.audio.MediaState

/**
 * Contenedor central (application-scoped) que sobrevive a la destrucción
 * del ViewModel y permite que la conexión SPP y los jobs de sincronización
 * sigan activos cuando la app está en segundo plano.
 */
class DinoRuntime(application: Application) {

    private val appContext = application.applicationContext
    private val app = application

    val repository = DinoRepository(appContext)

    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val bluetoothManager = BluetoothManager(appContext)
    val mediaSessionManager = MediaSessionManager(appContext)

    private val lightingManager = DinoLightingManager(
        bluetoothManager = bluetoothManager,
        repository = repository,
        scope = runtimeScope
    )

    val modeManager = DinoModeManager(
        bluetoothManager = bluetoothManager,
        repository = repository,
        lightingManager = lightingManager,
        scope = runtimeScope,
        onModoActualChanged = { modoActual = it },
        onUltimoModoChanged = { ultimoModoId = it },
        onDinoEncendidoChanged = { dinoEncendido = it },
        onAnimStateChanged = { animState = it }
    )

    val sceneManager = DinoSceneManager(
        bluetoothManager = bluetoothManager,
        scope = runtimeScope,
        onDinoEncendidoChanged = { dinoEncendido = it },
        onModoActualChanged = { modoActual = it },
        onUltimaEscenaChanged = {
            ultimaEscenaId = it
            repository.saveUltimaEscenaId(it)
        }
    )

    private val batteryManager = DinoBatteryManager(bluetoothManager)

    // ---------- ESTADO ----------
    var ultimoModoId by mutableIntStateOf(repository.getUltimoModoId()); private set
    var ultimaEscenaId by mutableLongStateOf(repository.getUltimaEscenaId()); private set
    var dinoName by mutableStateOf(repository.getDinoName()); private set
    var bateria by mutableIntStateOf(-1); private set
    var estadoBateria by mutableStateOf("Normal"); private set
    var ultimoRaw by mutableStateOf<Int?>(null)
    var ultimoVoltaje by mutableStateOf<Float?>(null)
    var modoActual by mutableIntStateOf(repository.getModoActual()); private set
    var dinoEncendido by mutableStateOf(repository.isDinoEncendido()); private set
    var animState by mutableStateOf(modoActual != 0); private set
    var mediaState by mutableStateOf(MediaState()); private set
    var dinoInfo by mutableStateOf(DinoInfo()); private set
    var fiestaStyle by mutableIntStateOf(repository.getFiestaStyle()); private set
    var autoFiesta by mutableStateOf(repository.getAutoFiesta()); private set
    var panzaOn by mutableStateOf(repository.getPanzaOn()); private set
    var stopOnTaskRemoved by mutableStateOf(repository.getStopOnTaskRemoved()); private set

    // ---------- ESTADO INTERNO ----------
    private var timeSyncJob: Job? = null
    private var heartbeatJob: Job? = null
    private var estaReproduciendo = false
    private var ultimoEstado: String = ""
    private var ultimoTituloEnviado: String = ""
    private var ultimaDuracionEnviada: Long = -1L
    private val appNameCache = mutableMapOf<String, String>()
    private val serviceMutex = Mutex()

    // Para rotación de mensajes
    private var indiceMensaje: Int = (System.currentTimeMillis() / 1000L).toInt()
    private var ultimoCambioMensaje: Long = System.currentTimeMillis()
    private val INTERVALO_ROTACION_MS = 3L * 60L * 60L * 1000L  // 3h

    init {
        bluetoothManager.updateDeviceName(dinoName)
        configurarBluetooth()
        configurarBateria()
        configurarMediaSession()
        observarEstadoBluetooth()
        observarModoParaMensajes()
        intentarAutoConexion()
    }

    // ---------- CONEXIÓN ----------
    fun intentarAutoConexion() {
        runtimeScope.launch {
            if (!bluetoothManager.isConnected() &&
                bluetoothManager.state == BtState.DISCONNECTED
            ) {
                bluetoothManager.connect()
            }
        }
    }

    fun hasBtPermission(): Boolean = bluetoothManager.hasBtPermission()

    fun disconnect() {
        bluetoothManager.disconnect()
    }

    private fun configurarBluetooth() {
        bluetoothManager.onMessageReceived = { mensaje -> procesarMensaje(mensaje) }
        bluetoothManager.onConnectionLost = {
            animState = false
            batteryManager.clearBattery()
            detenerHeartbeat()
            actualizarNotificacion()
        }
    }

    private fun configurarBateria() {
        batteryManager.onBatteryChanged = { battery ->
            bateria = battery.porcentaje
            estadoBateria = battery.estado
            ultimoRaw = battery.raw
            ultimoVoltaje = battery.voltaje
            actualizarNotificacion()
        }
        batteryManager.start()
    }

    private fun observarEstadoBluetooth() {
        runtimeScope.launch {
            kotlinx.coroutines.flow.flow {
                var last = bluetoothManager.state
                emit(last)
                while (true) {
                    kotlinx.coroutines.delay(150)
                    val cur = bluetoothManager.state
                    if (cur != last) { last = cur; emit(cur) }
                }
            }.collect { state ->
                when (state) {
                    BtState.CONNECTED -> {
                        iniciarSincronizacionTiempo()
                        iniciarHeartbeat()
                        // Nueva sesión → mensaje nuevo
                        indiceMensaje = (indiceMensaje + 1).mod(MensajesDino.LISTA.size)
                        ultimoCambioMensaje = System.currentTimeMillis()
                        iniciarServicio()
                    }
                    BtState.DISCONNECTED -> {
                        detenerSincronizacionTiempo()
                        detenerHeartbeat()
                        batteryManager.clearBattery()
                        //detenerServicio()
                    }
                    else -> Unit
                }
                actualizarNotificacion()
            }
        }
    }

    // ---------- TIEMPO ----------
    private fun iniciarSincronizacionTiempo() {
        detenerSincronizacionTiempo()
        timeSyncJob = runtimeScope.launch {
            while (isActive) {
                try {
                    val epochUtc = System.currentTimeMillis() / 1000L
                    val offset = java.util.TimeZone.getDefault()
                        .getOffset(System.currentTimeMillis()) / 1000L
                    val epochLocal = epochUtc + offset
                    bluetoothManager.send(DinoProtocol.TIME + epochLocal)
                    Log.d("DINO_TIME", "TIME|$epochLocal")
                } catch (e: Exception) {
                    Log.e("DINO_TIME", "Error TIME: ${e.message}")
                }
                delay(10_000L)
            }
        }
    }

    private fun detenerSincronizacionTiempo() {
        timeSyncJob?.cancel()
        timeSyncJob = null
    }

    // ---------- HEARTBEAT SONG ----------
    private fun iniciarHeartbeat() {
        detenerHeartbeat()
        heartbeatJob = runtimeScope.launch {
            while (isActive) {
                mediaSessionManager.refreshMediaState()?.let { fresh ->
                    mediaState = fresh
                }
                enviarEstadoMusica(prioridad = false)
                delay(2_000L)
            }
        }
    }

    private fun detenerHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun estadoActual(): String {
        val media = mediaState
        if (media.title.isBlank()) return DinoProtocol.ESTADO_STOPPED
        return if (media.isPlaying) DinoProtocol.ESTADO_PLAYING
        else DinoProtocol.ESTADO_PAUSED
    }

    private fun getAppName(pkg: String): String {
        if (pkg.isBlank()) return ""
        appNameCache[pkg]?.let { return it }
        return try {
            val pm = appContext.packageManager
            @Suppress("DEPRECATION")
            val info = pm.getApplicationInfo(pkg, 0)
            val label = pm.getApplicationLabel(info).toString()
            appNameCache[pkg] = label
            label
        } catch (e: Exception) {
            appNameCache[pkg] = pkg
            pkg
        }
    }

    private fun formatearMs(ms: Long): String {
        val totalSeg = ms / 1000
        return String.format("%02d:%02d", totalSeg / 60, totalSeg % 60)
    }

    fun enviarEstadoMusica(prioridad: Boolean = false) {
        if (bluetoothManager.state != BtState.CONNECTED) return

        val media = mediaState
        val estado = estadoActual()

        if (estado == DinoProtocol.ESTADO_STOPPED) {
            if (ultimoEstado != DinoProtocol.ESTADO_STOPPED) {
                ultimoEstado = DinoProtocol.ESTADO_STOPPED
                val cmd = "${DinoProtocol.MUSIC_SONG}|||00:00|00:00|||" +
                        "${DinoProtocol.ESTADO_STOPPED}|0|0"
                if (prioridad) Log.d("DINO_SONG", "→ $cmd (stopped)")
                runtimeScope.launch { bluetoothManager.send(cmd) }
            }
            return
        }

        val app = media.appName.ifBlank { getAppName(media.packageName) }
        val cmd = buildString {
            append(DinoProtocol.MUSIC_SONG)
            append(media.title)
            append('|').append(media.artist)
            append('|').append(formatearMs(media.position))
            append('|').append(formatearMs(media.duration))
            append('|').append(media.packageName)
            append('|').append(app)
            append('|').append(estado)
            append('|').append(media.position)
            append('|').append(media.duration)
        }

        if (prioridad) Log.d("DINO_SONG", "→ $cmd [prioridad]")
        runtimeScope.launch { bluetoothManager.send(cmd) }
        ultimoEstado = estado
        ultimoTituloEnviado = media.title
        if (media.duration > 0) ultimaDuracionEnviada = media.duration
    }

    // ---------- MEDIA ----------
    private fun configurarMediaSession() {
        musicManagerHook()

        mediaSessionManager.onMediaChanged = { media ->
            mediaState = media
            musicManagerUpdate(media)

            if (media.duration > 0 &&
                media.title.isNotBlank() &&
                media.duration != ultimaDuracionEnviada
            ) {
                ultimaDuracionEnviada = media.duration
                enviarEstadoMusica(prioridad = true)
            } else if (media.title != ultimoTituloEnviado) {
                enviarEstadoMusica(prioridad = true)
            }
            actualizarNotificacion()
        }

        mediaSessionManager.start()
    }

    // Acoplamiento mínimo con MusicManager (se setea desde el ViewModel
    // legado, pero el Runtime solo lo usa como puente si alguien lo necesita).
    private var musicManagerOnSongChanged: ((MediaState) -> Unit)? = null
    private var musicManagerOnPlaybackChanged: ((Boolean) -> Unit)? = null
    private var musicManagerUpdateFn: ((MediaState) -> Unit)? = null

    fun hookMusicManager(
        onSong: (MediaState) -> Unit,
        onPlayback: (Boolean) -> Unit,
        update: (MediaState) -> Unit
    ) {
        musicManagerOnSongChanged = onSong
        musicManagerOnPlaybackChanged = onPlayback
        musicManagerUpdateFn = update
    }

    private fun musicManagerHook() {
        musicManagerOnSongChanged?.let { cb ->
            // Ver nota: el ViewModel inyecta el callback real al construir.
        }
    }

    private fun musicManagerUpdate(media: MediaState) {
        musicManagerUpdateFn?.invoke(media)
    }

    fun hasAudioPermission(): Boolean = mediaSessionManager.hasNotificationAccess()
    fun requestAudioPermission() = mediaSessionManager.requestNotificationAccess()

    // ---------- MENSAJES (parseo ESP32) ----------
    private fun procesarMensaje(mensaje: String) {
        if (mensaje.startsWith(DinoProtocol.BATTERY_RESPONSE) ||
            mensaje.startsWith("BATINFO|")
        ) {
            batteryManager.processMessage(mensaje)
            return
        }

        if (mensaje.startsWith(DinoProtocol.PANZA_RESPONSE)) {
            val payload = mensaje.removePrefix(DinoProtocol.PANZA_RESPONSE).trim()
            when (payload) {
                "0" -> { panzaOn = false; repository.savePanzaOn(false) }
                "1" -> { panzaOn = true;  repository.savePanzaOn(true)  }
                else -> Unit
            }
            actualizarNotificacion()
            return
        }

        when {
            mensaje.contains("HELLO") || mensaje.startsWith(DinoProtocol.HELLO_RESPONSE) -> {
                Log.d("DINO_ESP32", "Firmware iniciado: $mensaje")
                runtimeScope.launch {
                    bluetoothManager.send(DinoProtocol.BATTERY)
                    enviarEstadoMusica(prioridad = true)
                }
            }
            mensaje.startsWith(DinoProtocol.ACK) -> Log.d("DINO_ESP32", mensaje)
            mensaje.startsWith(DinoProtocol.INFO) -> Log.d("DINO_ESP32", mensaje)
            mensaje.startsWith(DinoProtocol.ERROR) -> Log.e("DINO_ESP32", mensaje)
            mensaje.startsWith(DinoProtocol.GET_SONG) -> {
                Log.d("DINO_ESP32", "GET_SONG recibido")
                enviarEstadoMusica(prioridad = true)
            }
            else -> Log.d("DINO_ESP32", mensaje)
        }
    }

    // ---------- ACCIONES ----------
    fun turnOffDino() {
        dinoEncendido = false
        animState = false
        modoActual = 0
        repository.saveDinoEncendido(false)
        repository.saveModoActual(0)
        runtimeScope.launch { bluetoothManager.send("0") }
        actualizarNotificacion()
    }

    fun stopAnimation() {
        animState = false
        turnOffDino()
    }

    fun actualizarDinoEncendido(encendido: Boolean) {
        dinoEncendido = encendido
        repository.saveDinoEncendido(encendido)
    }

    fun actualizarModoActual(modo: Int) {
        modoActual = modo
        repository.saveModoActual(modo)
        actualizarNotificacion()
    }

    fun reactivarColorActual() {
        val color = androidx.compose.ui.graphics.Color(
            repository.getCurrentColor(android.graphics.Color.RED)
        )
        val brillo = repository.getBrilloColor()
        dinoEncendido = true
        modoActual = 0
        repository.saveDinoEncendido(true)
        repository.saveModoActual(0)
        lightingManager.sendColor(color)
        lightingManager.sendBrightness(brillo.toInt())
    }

    fun sendBrightness(value: Int) = lightingManager.sendBrightness(value)

    fun actualizarFiestaStyle(style: Int) {
        if (style !in 0..2) return
        fiestaStyle = style
        repository.saveFiestaStyle(style)
        runtimeScope.launch { bluetoothManager.send(DinoProtocol.FIESTASTYLE + style) }
        actualizarNotificacion()
    }

    fun actualizarAutoFiesta(enabled: Boolean) {
        autoFiesta = enabled
        repository.saveAutoFiesta(enabled)
        runtimeScope.launch {
            bluetoothManager.send(DinoProtocol.AUTOFIESTA + if (enabled) "1" else "0")
        }
    }

    fun actualizarPanza(enabled: Boolean) {
        panzaOn = enabled
        repository.savePanzaOn(enabled)
        runtimeScope.launch {
            bluetoothManager.send(if (enabled) DinoProtocol.PANZA_ON else DinoProtocol.PANZA_OFF)
        }
        actualizarNotificacion()
    }

    fun reactivarUltimaEscena() {
        val escena = if (ultimaEscenaId != -1L) {
            repository.cargarTodasLasEscenas().find { it.id == ultimaEscenaId }
        } else null

        sceneManager.reactivarUltimaEscena(
            ultimaEscenaId = ultimaEscenaId,
            ultimaEscena = escena
        )
    }

    suspend fun changeDinoName(name: String) {
        bluetoothManager.send(DinoProtocol.SET_NAME + name)
    }

    suspend fun restartDino() {
        bluetoothManager.send(DinoProtocol.RESTART)
    }

    fun cambiarNombreDesdeUI(nombre: String) {
        runtimeScope.launch {
            changeDinoName(nombre)
            delay(500.milliseconds)
            restartDino()
            dinoName = nombre
            repository.saveDinoName(nombre)
        }
    }

    fun onAppForeground() {
        forzarA2DPConnect()
        if (bluetoothManager.state == BtState.CONNECTED) {
            enviarEstadoMusica(prioridad = true)
            actualizarNotificacion()
        }
    }

    // ---------- A2DP ----------
    fun forzarA2DPConnect() {
        if (!hasBtPermission()) return

        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        if (!adapter.isEnabled) return

        try {
            val device: BluetoothDevice = adapter.bondedDevices.firstOrNull {
                it.name == dinoName || it.name == "Dino"
            } ?: run {
                Log.d("DINO_A2DP", "No paired device para '$dinoName'")
                return
            }

            adapter.getProfileProxy(
                appContext,
                object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        if (profile != BluetoothProfile.A2DP) return
                        try {
                            val a2dp = proxy as BluetoothA2dp
                            val m = BluetoothA2dp::class.java.getDeclaredMethod(
                                "connect", BluetoothDevice::class.java
                            )
                            m.isAccessible = true
                            val r = m.invoke(a2dp, device) as Boolean
                            Log.d("DINO_A2DP", "connect(${device.name}) = $r")
                        } catch (e: SecurityException) {
                            Log.e("DINO_A2DP", "Sin permiso: ${e.message}")
                        } catch (e: Exception) {
                            Log.e("DINO_A2DP", "Error A2DP: ${e.message}")
                        }
                        runtimeScope.launch {
                            delay(3000L)
                            try { adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy) } catch (_: Exception) {}
                        }
                    }
                    override fun onServiceDisconnected(profile: Int) {}
                },
                BluetoothProfile.A2DP
            )
        } catch (e: SecurityException) {
            Log.e("DINO_A2DP", "Permission denied: ${e.message}")
        }
    }

    // ---------- TOGGLE STOP ----------
    fun actualizarStopOnTaskRemoved(enabled: Boolean) {
        stopOnTaskRemoved = enabled
        repository.saveStopOnTaskRemoved(enabled)
    }

    // ---------- NOTIFICACIÓN ----------
    fun notificacionTitulo(): String {
        val estadoEmoji = when (bluetoothManager.state) {
            BtState.CONNECTED -> "🟢 Conectado"
            BtState.CONNECTING -> "🟡 Conectando…"
            BtState.RECONNECTING -> "🟠 Reconectando…"
            BtState.ERROR -> "❌ Sin conexión"
            BtState.DISCONNECTED -> "🔴 Desconectado"
        }
        return if (bateria >= 0 && bluetoothManager.state == BtState.CONNECTED) {
            "$estadoEmoji · $bateria%"
        } else {
            estadoEmoji
        }
    }

    fun notificacionBody(): String {
        return when (bluetoothManager.state) {
            BtState.CONNECTED -> {
                when {
                    modoActual == 0 -> "😴 Dino está dormido"
                    modoActual == 8 -> {
                        val estilo = when (fiestaStyle) {
                            0 -> "Vúmetro"
                            1 -> "Beat Flash"
                            2 -> "Olas"
                            else -> "Fiesta"
                        }
                        "🎉 Modo Fiesta · $estilo"
                    }
                    bateria in 0..19 -> "🪫 Batería baja · ${mensajeRotativo()}"
                    else -> mensajeRotativo()
                }
            }
            BtState.CONNECTING -> "Buscando a tu Dino…"
            BtState.RECONNECTING -> "Conexión perdida, reintentando…"
            BtState.ERROR -> bluetoothManager.lastError ?: "No pudimos conectar"
            BtState.DISCONNECTED -> "Toca Conectar para buscar a Dino"
        }
    }

    private fun mensajeRotativo(): String {
        val ahora = System.currentTimeMillis()
        if (ahora - ultimoCambioMensaje > INTERVALO_ROTACION_MS) {
            indiceMensaje = (indiceMensaje + 1).mod(MensajesDino.LISTA.size)
            ultimoCambioMensaje = ahora
        }
        return MensajesDino.mensajeEn(indiceMensaje)
    }

    fun notificacionAccion1Label(): String = when (bluetoothManager.state) {
        BtState.DISCONNECTED, BtState.ERROR -> "🔴 Conectar"
        BtState.CONNECTING -> "🟡 Conectando…"
        BtState.CONNECTED -> "🟢 Desconectar"
        BtState.RECONNECTING -> "🟠 Reconectando…"
    }


    fun notificacionAccion1Habilitada(): Boolean =
        bluetoothManager.state == BtState.CONNECTED ||
                bluetoothManager.state == BtState.DISCONNECTED ||
                bluetoothManager.state == BtState.ERROR

    fun notificacionAccion1Ejecutar() {
        when (bluetoothManager.state) {
            BtState.CONNECTED -> bluetoothManager.disconnect()
            BtState.DISCONNECTED, BtState.ERROR -> runtimeScope.launch {
                bluetoothManager.connect()
            }
            else -> Unit
        }
    }
    fun notificacionAccion2Label(): String =
        if (bluetoothManager.state == BtState.CONNECTED) "⛔ Apagar"
        else "✖️ Cerrar"

    fun notificacionAccion2Ejecutar() {
        if (bluetoothManager.state == BtState.CONNECTED) {
            turnOffDino()
        } else {
            bluetoothManager.disconnect()
            detenerServicio()
        }
    }

    private fun observarModoParaMensajes() {
        runtimeScope.launch {
            kotlinx.coroutines.flow.flow {
                var last = modoActual
                emit(last)
                while (true) {
                    delay(250)
                    if (modoActual != last) { last = modoActual; emit(last) }
                }
            }.collect {
                actualizarNotificacion()
            }
        }
    }

    private fun actualizarNotificacion() {
        DinoForegroundService.refresh(appContext)
    }

    // ---------- SERVICIO ----------
    private fun iniciarServicio() {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                appContext, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Log.w("DINO_SERVICE", "POST_NOTIFICATIONS no concedido, servicio no arranca")
                return
            }
        }
        val intent = Intent(appContext, DinoForegroundService::class.java)
        try {
            ContextCompat.startForegroundService(appContext, intent)
        } catch (e: Exception) {
            Log.e("DINO_SERVICE", "startForegroundService: ${e.message}")
        }
    }

    private fun detenerServicio() {
        try {
            appContext.stopService(Intent(appContext, DinoForegroundService::class.java))
        } catch (_: Exception) {}
    }
}