package co.agrovision.core.data.repository

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import co.agrovision.core.common.AgroConstants
import co.agrovision.core.common.AgroDispatcher
import co.agrovision.core.common.AgroResult
import co.agrovision.core.common.Dispatcher
import co.agrovision.core.database.dao.CaptureDao
import co.agrovision.core.database.dao.ReviewDao
import co.agrovision.core.database.dao.SyncCursorDao
import co.agrovision.core.database.entity.SyncCursorEntity
import co.agrovision.core.datastore.AccountStore
import co.agrovision.core.datastore.DeviceIdentityStore
import co.agrovision.core.datastore.SessionTokenStore
import co.agrovision.core.model.DomainError
import co.agrovision.core.model.capture.GeoPoint
import co.agrovision.core.model.identity.Account
import co.agrovision.core.model.identity.CoffeeVariety
import co.agrovision.core.model.identity.DataPolicy
import co.agrovision.core.model.identity.PlantingAge
import co.agrovision.core.model.identity.ProducerProfile
import co.agrovision.core.model.identity.UserTier
import co.agrovision.core.model.port.AccountGateway
import co.agrovision.core.model.port.AccountRepository
import co.agrovision.core.model.port.AppVersionProvider
import co.agrovision.core.model.port.Clock
import co.agrovision.core.model.port.ProfileRegistration
import co.agrovision.core.model.port.FixResult
import co.agrovision.core.model.port.LocationProvider
import co.agrovision.core.model.port.SettingsRepository
import co.agrovision.core.model.port.SyncGateway
import co.agrovision.core.model.port.TelemetryRecorder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Cuenta del productor.
 *
 * El registro NO es un muro: el nivel T0 cubre escanear sin límite, catálogo
 * completo, historial local, correcciones y OTA de modelo. La cuenta solo hace
 * falta para que una Solicitud de Revisión llegue a un agrónomo, y hasta entonces
 * la cola local la retiene sin perder nada (§6.3).
 *
 * Niveles con el backend actual:
 *  - OTP validado → T1. Hay JWT, pero el backend no acepta solicitudes todavía.
 *  - Perfil registrado en `productores/me` → T2. Es lo único que el backend exige
 *    para aceptar solicitudes; no hay aprobación de administrador.
 */
