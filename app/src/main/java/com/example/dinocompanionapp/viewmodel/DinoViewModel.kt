package com.example.dinocompanionapp.viewmodel

import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.AndroidViewModel
import com.example.dinocompanionapp.bluetooth.BluetoothManager
import com.example.dinocompanionapp.data.BtState
import com.example.dinocompanionapp.data.DinoInfo
import com.example.dinocompanionapp.data.DinoProtocol
import com.example.dinocompanionapp.data.audio.MediaSessionManager
import com.example.dinocompanionapp.data.audio.MediaState
import com.example.dinocompanionapp.data.audio.MusicManager
import com.example.dinocompanionapp.data.audio.VolumeManager
import com.example.dinocompanionapp.managers.DinoBatteryManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import com.example.dinocompanionapp.managers.DinoLightingManager
import com.example.dinocompanionapp.managers.DinoModeManager
import com.example.dinocompanionapp.managers.DinoSceneManager
//
import com.example.dinocompanionapp.repository.DinoRepository
import java.util.TimeZone
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile

/**
 *
 * 📌 MÉTODOS EN DinoColorsViewModel (Módulo de UI/Colors):
 *
 * 1. streamColorLive(color)
 *    - Uso: ColorPicker / Sliders (mientras el usuario ARRASTRA el dedo).
 *    - Qué hace: Envía el color a 'colorStreamChannel' (con throttle/sample de 60ms).
 *    - Persistencia: NO guarda en SharedPreferences ni altera el estado permanente.
 *
 * 2. sendColorFinal(r, g, b) [o sendColor(color, persistir = true)]
 *    - Uso: Al SOLTAR el slider, seleccionar un Preset o activar un Favorito.
 *    - Qué hace: Pasa el color al canal, guarda el color en 'repository', activa
 *      dinoEncendido = true y fuerza el modoActual = 0 (Estático).
 *    - Persistencia: SÍ guarda permanentemente en SharedPreferences.
 *
 * 3. sendCurrentColor()
 *    - Uso: Reaplicar el color guardado manualmente activando estados de encendido.
 *    - Qué hace: Sincroniza 'dinoEncendido' y 'modoActual' en repositorios, y manda
 *      el color actual + brillo por el stream.
 *
 * -----------------------------------------------------------------------------
 * 📌 MÉTODOS EN DinoLightingManager (Módulo Directo/Hardware):
 *
 * 4. lightingManager.sendColor(color)
 *    - Uso: Usado internamente por el 'colorStreamChannel' y respuestas a eventos
 *      del firmware (ej: reactivarColorActual).
 *    - Qué hace: Transforma a RGB "$r,$g,$b" y lo envía INMEDIATAMENTE por Bluetooth.
 *    - Persistencia: NO altera SharedPreferences ni pasa por colas de retardo.
 */

class DinoViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repository = DinoRepository(appContext)

    var ultimoModoId by mutableIntStateOf(
        repository.getUltimoModoId()
    )
        private set

    val bluetoothManager = BluetoothManager(appContext)
    val mediaSessionManager = MediaSessionManager(appContext)

    private val lightingManager = DinoLightingManager(
        bluetoothManager = bluetoothManager,
        repository = repository,
        scope = viewModelScope
    )
     val modeManager = DinoModeManager(
        bluetoothManager = bluetoothManager,
        repository = repository,
        lightingManager = lightingManager,
        scope = viewModelScope,
        onModoActualChanged = { modoActual = it },
        onUltimoModoChanged = { ultimoModoId = it },
        onDinoEncendidoChanged = { dinoEncendido = it },
        onAnimStateChanged = { animState = it }
    )
     val sceneManager = DinoSceneManager(
        bluetoothManager = bluetoothManager,
        scope = viewModelScope,
        onDinoEncendidoChanged = { dinoEncendido = it },
        onModoActualChanged = { modoActual = it },
        onUltimaEscenaChanged = {
            ultimaEscenaId = it
            repository.saveUltimaEscenaId(it)
        }
    )

    // Guardar el ID de la última escena seleccionada
    var ultimaEscenaId by mutableLongStateOf(
        repository.getUltimaEscenaId()
    )
        private set

    // --Guardar nombre del dino
    var dinoName by mutableStateOf(
        repository.getDinoName()
    )
        private set

    // -- estados de la bateria
    var ultimoRaw by mutableStateOf<Int?>(null)
    var ultimoVoltaje by mutableStateOf<Float?>(null)

    private val batteryManager = DinoBatteryManager(bluetoothManager)

    // --- ESTADOS DE HOME / GLOBAL ---
    var bateria by mutableIntStateOf(-1)
        private set


    var estadoBateria by mutableStateOf("Normal")
        private set

    var modoActual by mutableIntStateOf(
        repository.getModoActual()
    )
        private set

    var dinoEncendido by mutableStateOf(
        repository.isDinoEncendido()
    )
        private set


    // --- Tiempo
    private var timeSyncJob: Job? = null

    // --- ESTADOS DE MODESSCREEN ---

    var animState by mutableStateOf(modoActual != 0)
        private set

    // --Estados para el manejo del audio
    var mediaState by mutableStateOf(MediaState())
        private set

    var dinoInfo by mutableStateOf(DinoInfo())
        private set
    // Fix 2: control de duración enviada por track
    private var ultimaDuracionEnviada: Long = -1L
    val musicManager = MusicManager()
    private var heartbeatJob: Job? = null
    private var estaReproduciendo = false
    private var ultimoEstado: String = ""
    private val appNameCache = mutableMapOf<String, String>()
    private var ultimoTituloEnviado: String = ""
    private val volumeManager = VolumeManager(appContext)

    // --- ESTADO PANZA (global) ---
    fun setPanza(enabled: Boolean) {
        panzaOn = enabled
        repository.savePanzaOn(enabled)
        viewModelScope.launch {
            bluetoothManager.send(
                if (enabled) DinoProtocol.PANZA_ON else DinoProtocol.PANZA_OFF
            )
        }
    }

    // --- ESTADO DE FIESTA / PANZA ---

    var fiestaStyle by mutableIntStateOf(repository.getFiestaStyle())
        private set

    var autoFiesta by mutableStateOf(repository.getAutoFiesta())
        private set

    var panzaOn by mutableStateOf(repository.getPanzaOn())
        private set

    init {
        bluetoothManager.updateDeviceName(dinoName)
        configurarBluetooth()
        configurarBateria()
        configurarMediaSession()
        intentarAutoConexion()
//        configurarVolumen()
        observarEstadoBluetooth()
    }

    /**
     * Llama a esto mientras ARRASTRAS el dedo en el ColorPicker.
     * Es ultra ligero y no satura el Bluetooth ni crea corrutinas descontroladas.
     */
    fun intentarAutoConexion() {
        viewModelScope.launch {
            if (!bluetoothManager.isConnected() &&
                bluetoothManager.state == BtState.DISCONNECTED
            ) {
                bluetoothManager.connect()
            }
        }
    }


    private fun configurarBluetooth() {
        bluetoothManager.onMessageReceived = { mensaje ->
            procesarMensajeESP32(mensaje)
        }

        bluetoothManager.onConnectionLost = {
            animState = false
            batteryManager.clearBattery()
            detenerHeartbeat()
        }
    }


