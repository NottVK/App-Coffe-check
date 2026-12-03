package co.agrovision

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import co.agrovision.core.designsystem.theme.AgroAppearance
import co.agrovision.core.designsystem.theme.AgroTheme
import co.agrovision.core.model.settings.OutdoorMode
import co.agrovision.navigation.AgroVisionNavHost
import dagger.hilt.android.AndroidEntryPoint

/**
 * Única actividad de la aplicación.
 *
 * ⚠️ **No la renombres ni la exportes.** El lanzador publicado es
 * `io.ionic.coffee.MainActivity`, y esa continuidad la mantiene el
 * `<activity-alias>` del manifiesto. Ver `PRESERVE.md` §8 y el comentario del
 * manifiesto.
 *
 * ## La regla de producto que gobierna esta clase
 *
 * **Aquí no hay inicio de sesión.** El primer contacto es la cámara, siempre, en
 * el primer arranque y en un dispositivo recién instalado. La cuenta se pide solo
 * al intentar enviar una solicitud de revisión, y con contexto.
 *
 * Un muro de registro al instalar elimina la mayoría de instalaciones antes del
 * primer escaneo: es el error prohibido nº 6 (§23). Si algún día aparece una
 * pantalla de acceso antes de la cámara, algo se rompió.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // Antes de super.onCreate: si no, se ve un parpadeo del tema por defecto
        // en dispositivos lentos, que son la mayoría del parque objetivo.
        installSplashScreen()
        super.onCreate(savedInstanceState)
        val actualizacion = ActualizacionApp(this)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        setContent {
            val appearanceViewModel: AppearanceViewModel = hiltViewModel()
            val preferences by appearanceViewModel.preferences.collectAsStateWithLifecycle()

            val solFuerte = rememberSolFuerte(activo = preferences.outdoorMode == OutdoorMode.AUTO)
            val appearance = preferences.resolveAppearance(solFuerte)

            // Los iconos de la barra de estado siguen a la apariencia de la
            // app, no a la del sistema: con el tema oscuro forzado y el
            // teléfono en claro, quedarían negros sobre negro.
            DisposableEffect(appearance) {
                val style = if (appearance == AgroAppearance.OUTDOOR) {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                } else {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                onDispose { }
            }

            AgroTheme(appearance = appearance) {
                SplashIntro {
                    AgroVisionNavHost(
                        aviso = {
                            if (actualizacion.lista) {
                                BarraActualizacion(actualizacion::instalar, actualizacion::cerrar)
                            }
                        },
                    )
                }
            }
        }
    }
}

/**
 * Resuelve la apariencia efectiva.
 *
 * El modo exterior gana sobre el oscuro cuando está fijado: si el productor lo
 * activó, es porque está a pleno sol, y ahí el tema oscuro es exactamente lo
 * contrario de lo que hace falta.
 *
 * Fuera del modo exterior, la app es siempre oscura: el oscuro premium es la
 * identidad de la marca, no una preferencia del sistema. El tema claro sigue
 * definido en `AgroTheme` por si se quiere ofrecer como opción en Ajustes.
 *
 * `AUTO` sigue al sensor de luz ambiental: con sol fuerte pasa al modo exterior
 * y vuelve al oscuro al entrar a la sombra (ver [rememberSolFuerte]). Si el
 * teléfono no tiene sensor de luz, se comporta como `NUNCA`.
 */
internal fun co.agrovision.core.model.settings.UserPreferences.resolveAppearance(
    solFuerte: Boolean = false,
): AgroAppearance =
    when (outdoorMode) {
        OutdoorMode.SIEMPRE -> AgroAppearance.OUTDOOR
        OutdoorMode.AUTO -> if (solFuerte) AgroAppearance.OUTDOOR else AgroAppearance.DARK
        OutdoorMode.NUNCA -> AgroAppearance.DARK
    }

// Con histéresis para que la pantalla no parpadee entre los dos modos cuando la luz
// ronda el umbral: entra a exterior sobre los 10 000 lux y sale por debajo de los 4 000.
private const val LUX_ENTRA = 10_000f
private const val LUX_SALE = 4_000f

/** `true` mientras el sensor de luz mida sol fuerte. Solo escucha el sensor cuando [activo]. */
@androidx.compose.runtime.Composable
internal fun rememberSolFuerte(activo: Boolean): Boolean {
    val contexto = androidx.compose.ui.platform.LocalContext.current
    var fuerte by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    DisposableEffect(activo) {
        val gestor = contexto.getSystemService(android.content.Context.SENSOR_SERVICE) as? android.hardware.SensorManager
        val sensor = gestor?.getDefaultSensor(android.hardware.Sensor.TYPE_LIGHT)
        if (!activo || gestor == null || sensor == null) {
            fuerte = false
            return@DisposableEffect onDispose { }
        }
        val oyente = object : android.hardware.SensorEventListener {
            override fun onSensorChanged(evento: android.hardware.SensorEvent) {
                val lux = evento.values.firstOrNull() ?: return
                if (!fuerte && lux >= LUX_ENTRA) fuerte = true
                else if (fuerte && lux <= LUX_SALE) fuerte = false
            }
            override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) = Unit
        }
        gestor.registerListener(oyente, sensor, android.hardware.SensorManager.SENSOR_DELAY_NORMAL)
        onDispose { gestor.unregisterListener(oyente) }
    }
    return fuerte
}
