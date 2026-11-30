package co.agrovision.feature.scan

import co.agrovision.core.model.mlmodel.ModelLabel
import kotlinx.coroutines.flow.first
import co.agrovision.core.model.DomainError
import co.agrovision.core.model.pest.CropType
import co.agrovision.core.model.pest.PestTaxon
import co.agrovision.core.model.scan.Embedding
import co.agrovision.core.model.scan.GateDecision
import co.agrovision.core.model.scan.Prediction
import co.agrovision.core.model.scan.QualityAssessment
import co.agrovision.core.model.scan.QualityHint
import co.agrovision.core.model.scan.RawInference
import co.agrovision.core.model.scan.RgbImage
import co.agrovision.core.model.scan.UncertaintyReason
import co.agrovision.core.model.usecase.ClassifyImageUseCase
import co.agrovision.core.model.usecase.ConfirmPredictionUseCase
import co.agrovision.core.model.usecase.CorrectPredictionUseCase
import co.agrovision.core.model.usecase.SaveCaptureUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import co.agrovision.core.model.zone.LeafDamageResult
import co.agrovision.core.model.zone.SeverityBand
import co.agrovision.core.model.zone.ZoneRule
import co.agrovision.core.model.zone.ZoneRuleRow
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Pruebas del reductor MVI de la pantalla de escaneo.
 *
 * Se construyen los casos de uso **reales** sobre puertos falsos, en vez de
 * mockear los casos de uso. Eso hace que estas pruebas ejerciten de verdad la
 * cadena de tres compuertas y el orden de persistencia; con un mock del caso de
 * uso completo, invertir ese orden no rompería nada aquí.
 *
 * Dos comportamientos concentran el valor, y ninguno produce error visible al
 * romperse:
 *
 *  1. **Persistir antes de mostrar.** Si el resultado se muestra primero, un
 *     cierre en ese instante pierde la captura y el productor cree que quedó
 *     guardada.
 *  2. **No mostrar predicción cuando el modelo duda.** Es la primera de las tres
 *     apuestas del producto (§1.2) y lo más fácil de romper «para que la pantalla
 *     no se vea vacía».
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScanViewModelTest {

    /**
     * `UnconfinedTestDispatcher`: la corrutina de `viewModelScope` corre con
     * avidez, así que la transición de estado ya ocurrió cuando la prueba mira.
     * Aquí no se prueba *cuándo* pasa algo sino *qué* estado resulta.
     */
    private val dispatcher = UnconfinedTestDispatcher()

    private val quality = FakeQualityInspector()
    private val gate = FakeUncertaintyGate()
    private val classifier = FakeClassifier()
    private val catalog = FakeCatalog(listOf(ROYA))
    private val captures = FakeCaptureRepository()
    private val images = FakeImageStore()
    private val settings = FakeSettings()
    private val telemetry = FakeTelemetry()
    private val zoneRules = FakeZoneRules()

    private fun viewModel() = ScanViewModel(
        classifyImage = ClassifyImageUseCase(quality, classifier, gate, catalog),
        saveCapture = SaveCaptureUseCase(
            captures = captures,
            images = images,
            location = FakeLocationProvider(),
            settings = settings,
            clock = FixedClock(),
            ids = SequentialIds(),
        ),
        confirmPrediction = ConfirmPredictionUseCase(captures),
        correctPrediction = CorrectPredictionUseCase(captures, telemetry),
        classifier = classifier,
        telemetry = telemetry,
        zoneRules = zoneRules,
        computation = dispatcher,
    )

    /**
     * `viewModelScope` NO es hijo del scope de la prueba, así que una excepción en
     * sus corrutinas no llega a `runTest`: se va al manejador del hilo y la prueba
     * falla con un estado inesperado en lugar de con la causa. Capturarlas
     * convierte un fallo mudo en uno que dice qué pasó.
     */
    private val uncaught = mutableListOf<Throwable>()
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        if (uncaught.isNotEmpty()) {
            throw AssertionError(
                "El ViewModel dejó escapar ${uncaught.size} excepción(es): " +
                    uncaught.joinToString("\n") { "${it::class.simpleName}: ${it.message}" },
                uncaught.first(),
            )
        }
    }

    // ── Precalentamiento ─────────────────────────────────────────────────────

    @Test
    fun `sin modelo activo la camara SIGUE funcionando`() = runTest(dispatcher) {
        classifier.version = null

        val subject = viewModel()
        subject.onIntent(ScanIntent.StartCamera)

        // Bloquear la cámara por falta de modelo convertiría un problema de red
        // en pérdida de trabajo de campo. El productor tiene que poder
        // documentar la plaga que está viendo (§5.2).
        val preview = assertInstanceOf(ScanUiState.Preview::class.java, subject.state.value)
        assertFalse(preview.modelReady)
    }

    @Test
    fun `sin modelo la captura se guarda y ofrece revision`() = runTest(dispatcher) {
        classifier.version = null

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))

        val state = assertInstanceOf(ScanUiState.OutOfDomain::class.java, subject.state.value)
        // La pantalla tiene que distinguir «miré y no lo reconozco» de «no tengo
        // con qué mirar». Decir lo mismo sería mentir sobre lo que la app hizo.
        assertFalse(state.modelWasAvailable)

        // Y sobre todo: la foto NO se pierde.
        assertEquals(1, captures.saved.size)
        assertEquals("sin-modelo", captures.saved.single().modelVersion)
    }

    @Test
    fun `una captura sin modelo no contamina las metricas de ninguna version real`() =
        runTest(dispatcher) {
            classifier.version = null

            val subject = readyViewModel()
            subject.onIntent(ScanIntent.Capture(image()))

            // Si estas filas llevaran una versión real, hundirían su tasa de
            // exactitud de campo sin que ese modelo hubiera hecho nada.
            assertEquals("sin-modelo", captures.saved.single().modelVersion)
        }

    @Test
    fun `el precalentamiento solo corre una vez`() = runTest(dispatcher) {
        val subject = viewModel()

        subject.onIntent(ScanIntent.StartCamera)
        subject.onIntent(ScanIntent.StartCamera)

        // Reconstruir el intérprete en cada recomposición es el camino corto a una
        // fuga de memoria nativa.
        assertEquals(1, classifier.warmUpCalls)
    }

    // ── El orden que sostiene «cero capturas perdidas» ───────────────────────

    @Test
    fun `la captura se persiste ANTES de mostrar el resultado`() = runTest(dispatcher) {
        givenIdentified()

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))

        val state = assertInstanceOf(ScanUiState.Identified::class.java, subject.state.value)
        // La fila ya existe cuando el resultado es visible, y el id que muestra la
        // pantalla es el de esa fila.
        assertEquals(1, captures.saved.size)
        assertEquals(captures.saved.single().id, state.captureId)
        assertEquals("Roya del café", state.pest.commonName)
    }

    @Test
    fun `si falla el guardado NO se muestra un resultado que no existe`() = runTest(dispatcher) {
        givenIdentified()
        images.result = co.agrovision.core.common.AgroResult.failure(
            DomainError.StorageFull
        )

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))

        // Mostrar el diagnóstico y perderlo al salir de la pantalla es peor que
        // decir que no se pudo guardar.
        assertInstanceOf(ScanUiState.Error::class.java, subject.state.value)
        assertTrue(captures.saved.isEmpty())
    }

    @Test
    fun `una imagen rechazada por calidad no se persiste ni llega al modelo`() =
        runTest(dispatcher) {
            quality.assessment = QualityAssessment.Reject(QualityHint.TOO_BLURRY, measured = 12f, threshold = 60f)

            val subject = readyViewModel()
            subject.onIntent(ScanIntent.Capture(image()))

            val state = assertInstanceOf(
                ScanUiState.QualityRejected::class.java,
                subject.state.value,
            )
            assertEquals(QualityHint.TOO_BLURRY, state.hint)
            // La compuerta 1 se evalúa ANTES de gastar cómputo en inferencia
            // (§7.2), y una imagen mala no ocupa espacio en un teléfono que suele
            // estar lleno.
            assertTrue(captures.saved.isEmpty())
        }

    // ── La primera apuesta del producto ──────────────────────────────────────

    @Test
    fun `cuando el modelo duda el estado NO contiene ninguna plaga identificada`() =
        runTest(dispatcher) {
            classifier.inference = inference()
            gate.decision = GateDecision.Uncertain(
                reason = UncertaintyReason.AMBIGUOUS,
                top = listOf(
                    Prediction("roya", "Roya", 0.48f, "pest-roya"),
                    Prediction("mancha", "Mancha de hierro", 0.45f, "pest-mancha"),
                ),
                calibratedConfidence = 0.48f,
                oodScore = 1.2f,
            )

            val subject = readyViewModel()
            subject.onIntent(ScanIntent.Capture(image()))

            // El tipo lo impide por construcción: `Uncertain` no tiene campo
            // `pest`. Esta prueba fija esa propiedad para que nadie la «arregle»
            // añadiéndolo para que la pantalla no se vea vacía.
            val state = assertInstanceOf(ScanUiState.Uncertain::class.java, subject.state.value)
            assertEquals(UncertaintyReason.AMBIGUOUS, state.reason)
            // La captura SÍ se guarda: es material valioso para el agrónomo.
            assertEquals(1, captures.saved.size)
        }

    @Test
    fun `una muestra fuera de dominio se guarda y ofrece revision`() = runTest(dispatcher) {
        classifier.inference = inference()
        gate.decision = GateDecision.OutOfDomain(
            oodScore = 9f,
            energyScore = 4f,
            mahalanobisDistance = 30f,
        )

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))

        assertInstanceOf(ScanUiState.OutOfDomain::class.java, subject.state.value)
        assertEquals(1, captures.saved.size)
    }

    // ── Retroalimentación del productor ──────────────────────────────────────

    @Test
    fun `corregir una prediccion registra telemetria con la version que fallo`() =
        runTest(dispatcher) {
            givenIdentified()
            val subject = readyViewModel()
            subject.onIntent(ScanIntent.Capture(image()))
            val captureId = captures.saved.single().id

            subject.onIntent(ScanIntent.CorrectPrediction(captureId, "mancha"))

            assertEquals(captureId to "mancha", captures.corrected.single())
            // Sin la versión de modelo no se puede atribuir la corrección, y la
            // tasa de corrección es una de las señales que disparan la reversión
            // (§8.4).
            assertEquals("2.0.0", telemetry.corrections.single().first)
        }

    // ── Ciclo de vida nativo ─────────────────────────────────────────────────

    @Test
    fun `al destruir el ViewModel se libera la memoria nativa del interprete`() {
        val subject = viewModel()

        subject.invokeOnCleared()

        // El recolector de basura de la JVM no administra la memoria de LiteRT.
        // Sin esta llamada, entrar y salir de la cámara unas cuantas veces agota
        // la memoria en un dispositivo de 2 GB.
        assertTrue(classifier.released)
    }

    // ── Zona a vigilar ───────────────────────────────────────────────────────

    @Test
    fun `con regla en cache se ofrece la zona y se estima con los controles manuales`() = runTest(dispatcher) {
        givenIdentified(classId = "Leaf rust")
        zoneRules.rules["roya"] = ROYA_RULE

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))
        val offered = assertInstanceOf(ScanUiState.Identified::class.java, subject.state.value)
        assertEquals(ROYA_RULE, offered.zone!!.rule)
        assertEquals(5000, offered.zone!!.plantsPerHa)

        subject.onIntent(ScanIntent.EstimateZone(SeverityBand.MUY_ALTA, incidencePct = 55, plantsPerHa = 5000))

        val estimate = (subject.state.value as ScanUiState.Identified).zone!!.estimate!!
        assertEquals(4, estimate.filaAplicada.orden)
        assertEquals(353, estimate.plantasMin)
        assertEquals(1414, estimate.plantasMax)
        assertFalse(estimate.calibrada)
        // El resultado no se persiste: la captura guardada es la misma de antes.
        assertEquals(1, captures.saved.size)
    }

    @Test
    fun `una regla en cache que no cumple el contrato no se ofrece`() = runTest(dispatcher) {
        givenIdentified(classId = "Leaf rust")
        // Sin la fila 100/100 la tabla no cubre toda observación (isValidFor la rechaza).
        zoneRules.rules["roya"] = ROYA_RULE.copy(filas = ROYA_RULE.filas.dropLast(1))

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))

        assertNull(assertInstanceOf(ScanUiState.Identified::class.java, subject.state.value).zone)
    }

    @Test
    fun `la densidad de siembra editada se guarda`() = runTest(dispatcher) {
        givenIdentified(classId = "Leaf rust")
        zoneRules.rules["roya"] = ROYA_RULE

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))
        subject.onIntent(ScanIntent.EstimateZone(SeverityBand.POCA, incidencePct = 5, plantsPerHa = 3300))

        assertEquals(3300, zoneRules.plants.value)
        assertEquals(1, (subject.state.value as ScanUiState.Identified).zone!!.estimate!!.filaAplicada.orden)
    }

    @Test
    fun `la estimacion guarda los datos con que se calculo y se marca desactualizada si cambian`() = runTest(dispatcher) {
        givenIdentified(classId = "Leaf rust")
        zoneRules.rules["roya"] = ROYA_RULE

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))
        val before = (subject.state.value as ScanUiState.Identified).zone!!
        assertFalse(before.isStale(null))

        // La incidencia fuera de rango se acota y se guarda ya acotada.
        subject.onIntent(ScanIntent.EstimateZone(SeverityBand.MEDIA, incidencePct = 130, plantsPerHa = 4000))

        val zone = (subject.state.value as ScanUiState.Identified).zone!!
        val inputs = ZoneInputs(SeverityBand.MEDIA, 100, 4000)
        assertEquals(inputs, zone.inputs)
        assertFalse(zone.isStale(inputs))
        assertTrue(zone.isStale(inputs.copy(severity = SeverityBand.ALTA)))
        assertTrue(zone.isStale(inputs.copy(incidencePct = 95)))
        assertTrue(zone.isStale(inputs.copy(plantsPerHa = 4001)))
        // Densidad inválida en el formulario: el resultado ya no corresponde a lo visible.
        assertTrue(zone.isStale(null))
    }

    // ── La regla cambia con el resultado en pantalla ─────────────────────────

    private fun identifiedWithEstimate(): ScanViewModel {
        givenIdentified(classId = "Leaf rust")
        zoneRules.rules["roya"] = ROYA_RULE
        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))
        subject.onIntent(ScanIntent.EstimateZone(SeverityBand.MUY_ALTA, incidencePct = 55, plantsPerHa = 4000))
        assertNotNull((subject.state.value as ScanUiState.Identified).zone!!.estimate)
        return subject
    }

    @Test
    fun `un 204 con la pantalla abierta retira la zona y la estimacion`() = runTest(dispatcher) {
        val subject = identifiedWithEstimate()

        zoneRules.clear("roya")

        val shown = assertInstanceOf(ScanUiState.Identified::class.java, subject.state.value)
        assertNull(shown.zone)
        // Sin disponibilidad no se puede seguir calculando con la regla retirada.
        subject.onIntent(ScanIntent.EstimateZone(SeverityBand.POCA, incidencePct = 5, plantsPerHa = 4000))
        assertNull((subject.state.value as ScanUiState.Identified).zone)
    }

    @Test
    fun `una regla nueva reemplaza a la mostrada e invalida la estimacion`() = runTest(dispatcher) {
        val subject = identifiedWithEstimate()
        val updated = ROYA_RULE.copy(version = ROYA_RULE.version + 1, calibrada = true)

        zoneRules.save("roya", updated, null)

        val zone = (subject.state.value as ScanUiState.Identified).zone!!
        assertEquals(updated, zone.rule)
        assertNull(zone.estimate)
        assertNull(zone.inputs)
        // Conserva la densidad que el productor ya había editado.
        assertEquals(4000, zone.plantsPerHa)

        subject.onIntent(ScanIntent.EstimateZone(SeverityBand.MUY_ALTA, incidencePct = 55, plantsPerHa = 4000))
        assertTrue((subject.state.value as ScanUiState.Identified).zone!!.estimate!!.calibrada)
    }

    @Test
    fun `reescribir la misma regla conserva el resultado y su aviso de desactualizado`() = runTest(dispatcher) {
        val subject = identifiedWithEstimate()
        val before = (subject.state.value as ScanUiState.Identified).zone!!

        zoneRules.save("roya", ROYA_RULE.copy(), null)
        // Una regla de otro tipo tampoco afecta.
        zoneRules.save("phoma", ROYA_RULE.copy(tipoEnfermedad = "phoma"), null)

        val zone = (subject.state.value as ScanUiState.Identified).zone!!
        assertEquals(before, zone)
        val inputs = ZoneInputs(SeverityBand.MUY_ALTA, 55, 4000)
        assertFalse(zone.isStale(inputs))
        assertTrue(zone.isStale(inputs.copy(incidencePct = 60)))
    }

    @Test
    fun `una regla que llega con la pantalla abierta ofrece la zona`() = runTest(dispatcher) {
        givenIdentified(classId = "Leaf rust")
        zoneRules.plants.value = 3300
        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))
        assertNull((subject.state.value as ScanUiState.Identified).zone)

        zoneRules.save("roya", ROYA_RULE, null)

        val zone = (subject.state.value as ScanUiState.Identified).zone!!
        assertEquals(ROYA_RULE, zone.rule)
        assertEquals(3300, zone.plantsPerHa)
        assertNull(zone.estimate)
    }

    @Test
    fun `al salir del resultado se deja de observar la regla`() = runTest(dispatcher) {
        val subject = identifiedWithEstimate()
        assertEquals(1, zoneRules.observers)

        subject.onIntent(ScanIntent.DismissResult)
        assertEquals(0, zoneRules.observers)
        zoneRules.clear("roya")
        assertInstanceOf(ScanUiState.Preview::class.java, subject.state.value)

        // Un escaneo nuevo observa de nuevo, una sola vez.
        zoneRules.rules["roya"] = ROYA_RULE
        subject.onIntent(ScanIntent.Capture(image()))
        assertEquals(1, zoneRules.observers)
    }

    @Test
    fun `una clase sin tipo de regla no observa nada`() = runTest(dispatcher) {
        givenIdentified(classId = "Deficiencia_Potasio")
        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))

        assertEquals(0, zoneRules.observers)
    }

    @Test
    fun `sin regla en cache no se ofrece zona`() = runTest(dispatcher) {
        givenIdentified(classId = "Leaf rust")

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))

        assertNull(assertInstanceOf(ScanUiState.Identified::class.java, subject.state.value).zone)
    }

    @Test
    fun `una clase sin tipo de regla no ofrece zona aunque haya reglas`() = runTest(dispatcher) {
        givenIdentified(classId = "Deficiencia_Potasio")
        zoneRules.rules["roya"] = ROYA_RULE

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))

        assertNull(assertInstanceOf(ScanUiState.Identified::class.java, subject.state.value).zone)
    }

    // ── Daño en la hoja (prototipo) ──────────────────────────────────────────

    @Test
    fun `con regla se estima el dano en la hoja sobre la foto`() = runTest(dispatcher) {
        givenIdentified(classId = "Leaf rust")
        zoneRules.rules["roya"] = ROYA_RULE

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(leafImage()))

        val damage = (subject.state.value as ScanUiState.Identified).leafDamage!!
        val pct = assertInstanceOf(LeafDamageResult.Estimated::class.java, damage.result).pct
        assertTrue(pct in 20..40, "daño $pct")
    }

    @Test
    fun `sin hoja en la foto el dano no es estimable`() = runTest(dispatcher) {
        givenIdentified(classId = "Leaf rust")
        zoneRules.rules["roya"] = ROYA_RULE

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))

        val damage = (subject.state.value as ScanUiState.Identified).leafDamage!!
        assertInstanceOf(LeafDamageResult.NotEstimable::class.java, damage.result)
    }

    @Test
    fun `el dano se conserva al estimar la zona y al cambiar la regla`() = runTest(dispatcher) {
        givenIdentified(classId = "Leaf rust")
        zoneRules.rules["roya"] = ROYA_RULE
        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(leafImage()))
        val damage = (subject.state.value as ScanUiState.Identified).leafDamage!!

        subject.onIntent(ScanIntent.EstimateZone(SeverityBand.MEDIA, incidencePct = 10, plantsPerHa = 4000))
        assertEquals(damage, (subject.state.value as ScanUiState.Identified).leafDamage)

        zoneRules.save("roya", ROYA_RULE.copy(version = 2), null)
        assertEquals(damage, (subject.state.value as ScanUiState.Identified).leafDamage)
    }

    @Test
    fun `una clase sin tipo de regla no estima dano`() = runTest(dispatcher) {
        givenIdentified(classId = "Deficiencia_Potasio")

        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(leafImage()))

        assertNull((subject.state.value as ScanUiState.Identified).leafDamage)
    }

    // ── Utilidades ───────────────────────────────────────────────────────────

    /** ViewModel ya precalentado, en estado `Preview`. */
    // ── «No es esto» y la ficha ──────────────────────────────────────────────

    @Test
    fun `No es esto ofrece las otras clases del modelo y guarda la elegida`() = runTest(dispatcher) {
        classifier.classes = listOf(
            ModelLabel(0, "roya", "Roya", "pest-roya"),
            ModelLabel(1, "minador", "Minador de la hoja", "pest-minador"),
            ModelLabel(2, "sana", "Hoja sana", null),
        )
        givenIdentified()
        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))
        val state = assertInstanceOf(ScanUiState.Identified::class.java, subject.state.value)

        assertEquals(listOf("minador", "sana"), state.correctionOptions.map { it.classId })

        subject.onIntent(ScanIntent.CorrectPrediction(state.captureId, "minador"))

        assertEquals(listOf(state.captureId to "minador"), captures.corrected)
        assertInstanceOf(ScanUiState.Preview::class.java, subject.state.value)
    }

    @Test
    fun `Ver ficha navega a la ficha de la afeccion identificada`() = runTest(dispatcher) {
        givenIdentified()
        val subject = readyViewModel()
        subject.onIntent(ScanIntent.Capture(image()))

        subject.onIntent(ScanIntent.OpenPestDetail("pest-roya"))

        assertEquals(ScanEffect.NavigateToPestDetail("pest-roya"), subject.effects.first())
    }

    private fun readyViewModel() = viewModel().also { it.onIntent(ScanIntent.StartCamera) }

    private fun givenIdentified(classId: String = "roya") {
        classifier.inference = inference()
        gate.decision = GateDecision.InDomain(
            top = listOf(Prediction(classId, "Roya", 0.91f, "pest-roya")),
            calibratedConfidence = 0.91f,
            oodScore = 0.4f,
        )
    }

    private fun image() = RgbImage(2, 2, IntArray(4))

    /** Hoja verde que llena la foto con un cuadro marrón central de ~30 %. */
    private fun leafImage(): RgbImage {
        val w = 100
        val h = 100
        return RgbImage(w, h, IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            if (x in 23 until 78 && y in 23 until 78) 0xFF784B1E.toInt() else 0xFF3C8C32.toInt()
        })
    }

    private fun inference() = RawInference(
        logits = floatArrayOf(4f, 1f, 0.5f),
        embedding = Embedding(floatArrayOf(1f, 2f, 3f)),
        modelVersion = "2.0.0",
        latencyMillis = 280L,
    )

    private companion object {
        val ROYA_RULE = ZoneRule(
            tipoEnfermedad = "roya", version = 1, calibrada = false,
            filas = listOf(
                ZoneRuleRow(1, 10.0, 20.0, 0.0, 3.0),
                ZoneRuleRow(2, 30.0, 40.0, 3.0, 8.0),
                ZoneRuleRow(3, 60.0, 70.0, 8.0, 15.0),
                ZoneRuleRow(4, 100.0, 100.0, 15.0, 30.0),
            ),
        )

        val ROYA = PestTaxon(
            id = "pest-roya",
            scientificName = "Hemileia vastatrix",
            commonName = "Roya del café",
            localSynonyms = listOf("roya"),
            crop = CropType.CAFE,
            affectedOrgans = emptyList(),
            description = "",
            recommendations = emptyList(),
            imageRefs = emptyList(),
            version = 1,
            kind = co.agrovision.core.model.pest.PestKind.ENFERMEDAD,
            reference = null,
            approval = null,
        )
    }
}

/**
 * `onCleared` es `protected` en `ViewModel`. Se invoca por reflexión porque el
 * comportamiento que hay que verificar —liberar memoria nativa— es exactamente el
 * que se pierde si nadie lo prueba.
 */
private fun androidx.lifecycle.ViewModel.invokeOnCleared() {
    val method = androidx.lifecycle.ViewModel::class.java.getDeclaredMethod("onCleared")
    method.isAccessible = true
    method.invoke(this)
}