// --- ESTADO DE MÚSICA ---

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
            appNameCache[pkg] = pkg  // cachea el fallback también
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

        // Sin media: solo enviar UNA VEZ en la transición (no en cada heartbeat)
        if (estado == DinoProtocol.ESTADO_STOPPED) {
            if (ultimoEstado != DinoProtocol.ESTADO_STOPPED) {
                ultimoEstado = DinoProtocol.ESTADO_STOPPED
                val cmd = "${DinoProtocol.MUSIC_SONG}|||00:00|00:00|||" +
                        "${DinoProtocol.ESTADO_STOPPED}|0|0"
                Log.d("DINO_SONG", "→ $cmd (stopped)")
                viewModelScope.launch { bluetoothManager.send(cmd) }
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
        viewModelScope.launch { bluetoothManager.send(cmd) }
        ultimoEstado = estado
        ultimoTituloEnviado = media.title
        if (media.duration > 0) ultimaDuracionEnviada = media.duration
    }

// --- HEARTBEAT 2s ---

    private fun iniciarHeartbeat() {
        detenerHeartbeat()
        heartbeatJob = viewModelScope.launch {
            while (isActive) {
                // Bug B' + C: leer del sistema, no del cache.
                // Si la duración llegó tarde o un callback se perdió,
                // este refresh lo corrige dentro de 2s.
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
    private fun configurarBateria() {
        batteryManager.onBatteryChanged = { battery ->
            bateria = battery.porcentaje
            estadoBateria = battery.estado
            ultimoRaw = battery.raw
            ultimoVoltaje = battery.voltaje
        }

        batteryManager.start()
    }

    private fun observarEstadoBluetooth() {
        viewModelScope.launch {
            snapshotFlow { bluetoothManager.state }
                .distinctUntilChanged()
                .collect { state ->
                    if (state == BtState.CONNECTED) {
                        iniciarSincronizacionTiempo()
                        iniciarHeartbeat()          // ← NUEVO
                    } else {
                        detenerSincronizacionTiempo()
                        detenerHeartbeat()          // ← NUEVO
                        batteryManager.clearBattery()
                    }
                }
        }
    }

    private fun iniciarSincronizacionTiempo() {
        detenerSincronizacionTiempo()
        timeSyncJob = viewModelScope.launch {
            while (isActive) {
                try {
                    val epochUtc = System.currentTimeMillis() / 1000L
                    val offsetSeconds = TimeZone.getDefault()
                        .getOffset(System.currentTimeMillis()) / 1000L
                    val epochLocal = epochUtc + offsetSeconds

                    bluetoothManager.send(DinoProtocol.TIME + epochLocal)
                    Log.d("DINO_TIME", "TIME|$epochLocal")
                } catch (e: Exception) {
                    Log.e("DINO_TIME", "Error enviando TIME: ${e.message}")
                }
                delay(10_000L)
            }
        }
    }

    private fun detenerSincronizacionTiempo() {
        timeSyncJob?.cancel()
        timeSyncJob = null
    }

    private fun procesarMensaje(mensaje: String) {

        if (
            mensaje.startsWith(DinoProtocol.BATTERY_RESPONSE) ||
            mensaje.startsWith("BATINFO|")
        ) {
            batteryManager.processMessage(mensaje)
            return
        }
        // PANZA|0 / PANZA|1  → broadcast de estado
        // PANZA|ON / PANZA|OFF / PANZA|TOGGLE → eco de comando, ignorar
        if (mensaje.startsWith(DinoProtocol.PANZA_RESPONSE)) {
            val payload = mensaje.removePrefix(DinoProtocol.PANZA_RESPONSE).trim()
            when (payload) {
                "0" -> { panzaOn = false; repository.savePanzaOn(false) }
                "1" -> { panzaOn = true;  repository.savePanzaOn(true)  }
                else -> { /* ON / OFF / TOGGLE → eco, ignorar */ }
            }
            return
        }

        when {
            mensaje.contains("HELLO") ||
                    mensaje.startsWith(DinoProtocol.HELLO_RESPONSE) -> {
                Log.d("DINO_ESP32", "Firmware iniciado: $mensaje")

                viewModelScope.launch {
                    bluetoothManager.send(DinoProtocol.BATTERY)
                    enviarEstadoMusica(prioridad = true)

                }
            }

            mensaje.startsWith(DinoProtocol.ACK) -> {
                Log.d("DINO_ESP32", mensaje)
            }

            mensaje.startsWith(DinoProtocol.INFO) -> {
                Log.d("DINO_ESP32", mensaje)
            }

            mensaje.startsWith(DinoProtocol.ERROR) -> {
                Log.e("DINO_ESP32", mensaje)
            }

            mensaje.startsWith(DinoProtocol.GET_SONG) -> {
                Log.d("DINO_ESP32", "GET_SONG recibido")
                enviarEstadoMusica(prioridad = true)
            }


            else -> {
                Log.d("DINO_ESP32", mensaje)
            }
        }
    }

    private fun procesarMensajeESP32(mensaje: String) {
        procesarMensaje(mensaje)
    }

    // --- ACCIONES DE ENERGÍA Y CONEXIÓN ---

    fun turnOffDino() {
        dinoEncendido = false
        animState = false
        modoActual = 0
        repository.saveDinoEncendido(false)
        repository.saveModoActual(0)
        viewModelScope.launch {
            bluetoothManager.send("0")
        }
    }


    fun hasBtPermission(): Boolean {
        return bluetoothManager.hasBtPermission()
    }


    // --- ACCIONES DE COLORES ---
    fun actualizarDinoEncendido(encendido: Boolean) {
        dinoEncendido = encendido
        repository.saveDinoEncendido(encendido)
    }

    fun actualizarModoActual(modo: Int) {
        modoActual = modo
        repository.saveModoActual(modo)
    }

    fun reactivarColorActual() {
        val color = Color(
            repository.getCurrentColor(Color.Red.toArgb())
        )
        val brillo = repository.getBrilloColor()
        dinoEncendido = true
        modoActual = 0
        repository.saveDinoEncendido(true)
        repository.saveModoActual(0)
        lightingManager.sendColor(color)
        lightingManager.sendBrightness(brillo.toInt())
    }
    
    fun sendBrightness(value: Int) {
        lightingManager.sendBrightness(value)
    }
    
    // --- ACCIONES DE MODOS ---
    fun stopAnimation() {
        animState = false
        turnOffDino()
    }
    // --- ACCIONES DE FIESTA / PANZA ---

    fun actualizarFiestaStyle(style: Int) {
        if (style !in 0..2) return
        fiestaStyle = style
        repository.saveFiestaStyle(style)
        viewModelScope.launch {
            bluetoothManager.send(DinoProtocol.FIESTASTYLE + style)
        }
    }

    fun actualizarAutoFiesta(enabled: Boolean) {
        autoFiesta = enabled
        repository.saveAutoFiesta(enabled)
        viewModelScope.launch {
            bluetoothManager.send(
                DinoProtocol.AUTOFIESTA + if (enabled) "1" else "0"
            )
        }
    }

    fun actualizarPanza(enabled: Boolean) {
        panzaOn = enabled
        repository.savePanzaOn(enabled)
        viewModelScope.launch {
            bluetoothManager.send(
                if (enabled) DinoProtocol.PANZA_ON else DinoProtocol.PANZA_OFF
            )
        }
    }




    // --- ACCIONES DE ESCENAS ---

    // Función para reactivar la última escena si entramos estando apagados
    fun reactivarUltimaEscena() {
        val escena = if (ultimaEscenaId != -1L) {
            repository.cargarTodasLasEscenas()
                .find { it.id == ultimaEscenaId }
        } else {
            null
        }

        sceneManager.reactivarUltimaEscena(
            ultimaEscenaId = ultimaEscenaId,
            ultimaEscena = escena
        )
    }


    // -- Personalizacion
    suspend fun changeDinoName(name: String) {
        bluetoothManager.send(
            DinoProtocol.SET_NAME + name
        )
    }

    suspend fun restartDino() {
        bluetoothManager.send(
            DinoProtocol.RESTART
        )
    }

    fun cambiarNombreDesdeUI(nombre: String) {
        viewModelScope.launch {
            changeDinoName(nombre)
            delay(500.milliseconds)
            restartDino()
            // Actualiza inmediatamente la app
            dinoName = nombre
            repository.saveDinoName(nombre)
        }
    }

    // --- CONFIGURACIÓN de sonido---
    fun Long.formatAsTime(): String {
        val totalSegundos = this / 1000
        val minutos = totalSegundos / 60
        val segundos = totalSegundos % 60
        return String.format("%02d:%02d", minutos, segundos)
    }



    // Fix 1 + Fix 4: llamar desde HomeScreen ON_RESUME
    fun onAppForeground() {
        forzarA2DPConnect()
        if (bluetoothManager.state == BtState.CONNECTED) {
            enviarEstadoMusica(prioridad = true)
        }
    }

    // Fix 4: forzar conexión A2DP (equivale a "Usar para multimedia" en ajustes BT)
    // BluetoothA2dp.connect(BluetoothDevice) is @hide in AOSP.
    // Reflection is the only way to invoke it from app code without
    // BLUETOOTH_PRIVILEGED. Do not replace with a direct call.
    fun forzarA2DPConnect() {
        if (!hasBtPermission()) return

        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        if (!adapter.isEnabled) return

        try {
            val device = adapter.bondedDevices.firstOrNull {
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
                            val connectMethod = BluetoothA2dp::class.java.getDeclaredMethod(
                                "connect",
                                BluetoothDevice::class.java
                            )
                            connectMethod.isAccessible = true
                            val r = connectMethod.invoke(a2dp, device) as Boolean
                            Log.d("DINO_A2DP", "connect(${device.name}) = $r")
                        } catch (e: SecurityException) {
                            Log.e("DINO_A2DP", "Sin permiso: ${e.message}")
                        } catch (e: Exception) {
                            Log.e("DINO_A2DP", "Error al forzar conexión A2DP: ${e.message}")
                        }

                        // Cerrar el proxy 3s después (el connect es async)
                        viewModelScope.launch {
                            delay(3000L)
                            try {
                                adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                            } catch (_: Exception) {}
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

    private fun configurarMediaSession() {
        musicManager.onSongChanged = { media ->
            Log.d("DINO_SONG", "Track cambió: ${media.title}")
            enviarEstadoMusica(prioridad = true)
        }

        musicManager.onPlaybackChanged = { playing ->
            estaReproduciendo = playing
            Log.d("DINO_SONG", "Playback: $playing")
            enviarEstadoMusica(prioridad = true)
        }

        mediaSessionManager.onMediaChanged = { media ->
            mediaState = media
            musicManager.update(media)

            // Fix 2: duration tardía
            if (media.duration > 0 &&
                media.title.isNotBlank() &&
                media.duration != ultimaDuracionEnviada
            ) {
                ultimaDuracionEnviada = media.duration
                enviarEstadoMusica(prioridad = true)
            }
            // Cambio de track (título distinto al último enviado)
            else if (media.title != ultimoTituloEnviado) {
                enviarEstadoMusica(prioridad = true)
            }
        }

        mediaSessionManager.start()
    }

    fun hasAudioPermission(): Boolean {
        return mediaSessionManager.hasNotificationAccess()
    }

    fun requestAudioPermission() {
        mediaSessionManager.requestNotificationAccess()
    }

    private fun configurarVolumen() {
        volumeManager.onVolumeChanged = { volume ->
            Log.d("DINO_VOLUME_VM", "$volume%")
            viewModelScope.launch {
                bluetoothManager.send(
                    DinoProtocol.VOLUME + volume)
            }
        }
        volumeManager.start()
    }
}