@Singleton
class AccountRepositoryImpl @Inject constructor(
    private val store: AccountStore,
    private val tokens: SessionTokenStore,
    private val gateway: AccountGateway,
    private val clock: Clock,
    private val settings: SettingsRepository,
    private val captureDao: CaptureDao,
    private val reviewDao: ReviewDao,
    private val cursors: SyncCursorDao,
) : AccountRepository {

    override fun observe(): Flow<Account> = store.observe()

    override suspend fun current(): Account = store.current()

    /** El backend aún no expone la vinculación del `device_id`. */
    override suspend fun linkAnonymousDevice(phone: String): AgroResult<Account, DomainError> =
        AgroResult.failure(DomainError.NoConnection)

    override suspend fun requestOtp(phone: String): AgroResult<Unit, DomainError> =
        gateway.requestOtp(phone.trim())

    override suspend fun verifyOtp(
        phone: String,
        code: String,
    ): AgroResult<Account, DomainError> {
        val normalizedPhone = phone.trim()
        val token = when (val result = gateway.verifyOtp(normalizedPhone, code.trim())) {
            is AgroResult.Failure -> return result
            is AgroResult.Success -> result.value
        }
        val previous = store.current()
        val switchingAccount = previous.phone?.let { !samePhone(it, normalizedPhone) } ?: false
        if (switchingAccount) {
            // Otra persona entra en este teléfono. Lo de la cuenta anterior no puede salir
            // con el JWT nuevo: primero se corta la sesión vieja y se retira su cola, y solo
            // después se guarda el token nuevo.
            tokens.clear()
            captureDao.skipUnsent()
            reviewDao.abandonUnsent(OTHER_ACCOUNT_MESSAGE)
            cursors.delete(SyncCursorEntity.RESOURCE_RESOLUTIONS)
            // Los consentimientos y la política son de quien los dio, no del teléfono.
            settings.update { it.copy(trainingConsent = false, locationShareConsentAtEpochMillis = null) }
        }
        tokens.save(token)

        val now = clock.nowEpochMillis()
        store.update { stored ->
            val account = if (switchingAccount) Account.anonymous(stored.deviceId) else stored
            account.copy(
                tier = maxOf(account.tier, UserTier.T1_REGISTRADO),
                phone = normalizedPhone,
                registeredAtEpochMillis = account.registeredAtEpochMillis ?: now,
                // La cola retenida por el 401 se reanuda en la próxima
                // sincronización: la compuerta vuelve a dejar pasar.
                sessionExpired = false,
            )
        }

        // Un productor que reinstala ya tiene perfil: se le devuelve a T2 sin
        // pedirle otra vez los datos de la finca. Si esto falla la sesión sigue
        // siendo válida; el perfil se vuelve a consultar más tarde.
        return when (val refreshed = refreshValidationStatus()) {
            is AgroResult.Success -> refreshed
            is AgroResult.Failure -> AgroResult.success(store.current())
        }
    }

    override suspend fun refreshValidationStatus(): AgroResult<Account, DomainError> {
        if (tokens.accessToken() == null) return AgroResult.failure(DomainError.NotSignedIn)
        return when (val result = gateway.fetchProducerProfile()) {
            is AgroResult.Failure -> expireSessionOn(result)
            is AgroResult.Success -> AgroResult.success(applyProfile(result.value))
        }
    }

    override suspend fun saveProducerProfile(
        profile: ProducerProfile,
    ): AgroResult<Account, DomainError> {
        if (tokens.accessToken() == null) return AgroResult.failure(DomainError.NotSignedIn)
        val invalid = profile.invalidFields()
        if (invalid.isNotEmpty()) {
            return AgroResult.failure(DomainError.InvalidProducerProfile(invalid))
        }
        val clean = profile.trimmed()
        return when (val result = gateway.saveProducerProfile(clean)) {
            is AgroResult.Failure -> expireSessionOn(result)
            is AgroResult.Success -> when (result.value) {
                ProfileRegistration.CREATED -> AgroResult.success(applyProfile(clean))
                // 409: ya había perfil y no se puede editar. Vale el del
                // servidor, no el que se acaba de escribir.
                ProfileRegistration.ALREADY_REGISTERED -> refreshValidationStatus()
            }
        }
    }

    /**
     * Local primero, porque es lo que el productor eligió. Pero si tiene sesión,
     * la revocación tiene que llegar al servidor para excluir sus fotos de las
     * siguientes instantáneas del dataset: si falla, se devuelve el error.
     */
    override suspend fun setTrainingConsent(granted: Boolean): AgroResult<Unit, DomainError> {
        // Otorgarlo de nuevo anula una revocación pendiente: lo último que eligió
        // el productor es lo que vale.
        store.update { it.copy(trainingConsent = granted, trainingRevocationPending = false) }
        val result = if (tokens.accessToken() == null) {
            // Anónimo: el consentimiento solo existe en el teléfono. Registrado
            // con la sesión vencida: el servidor aún no lo sabe, y la interfaz
            // tiene que pedir que entre de nuevo en vez de darlo por hecho.
            if (store.current().tier == UserTier.T0_ANONIMO) {
                return AgroResult.unit
            } else {
                AgroResult.failure(DomainError.NotSignedIn)
            }
        } else {
            expireSessionOn(gateway.setTrainingConsent(granted))
        }
        // Una revocación que no llegó al servidor se persiste para reintentarla.
        if (!granted && result is AgroResult.Failure) {
            store.update { it.copy(trainingRevocationPending = true) }
        }
        return result
    }

    override suspend fun acceptDataPolicy(): AgroResult<Unit, DomainError> {
        if (tokens.accessToken() == null) return AgroResult.failure(DomainError.NotSignedIn)
        val version = DataPolicy.CURRENT_VERSION
        return when (val result = expireSessionOn(gateway.acceptDataPolicy(version))) {
            is AgroResult.Failure -> result
            is AgroResult.Success -> {
                val now = clock.nowEpochMillis()
                store.update {
                    it.copy(
                        dataPolicyVersion = version,
                        dataPolicyAcceptedAtEpochMillis = now,
                        policyRevocationPending = false,
                    )
                }
                AgroResult.unit
            }
        }
    }

    override suspend fun revokeDataPolicy(): AgroResult<Unit, DomainError> {
        store.update { it.copy(dataPolicyVersion = null, dataPolicyAcceptedAtEpochMillis = null) }
        val result = if (tokens.accessToken() == null) {
            if (store.current().tier == UserTier.T0_ANONIMO) {
                return AgroResult.unit
            } else {
                AgroResult.failure(DomainError.NotSignedIn)
            }
        } else {
            expireSessionOn(gateway.revokeDataPolicy())
        }
        store.update { it.copy(policyRevocationPending = result is AgroResult.Failure) }
        return result
    }

    override suspend fun deleteAccount(): AgroResult<Unit, DomainError> {
        if (tokens.accessToken() == null) return AgroResult.failure(DomainError.NotSignedIn)
        val result = expireSessionOn(gateway.deleteAccount())
        // Sin confirmación del servidor no se toca nada: el productor puede reintentar
        if (result is AgroResult.Failure) return result

        tokens.clear()
        captureDao.skipUnsent()
        reviewDao.deleteAll()
        cursors.delete(SyncCursorEntity.RESOURCE_RESOLUTIONS)
        settings.update { it.copy(trainingConsent = false, locationShareConsentAtEpochMillis = null) }
        store.update { Account.anonymous(it.deviceId) }
        return AgroResult.unit
    }

    override suspend fun retryPendingRevocations() {
        if (tokens.accessToken() == null) return
        val current = store.current()
        if (current.trainingRevocationPending && !current.trainingConsent) {
            if (expireSessionOn(gateway.setTrainingConsent(false)) is AgroResult.Success) {
                store.update { it.copy(trainingRevocationPending = false) }
            }
        }
        if (current.policyRevocationPending && current.dataPolicyVersion == null) {
            if (expireSessionOn(gateway.revokeDataPolicy()) is AgroResult.Success) {
                store.update { it.copy(policyRevocationPending = false) }
            }
        }
    }

    override suspend fun markSessionExpired() {
        tokens.clear()
        store.update { account ->
            // Un anónimo no tiene sesión que vencer.
            account.copy(sessionExpired = account.tier != UserTier.T0_ANONIMO)
        }
    }

    override suspend fun updateFarmDetails(variety: CoffeeVariety?, age: PlantingAge?) {
        store.update {
            it.copy(coffeeVariety = variety ?: it.coffeeVariety, plantingAge = age ?: it.plantingAge)
        }
    }

    private fun samePhone(a: String, b: String): Boolean =
        a.filter(Char::isDigit).takeLast(PHONE_DIGITS) == b.filter(Char::isDigit).takeLast(PHONE_DIGITS)

    private companion object {
        /** Un celular colombiano tiene diez dígitos; se ignora el indicativo de país. */
        const val PHONE_DIGITS = 10
        const val OTHER_ACCOUNT_MESSAGE =
            "Se creó con otra cuenta. No se enviará con la cuenta que inició sesión ahora."
    }

    /** Un 401 en cualquier llamada autenticada vence la sesión. */
    private suspend fun <T> expireSessionOn(
        result: AgroResult<T, DomainError>,
    ): AgroResult<T, DomainError> {
        if (result is AgroResult.Failure && result.error == DomainError.NotSignedIn) {
            markSessionExpired()
        }
        return result
    }

    private suspend fun applyProfile(profile: ProducerProfile?): Account {
        val now = clock.nowEpochMillis()
        store.update { account ->
            if (profile == null) {
                account.copy(tier = UserTier.T1_REGISTRADO)
            } else {
                account.copy(
                    tier = UserTier.T2_VALIDADO,
                    displayName = profile.fullName,
                    farmName = profile.farmName,
                    vereda = profile.vereda,
                    municipality = profile.municipality,
                    // Con una revocación aún sin confirmar, el `true` del servidor
                    // está desfasado: no puede volver a otorgar el consentimiento.
                    trainingConsent = profile.trainingConsent && !account.trainingRevocationPending,
                    validatedAtEpochMillis = account.validatedAtEpochMillis ?: now,
                )
            }
        }
        return store.current()
    }
}

