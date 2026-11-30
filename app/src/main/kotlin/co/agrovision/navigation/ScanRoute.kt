package co.agrovision.navigation

import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import co.agrovision.core.designsystem.text.resolve
import co.agrovision.core.common.UiText
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import co.agrovision.AppearanceViewModel
import co.agrovision.R
import co.agrovision.core.designsystem.component.EmptyState
import co.agrovision.feature.scan.FramingGuidance
import co.agrovision.feature.scan.ScanEffect
import co.agrovision.feature.scan.ScanIntent
import co.agrovision.feature.scan.ScanScreen
import co.agrovision.feature.scan.ScanUiState
import co.agrovision.feature.scan.ScanViewModel
import co.agrovision.feature.scan.camera.CameraCapture

/**
 * Ruta de escaneo: conecta el ViewModel con la pantalla y con la cámara real.
 *
 * Vive en `:app` y no en `:feature:scan` porque es donde se resuelve la
 * navegación. `ScanScreen` recibe la cámara como parámetro justamente para
 * seguir siendo previsualizable y probable con Compose UI Test sin cámara, sin
 * permisos y sin emulador.
 */
@Composable
fun ScanRoute(
    onPestDetail: (String) -> Unit,
    onReviewRequest: (captureId: String) -> Unit,
    onBack: () -> Unit,
) {
    val appearance: AppearanceViewModel = hiltViewModel()
    val preferences by appearance.preferences.collectAsStateWithLifecycle()
    val viewModel: ScanViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()

    // Precalentamiento al montar (§7.3). `LaunchedEffect(Unit)`: una vez por
    // entrada a la pantalla, no en cada recomposición.
    LaunchedEffect(Unit) { viewModel.onIntent(ScanIntent.StartCamera) }

    var message by remember { mutableStateOf<UiText?>(null) }
    val context = LocalContext.current
    message?.let { pending ->
        val text = pending.resolve()
        LaunchedEffect(pending) {
            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
            message = null
        }
    }

    LaunchedEffect(Unit) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is ScanEffect.NavigateToPestDetail -> onPestDetail(effect.pestId)
                // La captura YA quedó guardada en Room: la solicitud parte de
                // ella y le suma las cuatro tomas guiadas.
                is ScanEffect.NavigateToReviewRequest -> onReviewRequest(effect.captureId)
                is ScanEffect.ShowMessage -> message = effect.message
                ScanEffect.RequestCameraPermission -> Unit
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        ScanScreen(
            state = state,
            voiceReadout = preferences.voiceReadout,
            onIntent = viewModel::onIntent,
            cameraPreview = { modifier ->
                CameraCapture(
                    guidance = (state as? ScanUiState.Preview)?.guidance ?: FramingGuidance.LISTO,
                    onCapture = { image -> viewModel.onIntent(ScanIntent.Capture(image)) },
                    modifier = modifier,
                )
            },
        )

        // Salida visible desde la cámara. Sin ella, la única forma de volver era
        // el gesto de atrás, que buena parte del público no conoce.
        if (state is ScanUiState.Preview) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(start = 16.dp, top = 32.dp)
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f)),
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.scan_cerrar),
                    tint = Color.White,
                )
            }
        }
    }
}
