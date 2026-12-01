package co.agrovision.feature.scan

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import co.agrovision.core.common.UiText
import co.agrovision.core.designsystem.text.resolve
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun ScanResultReadout(state: ScanUiState, enabled: Boolean) {
    if (!enabled) return
    val text = when (state) {
        is ScanUiState.Identified -> listOf(
            state.pest.commonName,
            state.pest.scientificName,
            stringResource(
                co.agrovision.core.designsystem.R.string.confianza_descripcion,
                (state.confidence.coerceIn(0f, 1f) * 100).roundToInt(),
            ),
        ).joinToString(". ")
        is ScanUiState.NotAPest -> stringResource(R.string.scan_no_es_plaga) + ". " + state.label
        is ScanUiState.Uncertain -> UiText.Message(state.reason.message).resolve() + ". " +
            stringResource(R.string.scan_incierto_explicacion)
        is ScanUiState.OutOfDomain -> stringResource(
            if (state.modelWasAvailable) R.string.scan_no_reconozco else R.string.scan_sin_reconocedor,
        ) + ". " + stringResource(
            if (state.modelWasAvailable) R.string.scan_no_reconozco_explicacion
            else R.string.scan_sin_reconocedor_explicacion,
        )
        is ScanUiState.QualityRejected -> UiText.Message(state.hint.message).resolve() + ". " +
            stringResource(R.string.scan_calidad_explicacion)
        is ScanUiState.Error -> state.message.resolve() + ". " + stringResource(R.string.scan_error_explicacion)
        else -> return
    }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // La identidad de la captura evita repetir por actualizaciones de zona y permite
    // leer dos capturas consecutivas que identifican la misma afección.
    val captureId = when (state) {
        is ScanUiState.Identified -> state.captureId
        is ScanUiState.NotAPest -> state.captureId
        is ScanUiState.Uncertain -> state.captureId
        is ScanUiState.OutOfDomain -> state.captureId
        else -> null
    }
    DisposableEffect(context, lifecycle, captureId, text) {
        val readout = ResultReadout(context, text)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) readout.start()
            if (event == Lifecycle.Event.ON_PAUSE) readout.shutdown()
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) readout.start()
        onDispose {
            lifecycle.removeObserver(observer)
            readout.shutdown()
        }
    }
}

/** Un motor por resultado visible; un motor ausente o sin español deja la UI intacta. */
internal class ResultReadout(private val context: Context, private val text: String) {
    private val handler = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var closed = false
    private var started = false

    fun start() {
        if (started || closed) return
        started = true
        engine = runCatching {
            TextToSpeech(context.applicationContext) { status ->
                // Incluso si onInit llega antes de terminar el constructor, el motor
                // ya estará asignado al procesar este mensaje en el hilo principal.
                handler.post {
                    if (!closed && status == TextToSpeech.SUCCESS) {
                        runCatching {
                            val tts = engine ?: return@runCatching
                            val colombian = tts.setLanguage(Locale.forLanguageTag("es-CO"))
                            val language = if (colombian >= TextToSpeech.LANG_AVAILABLE) colombian
                                else tts.setLanguage(Locale("es"))
                            if (language >= TextToSpeech.LANG_AVAILABLE) {
                                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "scan_result")
                            }
                        }
                    }
                }
            }
        }.getOrNull()
    }

    fun shutdown() {
        closed = true
        handler.removeCallbacksAndMessages(null)
        engine?.let { tts ->
            runCatching { tts.stop() }
            runCatching { tts.shutdown() }
        }
        engine = null
    }
}
