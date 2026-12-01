package co.agrovision.core.designsystem.component

import co.agrovision.core.model.pest.PestKind
import co.agrovision.core.model.pest.SeverityLevel

/** Severidad orientativa por tipo de problema, para la tira de la ficha, el Inicio y el resultado. */
fun PestKind.indicativeSeverity(): SeverityLevel = when (this) {
    PestKind.ENFERMEDAD -> SeverityLevel.ALTO
    PestKind.PLAGA -> SeverityLevel.MODERADO
    PestKind.DEFICIENCIA -> SeverityLevel.INCIPIENTE
    PestKind.SANO -> SeverityLevel.SANO
    PestKind.OTRO -> SeverityLevel.INCIPIENTE
}
