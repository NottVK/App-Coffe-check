package co.agrovision.sync.worker

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import co.agrovision.core.common.AgroDispatcher
import co.agrovision.core.common.Dispatcher
import co.agrovision.core.common.AgroResult
import co.agrovision.core.model.mlmodel.ModelUpdateDecision
import co.agrovision.core.model.port.CaptureRepository
import co.agrovision.core.model.port.ModelRegistryRepository
import co.agrovision.core.model.port.SettingsRepository
import co.agrovision.core.model.port.ConnectivityMonitor
import co.agrovision.core.model.port.ReviewRequestRepository
import co.agrovision.core.model.usecase.ActivateModelUseCase
import co.agrovision.core.model.usecase.RollBackModelUseCase
import co.agrovision.core.model.usecase.CheckModelUpdateUseCase
import co.agrovision.core.model.usecase.SyncPendingUseCase
import co.agrovision.core.model.usecase.SyncTrigger
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Disparador **primario** de la sincronización (§9.4, ADR-007).
 *
 * ## Por qué este es el primario
 *
 * Es la única ruta que **siempre** funciona, independientemente del fabricante.
 * Las capas de personalización de Xiaomi, Tecno o Infinix pueden suprimir
 * WorkManager indefinidamente, pero no pueden impedir que la app haga trabajo
 * mientras está en primer plano.
 *
 * Y encaja con el comportamiento real del productor: abre la aplicación cada vez
 * que escanea, lo que garantiza ventanas de sincronización frecuentes sin pedirle
 * nada. La sincronización más fiable es la que ocurre cuando el usuario ya está
 * usando la app.
 *
 * Se engancha a `ProcessLifecycleOwner`, no a una `Activity`: cubre tanto el
 * arranque en frío como la vuelta desde segundo plano, y no se dispara en cada
 * rotación de pantalla.
 */
