package org.miracum.etl.fhirgateway.models.loinc;

import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

/** A response of the LOINC conversion service. */
public record LoincConversion(
    @Nullable String loinc,
    @Nullable String unit,
    @Nullable BigDecimal value,
    @Nullable String id,
    @Nullable String display) {}
