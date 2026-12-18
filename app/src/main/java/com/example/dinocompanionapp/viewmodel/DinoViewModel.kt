package com.example.dinocompanionapp.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.example.dinocompanionapp.DinoApplication
import com.example.dinocompanionapp.data.DinoProtocol
import com.example.dinocompanionapp.data.DinoRuntime
import com.example.dinocompanionapp.data.audio.MusicManager
import com.example.dinocompanionapp.data.audio.VolumeManager

/**
 * Facade delgado sobre DinoRuntime.
 * Toda la API pública (estado + funciones) sigue disponible para la UI,
 * pero la lógica y los managers viven en DinoRuntime (Application-scoped)
 * para sobrevivir a la destrucción del ViewModel.
 */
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

    private val runtime: DinoRuntime = (application as DinoApplication).runtime

    // Música (solo como puente visual para cualquier código legado)
    val musicManager = MusicManager()
    private val volumeManager = VolumeManager(application.applicationContext)

    init {
        runtime.hookMusicManager(
            onSong = { runtime.enviarEstadoMusica(prioridad = true) },
            onPlayback = { runtime.enviarEstadoMusica(prioridad = true) },
            update = { musicManager.update(it) }
        )
    }

    // ---------- GETTERS ----------
    val bluetoothManager get() = runtime.bluetoothManager
    val mediaSessionManager get() = runtime.mediaSessionManager
    val modeManager get() = runtime.modeManager
    val sceneManager get() = runtime.sceneManager

    val ultimoModoId get() = runtime.ultimoModoId
    val ultimaEscenaId get() = runtime.ultimaEscenaId
    val dinoName get() = runtime.dinoName
    val bateria get() = runtime.bateria
    val estadoBateria get() = runtime.estadoBateria
    val ultimoRaw get() = runtime.ultimoRaw
    val ultimoVoltaje get() = runtime.ultimoVoltaje
    val modoActual get() = runtime.modoActual
    val dinoEncendido get() = runtime.dinoEncendido
    val animState get() = runtime.animState
    val mediaState get() = runtime.mediaState
    val dinoInfo get() = runtime.dinoInfo
    val fiestaStyle get() = runtime.fiestaStyle
    val autoFiesta get() = runtime.autoFiesta
    val panzaOn get() = runtime.panzaOn
    val stopOnTaskRemoved get() = runtime.stopOnTaskRemoved

    // ---------- FUNCIONES ----------
    fun intentarAutoConexion() = runtime.intentarAutoConexion()
    fun hasBtPermission() = runtime.hasBtPermission()
    fun turnOffDino() = runtime.turnOffDino()
    fun stopAnimation() = runtime.stopAnimation()
    fun actualizarDinoEncendido(v: Boolean) = runtime.actualizarDinoEncendido(v)
    fun actualizarModoActual(m: Int) = runtime.actualizarModoActual(m)
    fun reactivarColorActual() = runtime.reactivarColorActual()
    fun sendBrightness(v: Int) = runtime.sendBrightness(v)
    fun actualizarFiestaStyle(s: Int) = runtime.actualizarFiestaStyle(s)
    fun actualizarAutoFiesta(e: Boolean) = runtime.actualizarAutoFiesta(e)
    fun actualizarPanza(e: Boolean) = runtime.actualizarPanza(e)
    fun reactivarUltimaEscena() = runtime.reactivarUltimaEscena()
    fun cambiarNombreDesdeUI(n: String) = runtime.cambiarNombreDesdeUI(n)
    fun onAppForeground() = runtime.onAppForeground()
    fun forzarA2DPConnect() = runtime.forzarA2DPConnect()
    fun hasAudioPermission() = runtime.hasAudioPermission()
    fun requestAudioPermission() = runtime.requestAudioPermission()
    fun actualizarStopOnTaskRemoved(e: Boolean) = runtime.actualizarStopOnTaskRemoved(e)
}