@Singleton
class ForegroundSyncTrigger @Inject constructor(
    private val syncPending: SyncPendingUseCase,
    private val scheduler: SyncScheduler,
    private val settings: SettingsRepository,
    private val registry: ModelRegistryRepository,
    private val checkModelUpdate: CheckModelUpdateUseCase,
    private val activateModel: ActivateModelUseCase,
    private val rollBackModel: RollBackModelUseCase,
    private val connectivity: ConnectivityMonitor,
    private val captures: CaptureRepository,
    private val reviews: ReviewRequestRepository,
    @Dispatcher(AgroDispatcher.IO) private val io: CoroutineDispatcher,
) : DefaultLifecycleObserver {

    // Scope propio del proceso, no del ViewModel: la sincronización tiene que
    // sobrevivir a que el productor navegue entre pantallas. `SupervisorJob` para
    // que un fallo no cancele las sincronizaciones siguientes.
    // Sin manejador, cualquier excepción que no sea de red (un manifiesto mal formado, disco lleno)
    // llegaría al manejador por defecto y cerraría el proceso en cada apertura de la app.
    private val scope = CoroutineScope(
        SupervisorJob() + io + CoroutineExceptionHandler { _, error ->
            Log.e("ForegroundSync", "Fallo no controlado en la sincronización", error)
        },
    )

    fun attach() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    /**
     * Pone el modelo al día cada vez que la app pasa a primer plano.
     *
     * Sin modelo se pide siempre y en cualquier red: sin él la app no puede escanear. Con uno
     * instalado se respeta la política de datos del productor (con «solo WiFi» espera a la
     * WiFi, donde también corre el trabajo en segundo plano) y el caso de uso limita la
     * frecuencia a una consulta por minuto.
     */
    private suspend fun updateModel(forceIfNoModel: Boolean = true) {
        val hasModel = registry.currentState().active != null
        if (hasModel) {
            val network = connectivity.current()
            if (!network.isOnline) return
            if (network.isMetered && !settings.current().syncNetworkPolicy.allowsMetered) return
        }

        val decision = (checkModelUpdate(force = forceIfNoModel && !hasModel) as? AgroResult.Success)?.value
        when (decision) {
            is ModelUpdateDecision.Available -> activateModel(decision.manifest)
            // Retirada de emergencia: el modelo anterior sigue en disco, no hay nada que descargar
            is ModelUpdateDecision.KillSwitchTriggered -> rollBackModel()
            else -> Unit
        }
    }

    private var pendingWatcher: Job? = null
    private var modelWatcher: Job? = null

    /**
     * Con la app abierta, busca el modelo cada minuto. Sin esto, uno publicado mientras el
     * productor ya está dentro solo llegaría al volver a abrirla. No fuerza la consulta: respeta
     * la espera que dejan los fallos para no redescargar en bucle un modelo que no se instala.
     */
    private fun watchModel() {
        modelWatcher?.cancel()
        modelWatcher = scope.launch {
            while (isActive) {
                delay(MODEL_POLL_MILLIS)
                updateModel(forceIfNoModel = false)
            }
        }
    }

    /**
     * Mientras la app está en primer plano, sube lo que se vaya encolando sin
     * esperar a que el productor salga y vuelva a entrar, y reintenta en cuanto
     * vuelve la conexión: sin esto, lo guardado sin señal esperaba a que el
     * productor cerrara y abriera la app.
     *
     * Vigila capturas **y** solicitudes de revisión. Si el envío falla (cuenta sin
     * validar, política de solo WiFi) ni la cuenta de pendientes ni la conexión
     * cambian, así que no hay reintentos en bucle: el siguiente intento lo
     * dispara otra captura, otra solicitud o la conexión al volver.
     */
    @OptIn(FlowPreview::class)
    private fun watchPending() {
        pendingWatcher?.cancel()
        pendingWatcher = scope.launch {
            combine(
                combine(captures.observePendingCount(), reviews.observePendingCount()) { a, b -> a + b },
                connectivity.observe().map { it.isOnline },
            ) { pending, online -> PendingWork(pending, online) }
                .distinctUntilChanged()
                .filter { it.pending > 0 && it.online }
                .debounce(PENDING_DEBOUNCE_MILLIS)
                .collect { syncPending(SyncTrigger.FOREGROUND) }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        pendingWatcher?.cancel()
        pendingWatcher = null
        modelWatcher?.cancel()
        modelWatcher = null
    }

    override fun onStart(owner: LifecycleOwner) {
        watchPending()
        watchModel()
        scope.launch {
            // No se comprueba conectividad aquí: el caso de uso ya lo hace y
            // devuelve `NoConnection` sin efectos. Duplicar la comprobación
            // abriría la puerta a que las dos discrepen.
            // El modelo se actualiza ya, sin esperar los minutos de retraso del trabajo en
            // segundo plano: una versión nueva llega en cuanto el productor abre la app.
            updateModel()

            syncPending(SyncTrigger.FOREGROUND)

            // Se encola además el trabajo en segundo plano. Si el fabricante lo
            // ejecuta, mejora la frescura; si lo suprime, no se pierde nada
            // porque acabamos de sincronizar en primer plano.
            val preferences = settings.current()
            scheduler.scheduleOpportunistic(preferences.syncNetworkPolicy)
            scheduler.scheduleModelCheck(preferences.syncNetworkPolicy)
            scheduler.schedulePeriodicReviewCheck()
            // Reglas de zona: trabajo aparte, después de lo anterior; no compite
            // con la cola ni condiciona sus reintentos.
            scheduler.scheduleZoneRules(preferences.syncNetworkPolicy)
        }
    }

    /** Pendientes y conexión juntos: cambia cuando se encola algo o cuando vuelve la red. */
    private data class PendingWork(val pending: Int, val online: Boolean)

    private companion object {
        /** Agrupa ráfagas de escaneos en un solo envío. */
        const val PENDING_DEBOUNCE_MILLIS = 2_000L

        /** Cada cuánto busca modelo nuevo mientras la app está en primer plano. */
        const val MODEL_POLL_MILLIS = 60_000L
    }
}