/**
 * Ubicación opcional del lote.
 *
 * Usa `LocationManager` del sistema y no Play Services a propósito: son 0 KB de
 * dependencia extra, funciona en dispositivos sin servicios de Google —que los
 * hay en el segmento objetivo— y `getLastKnownLocation` no enciende el GPS.
 *
 * Eso último importa: **la ubicación nunca puede retrasar una captura.** Encender
 * el GPS y esperar un fix puede tardar treinta segundos a cielo cubierto bajo
 * sombrío de café. Un escaneo sin coordenada sigue siendo útil; un escaneo
 * perdido por esperar al GPS, no.
 */
@Singleton
class LocationProviderImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clock: Clock,
    @Dispatcher(AgroDispatcher.IO) private val io: CoroutineDispatcher,
) : LocationProvider {

    override suspend fun currentLocation(): GeoPoint? = withContext(io) {
        if (!hasPermission()) return@withContext null

        val manager = ContextCompat.getSystemService(context, LocationManager::class.java)
            ?: return@withContext null

        val freshnessWindow = AgroConstants.Location.FRESHNESS.inWholeMilliseconds
        val now = clock.nowEpochMillis()

        // Se recorren todos los proveedores y se toma el fix más reciente que
        // siga dentro de la ventana de frescura. Una coordenada de hace media
        // hora es de otro lote.
        val cached = manager.providers(enabledOnly = true)
            .mapNotNull { provider ->
                try {
                    manager.getLastKnownLocation(provider)
                } catch (_: SecurityException) {
                    null // El permiso se retiró después de comprobarlo.
                } catch (_: IllegalArgumentException) {
                    null // El proveedor dejó de existir.
                }
            }
            .filter { now - it.time <= freshnessWindow }
            .maxByOrNull { it.time }
        if (cached != null) return@withContext cached.toGeoPoint()

        // Sin fix reciente en el sistema (nadie más lo pidió) no se queda sin
        // ubicación: se pide uno nuevo, con espera corta para no frenar la captura.
        requestQuickFix(manager, QUICK_FIX_TIMEOUT)?.toGeoPoint()
    }

    private suspend fun requestQuickFix(manager: LocationManager, timeout: Duration): Location? {
        val providers = manager.providers(enabledOnly = true)
            .filter { it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER }
        if (providers.isEmpty()) return null

        val best = AtomicReference<Location?>(null)
        var onGoodFix: (() -> Unit)? = null
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val current = best.get()
                if (current == null || location.accuracyOrWorst() < current.accuracyOrWorst()) {
                    best.set(location)
                }
                if (location.accuracyOrWorst() <= AgroConstants.Location.TARGET_ACCURACY_METERS) {
                    onGoodFix?.invoke()
                }
            }

            @Deprecated("Sin uso desde API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }

        try {
            withTimeoutOrNull(timeout) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    onGoodFix = { if (continuation.isActive) continuation.resume(Unit) }
                    try {
                        providers.forEach { provider ->
                            manager.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                        }
                    } catch (error: SecurityException) {
                        continuation.resume(Unit)
                    }
                }
            }
        } finally {
            runCatching { manager.removeUpdates(listener) }
        }
        return best.get()?.takeIf {
            it.accuracyOrWorst() <= AgroConstants.Location.MAX_ACCEPTABLE_ACCURACY_METERS
        }
    }

    /**
     * Pide GPS con la máxima precisión y espera hasta [timeout]. Termina en cuanto
     * llega un fix dentro de la precisión objetivo; si vence la espera, usa el
     * mejor fix recibido solo si es aceptable. No usa `getLastKnownLocation`: una
     * solicitud necesita dónde está el productor AHORA.
     */
    override suspend fun acquireExactFix(timeout: Duration): FixResult {
        if (!hasFinePermission()) return FixResult.PermissionDenied
        val manager = ContextCompat.getSystemService(context, LocationManager::class.java)
        if (manager == null || !runCatching { manager.isProviderEnabled(LocationManager.GPS_PROVIDER) }
                .getOrDefault(false)
        ) {
            return FixResult.GpsDisabled
        }

        val best = AtomicReference<Location?>(null)
        val listener = object : LocationListener {
            var onGoodFix: ((Location) -> Unit)? = null

            override fun onLocationChanged(location: Location) {
                val current = best.get()
                if (current == null || location.accuracyOrWorst() < current.accuracyOrWorst()) {
                    best.set(location)
                }
                if (location.accuracyOrWorst() <= AgroConstants.Location.TARGET_ACCURACY_METERS) {
                    onGoodFix?.invoke(location)
                }
            }

            // Obligatorios por debajo de API 30; sin ellos, AbstractMethodError.
            @Deprecated("Sin uso desde API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }

        try {
            withTimeoutOrNull(timeout) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    listener.onGoodFix = { if (continuation.isActive) continuation.resume(Unit) }
                    try {
                        manager.requestLocationUpdates(
                            LocationManager.GPS_PROVIDER, 0L, 0f, listener, Looper.getMainLooper(),
                        )
                    } catch (error: SecurityException) {
                        // El permiso se retiró entre la comprobación y la petición.
                        continuation.resume(Unit)
                    }
                }
            }
        } finally {
            runCatching { manager.removeUpdates(listener) }
        }

        val fix = best.get()
            ?.takeIf { it.accuracyOrWorst() <= AgroConstants.Location.MAX_ACCEPTABLE_ACCURACY_METERS }
            ?: return if (hasFinePermission()) FixResult.TimedOut else FixResult.PermissionDenied
        return FixResult.Fix(fix.toGeoPoint())
    }

    private companion object {
        val QUICK_FIX_TIMEOUT: Duration = 4.seconds
    }

    private fun Location.accuracyOrWorst(): Float = if (hasAccuracy()) accuracy else Float.MAX_VALUE

    /** Altitud solo si el fix la trae; `isMock` desde API 31, antes `isFromMockProvider`. */
    private fun Location.toGeoPoint() = GeoPoint(
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = if (hasAccuracy()) accuracy else null,
        altitudeMeters = if (hasAltitude()) altitude else null,
        isMock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            isMock
        } else {
            @Suppress("DEPRECATION")
            isFromMockProvider
        },
        isExact = true,
    )

    private fun hasFinePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun LocationManager.providers(enabledOnly: Boolean): List<String> =
        runCatching { getProviders(enabledOnly) }.getOrDefault(emptyList())
}

