package org.miracum.etl.fhirgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import ca.uhn.fhir.rest.client.exceptions.FhirClientConnectionException;
import ca.uhn.fhir.rest.server.exceptions.InternalErrorException;
import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;
import ca.uhn.fhir.rest.server.exceptions.UnclassifiedServerFailureException;
import ca.uhn.fhir.rest.server.exceptions.UnprocessableEntityException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.web.client.ResourceAccessException;

class AppConfigTest {

  @ParameterizedTest
  @ValueSource(ints = {502, 503, 504})
  void isRetryableRestFailure_withTransientStatusCode_isRetryable(int statusCode) {
    assertThat(
            AppConfig.isRetryableRestFailure(
                new UnclassifiedServerFailureException(statusCode, "unavailable")))
        .isTrue();
  }

  @Test
  void isRetryableRestFailure_withUnprocessableEntity_isNotRetryable() {
    assertThat(AppConfig.isRetryableRestFailure(new UnprocessableEntityException("value rejected")))
        .isFalse();
  }

  @Test
  void isRetryableRestFailure_withBadRequest_isNotRetryable() {
    assertThat(AppConfig.isRetryableRestFailure(new InvalidRequestException("malformed")))
        .isFalse();
  }

  @Test
  void isRetryableRestFailure_withOtherUnclassifiedClientError_isNotRetryable() {
    assertThat(
            AppConfig.isRetryableRestFailure(new UnclassifiedServerFailureException(418, "teapot")))
        .isFalse();
  }

  @Test
  void isRetryableRestFailure_withInternalServerError_isRetryable() {
    assertThat(AppConfig.isRetryableRestFailure(new InternalErrorException("unexpected"))).isTrue();
  }

  @Test
  void isRetryableRestFailure_withConnectionFailure_isRetryable() {
    assertThat(
            AppConfig.isRetryableRestFailure(
                new FhirClientConnectionException("connection refused")))
        .isTrue();
  }

  @Test
  void retryTemplate_withUnprocessableEntity_givesUpAfterTheFirstAttempt() {
    var retryTemplate = createRetryTemplateWithoutBackOff();
    var attempts = new AtomicInteger();

    assertThatThrownBy(
            () ->
                retryTemplate.invoke(
                    () -> {
                      attempts.incrementAndGet();
                      throw new UnprocessableEntityException("value rejected");
                    }))
        .isInstanceOf(UnprocessableEntityException.class);

    assertThat(attempts).hasValue(1);
  }

  @Test
  void retryTemplate_withServiceUnavailable_retriesUntilItSucceeds() {
    var retryTemplate = createRetryTemplateWithoutBackOff();
    var attempts = new AtomicInteger();

    var result =
        retryTemplate.invoke(
            () -> {
              if (attempts.incrementAndGet() < 3) {
                throw new UnclassifiedServerFailureException(503, "unavailable");
              }
              return "done";
            });

    assertThat(result).isEqualTo("done");
    assertThat(attempts).hasValue(3);
  }

  @Test
  void maxRetries_withKafkaEnabled_retriesIndefinitely() {
    assertThat(AppConfig.maxRetries(true)).isEqualTo(Long.MAX_VALUE);
  }

  @Test
  void maxRetries_withKafkaDisabled_givesUpAfterFiveAttempts() {
    assertThat(AppConfig.maxRetries(false)).isEqualTo(4);
  }

  @Test
  void restTemplate_withUnresponsiveServer_failsWithARetryableTimeout() throws Exception {
    var restTemplate =
        new AppConfig()
            .restTemplate(new RestTemplateBuilder(), Duration.ofSeconds(1), Duration.ofMillis(200));

    // accepts connections (via the OS backlog) but never responds
    try (var server = new ServerSocket(0)) {
      var url = "http://localhost:" + server.getLocalPort() + "/api/v1/conversions";

      var exception =
          assertTimeoutPreemptively(
              Duration.ofSeconds(10),
              () -> catchThrowable(() -> restTemplate.getForObject(url, String.class)));

      assertThat(exception).isInstanceOf(ResourceAccessException.class);
      assertThat(AppConfig.isRetryableRestFailure(exception)).isTrue();
    }
  }

  private static RetryTemplate createRetryTemplateWithoutBackOff() {
    return new RetryTemplate(
        RetryPolicy.builder()
            .maxRetries(AppConfig.maxRetries(false))
            .delay(Duration.ZERO)
            .predicate(AppConfig::isRetryableRestFailure)
            .build());
  }
}
