package co.agrovision

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import java.util.concurrent.TimeUnit

/**
 * Aviso oficial de Google Play cuando hay una versión nueva (actualización flexible).
 *
 * La pregunta la dibuja Play y la descarga ocurre mientras se sigue usando la app. Para no cansar al
 * productor se ofrece como mucho una vez cada [DIAS_ENTRE_AVISOS] días. Solo actúa en instalaciones
 * hechas desde Play: en el APK de la página o en depuración no hace nada.
 */
class ActualizacionApp(private val activity: ComponentActivity) : DefaultLifecycleObserver {

    /** `true` cuando la versión nueva ya está descargada y hay que avisar. */
    var lista by mutableStateOf(false)
        private set

    /** El usuario cerró el aviso: no se vuelve a mostrar mientras la app siga abierta. */
    private var cerrada = false

    private val manager = AppUpdateManagerFactory.create(activity.applicationContext)
    private val preferencias = activity.getSharedPreferences("actualizacion", Context.MODE_PRIVATE)

    // Se registra al construir (antes de STARTED), como exige la Activity Result API. Si el usuario
    // rechaza la actualización no se hace nada: la app sigue igual.
    private val lanzador =
        activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { }

    private val oyente = InstallStateUpdatedListener { estado ->
        if (estado.installStatus() == InstallStatus.DOWNLOADED) lista = !cerrada
    }

    init {
        manager.registerListener(oyente)
        activity.lifecycle.addObserver(this)
    }

    override fun onResume(owner: LifecycleOwner) {
        manager.appUpdateInfo.addOnSuccessListener { info ->
            // Descargada en una sesión anterior: solo falta ofrecer el reinicio
            if (info.installStatus() == InstallStatus.DOWNLOADED) {
                lista = !cerrada
                return@addOnSuccessListener
            }
            val hayNueva = info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)
            val ahora = System.currentTimeMillis()
            val reciente = ahora - preferencias.getLong(ULTIMO_AVISO, 0L) <
                TimeUnit.DAYS.toMillis(DIAS_ENTRE_AVISOS)
            if (!hayNueva || reciente) return@addOnSuccessListener

            preferencias.edit().putLong(ULTIMO_AVISO, ahora).apply()
            runCatching {
                manager.startUpdateFlowForResult(
                    info,
                    { intentSender, _, fillInIntent, flagsMask, flagsValues, _, _ ->
                        lanzador.launch(
                            IntentSenderRequest.Builder(intentSender)
                                .setFillInIntent(fillInIntent)
                                .setFlags(flagsValues, flagsMask)
                                .build(),
                        )
                    },
                    AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build(),
                    CODIGO_SOLICITUD,
                )
            }
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        manager.unregisterListener(oyente)
    }

    fun instalar() {
        manager.completeUpdate()
    }

    fun cerrar() {
        cerrada = true
        lista = false
    }

    private companion object {
        const val ULTIMO_AVISO = "ultimo_aviso"
        const val DIAS_ENTRE_AVISOS = 3L
        const val CODIGO_SOLICITUD = 4101
    }
}

/** Barra discreta al pie, con los colores de la app, que se puede cerrar. */
@Composable
fun BarraActualizacion(onInstalar: () -> Unit, onCerrar: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 6.dp, end = 4.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.actualizacion_lista),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onInstalar) {
                Text(stringResource(R.string.actualizacion_reiniciar), fontWeight = FontWeight.Bold)
            }
            IconButton(onClick = onCerrar) {
                Icon(
                    painter = painterResource(android.R.drawable.ic_menu_close_clear_cancel),
                    contentDescription = stringResource(R.string.actualizacion_cerrar),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