/**
 * Telemetría de campo (§19.2): cada escaneo, corrección y actualización de modelo se envía a
 * `public/v1/telemetry/field-metrics`, que es lo que llena el tablero del panel y permite ver
 * cómo se comporta cada versión del modelo en campo.
 *
 * Es anónima a propósito: lleva el identificador de la instalación, la versión de la app y los
 * datos del evento, nunca la identidad del productor, la imagen ni la ubicación. Por eso se envía
 * aunque no haya consentimiento de entrenamiento.
 *
 * Nunca estorba a quien la llama: el envío corre en su propio alcance y un fallo no se propaga.
 * Sin conexión los eventos esperan en una cola en memoria (hasta [MAX_PENDING]) y salen en el
 * siguiente envío; si la app se cierra antes, se pierden, y para métricas agregadas es aceptable.
 */
@Singleton
class TelemetryRecorderImpl @Inject constructor(
    private val gateway: SyncGateway,
    private val identity: DeviceIdentityStore,
    private val appVersion: AppVersionProvider,
    private val clock: Clock,
    @Dispatcher(AgroDispatcher.IO) io: CoroutineDispatcher,
) : TelemetryRecorder {

    private val scope = CoroutineScope(SupervisorJob() + io)
    private val pending = ArrayDeque<Map<String, String>>()
    private val sending = Mutex()

    override suspend fun recordScan(
        modelVersion: String,
        outcome: String,
        confidence: Float?,
        latencyMillis: Long,
        delegate: String,
    ) {
        Log.i(TAG, "escaneo modelo=$modelVersion resultado=$outcome conf=$confidence latencia=${latencyMillis}ms")
        enqueue(
            "scan",
            "modelVersion" to modelVersion,
            "outcome" to outcome,
            "confidence" to confidence?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)?.toString(),
            "latencyMillis" to latencyMillis.coerceAtLeast(0L).toString(),
            "delegate" to delegate.takeIf { it.isNotBlank() },
        )
    }

    override suspend fun recordCorrection(
        modelVersion: String,
        fromClassId: String?,
        toClassId: String,
    ) {
        Log.i(TAG, "corrección modelo=$modelVersion de=$fromClassId a=$toClassId")
        enqueue(
            "correction",
            "modelVersion" to modelVersion,
            "fromClassId" to fromClassId,
            "toClassId" to toClassId,
        )
    }

    override suspend fun recordModelUpdate(
        fromVersion: String?,
        toVersion: String,
        success: Boolean,
    ) {
        Log.i(TAG, "actualización modelo $fromVersion → $toVersion éxito=$success")
        enqueue(
            "model_update",
            "fromVersion" to fromVersion,
            "toVersion" to toVersion,
            "success" to success.toString(),
        )
    }

    private suspend fun enqueue(event: String, vararg fields: Pair<String, String?>) {
        val metric = buildMap {
            put("event", event)
            put("installationId", identity.deviceId())
            put("appVersion", appVersion.versionName())
            put("occurredAt", clock.nowEpochMillis().toString())
            fields.forEach { (key, value) -> if (value != null) put(key, value) }
        }

        scope.launch {
            sending.withLock {
                pending.addLast(metric)
                while (pending.size > MAX_PENDING) pending.removeFirst()

                // En orden; al primer fallo se detiene y lo que queda espera al siguiente evento
                while (pending.isNotEmpty()) {
                    when (val result = gateway.postFieldMetrics(pending.first())) {
                        is AgroResult.Success -> pending.removeFirst()
                        is AgroResult.Failure -> {
                            // Un rechazo del servidor (400) no mejora reintentando: se descarta
                            val rejected = (result.error as? DomainError.RemoteFailure)?.httpCode in 400..499
                            if (rejected) {
                                Log.w(TAG, "métrica rechazada, se descarta: ${result.error}")
                                pending.removeFirst()
                                continue
                            }
                            return@withLock
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "AgroVision.Telemetry"
        const val MAX_PENDING = 200
    }
}
