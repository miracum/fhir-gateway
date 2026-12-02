package org.miracum.etl.fhirgateway.stores;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

@ExtendWith(MockitoExtension.class)
class KafkaFhirResourceRepositoryTest {

  private static final String KEY = "Patient/123";

  @Mock private KafkaTemplate<String, Bundle> kafkaTemplate;

  @Test
  void save_withFailedSend_retriesUntilTheBrokerAcknowledges() {
    var bundle = bundle();
    when(kafkaTemplate.sendDefault(KEY, bundle))
        .thenReturn(failedSend())
        .thenReturn(failedSend())
        .thenReturn(CompletableFuture.completedFuture(new SendResult<>(null, null)));

    repository(5).save(bundle);

    verify(kafkaTemplate, times(3)).sendDefault(KEY, bundle);
  }

  @Test
  void save_withSendStillFailingAfterAllRetries_throws() {
    var bundle = bundle();
    when(kafkaTemplate.sendDefault(KEY, bundle)).thenAnswer(invocation -> failedSend());

    assertThatThrownBy(() -> repository(2).save(bundle))
        .isInstanceOf(KafkaException.class)
        .hasRootCauseMessage("broker unavailable");

    verify(kafkaTemplate, times(3)).sendDefault(KEY, bundle);
  }

  private KafkaFhirResourceRepository repository(long maxRetries) {
    var retryTemplate =
        new RetryTemplate(
            RetryPolicy.builder().maxRetries(maxRetries).delay(Duration.ZERO).build());
    return new KafkaFhirResourceRepository(retryTemplate, "fhir.gateway.output", kafkaTemplate);
  }

  private static Bundle bundle() {
    var bundle = new Bundle();
    bundle.addEntry().setFullUrl(KEY).setResource(new Patient().setId(KEY));
    return bundle;
  }

  private static CompletableFuture<SendResult<String, Bundle>> failedSend() {
    return CompletableFuture.failedFuture(new IllegalStateException("broker unavailable"));
  }
}
