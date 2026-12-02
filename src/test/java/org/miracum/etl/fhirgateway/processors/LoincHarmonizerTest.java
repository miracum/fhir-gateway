package org.miracum.etl.fhirgateway.processors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Quantity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.miracum.etl.fhirgateway.FhirSystemsConfig;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

class LoincHarmonizerTest {

  private static final String LOINC_SYSTEM = "http://loinc.org";
  private static final String CONVERSIONS_URL = "http://loinc-converter.test/api/v1/conversions";

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private MockRestServiceServer loincConverter;
  private LoincHarmonizer harmonizer;

  @BeforeEach
  void setUp() {
    Metrics.addRegistry(meterRegistry);

    var restTemplate = new RestTemplate();
    loincConverter = MockRestServiceServer.bindTo(restTemplate).build();
    harmonizer =
        new LoincHarmonizer(
            restTemplate,
            URI.create("http://loinc-converter.test/api/v1"),
            new FhirSystemsConfig(LOINC_SYSTEM),
            false,
            new RetryTemplate(RetryPolicy.builder().maxRetries(0).build()));
  }

  @AfterEach
  void tearDown() {
    Metrics.removeRegistry(meterRegistry);
  }

  @Test
  void process_withCodingWithoutSystem_harmonizesTheLoincCoding() {
    var observation = glucoseObservation();
    observation.getCode().getCoding().addFirst(new Coding().setCode("local-glucose"));
    loincConverter
        .expect(requestTo(startsWith(CONVERSIONS_URL)))
        .andRespond(
            withSuccess(
                """
                {"loinc": "15074-8", "unit": "mg/dL", "value": 113.526, "display": "Glucose"}""",
                MediaType.APPLICATION_JSON));

    var harmonized = harmonizer.process(observation);

    assertThat(harmonized.getValueQuantity().getValue()).isEqualByComparingTo("113.526");
    assertThat(harmonized.getValueQuantity().getCode()).isEqualTo("mg/dL");
    assertThat(harmonized.getCode().getCoding().get(1).getDisplay()).isEqualTo("Glucose");
    loincConverter.verify();
  }

  @Test
  void process_withFailingConversion_returnsTheOriginalAndCountsTheErrorPerUnit() {
    var observation = glucoseObservation();
    loincConverter
        .expect(ExpectedCount.times(2), requestTo(startsWith(CONVERSIONS_URL)))
        .andRespond(withBadRequest());

    var harmonized = harmonizer.process(observation);
    harmonizer.process(glucoseObservation());

    assertThat(harmonized).isSameAs(observation);
    assertThat(
            meterRegistry
                .get("fhirgateway.loinc.conversion.errors.total")
                .tag("unitcode", "mmol/L")
                .counter()
                .count())
        .isEqualTo(2);
  }

  private static Observation glucoseObservation() {
    var observation = new Observation();
    observation.getCode().addCoding(new Coding().setSystem(LOINC_SYSTEM).setCode("15074-8"));
    observation.setValue(new Quantity().setValue(6.3).setUnit("mmol/l").setCode("mmol/L"));
    return observation;
  }
}
