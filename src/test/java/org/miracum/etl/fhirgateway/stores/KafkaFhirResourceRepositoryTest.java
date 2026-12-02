package org.miracum.etl.fhirgateway.stores;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Bundle.HTTPVerb;
import org.hl7.fhir.r4.model.Patient;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

@ExtendWith(MockitoExtension.class)
class KafkaFhirResourceRepositoryTest {

  private static final String TOPIC = "fhir.gateway.output";
  private static final String KEY = "Patient/123";

  @Mock private KafkaTemplate<String, Bundle> kafkaTemplate;
  @Captor private ArgumentCaptor<ProducerRecord<String, Bundle>> sent;

  @Test
  void save_withFailedSend_retriesUntilTheBrokerAcknowledges() {
    when(kafkaTemplate.send(any(ProducerRecord.class)))
        .thenReturn(failedSend())
        .thenReturn(failedSend())
        .thenReturn(acknowledged());

    repository(5).save(bundleWithFullUrl());

    verify(kafkaTemplate, times(3)).send(any(ProducerRecord.class));
  }

  @Test
  void save_withSendStillFailingAfterAllRetries_throws() {
    when(kafkaTemplate.send(any(ProducerRecord.class))).thenAnswer(invocation -> failedSend());

    assertThatThrownBy(() -> repository(2).save(bundleWithFullUrl()))
        .isInstanceOf(KafkaException.class)
        .hasRootCauseMessage("broker unavailable");

    verify(kafkaTemplate, times(3)).send(any(ProducerRecord.class));
  }

  @Test
  void save_withFullUrl_sendsTheBundleToTheTopicKeyedByIt() {
    var bundle = bundleWithFullUrl();

    var record = save(bundle);

    assertThat(record.topic()).isEqualTo(TOPIC);
    assertThat(record.key()).isEqualTo(KEY);
    assertThat(record.value()).isSameAs(bundle);
  }

  @Test
  void save_withEntryWithoutFullUrl_usesTheVersionlessResourceIdAsKey() {
    var bundle = new Bundle();
    bundle.addEntry().setResource(new Patient().setId("Patient/123/_history/2"));

    assertThat(save(bundle).key()).isEqualTo(KEY);
  }

  @Test
  void save_withDeleteEntry_usesTheRequestUrlAsKey() {
    var bundle = new Bundle();
    bundle.addEntry().getRequest().setMethod(HTTPVerb.DELETE).setUrl(KEY);

    assertThat(save(bundle).key()).isEqualTo(KEY);
  }

  @Test
  void save_withoutAnyIdentifiableEntry_sendsWithoutKey() {
    var bundle = new Bundle();
    bundle.addEntry().setResource(new Patient());

    assertThat(save(bundle).key()).isNull();
  }

  @Test
  void save_withEmptyBundle_sendsNothing() {
    repository(0).save(new Bundle());

    verify(kafkaTemplate, never()).send(any(ProducerRecord.class));
  }

  private ProducerRecord<String, Bundle> save(Bundle bundle) {
    when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(acknowledged());

    repository(0).save(bundle);

    verify(kafkaTemplate).send(sent.capture());
    return sent.getValue();
  }

  private KafkaFhirResourceRepository repository(long maxRetries) {
    var retryTemplate =
        new RetryTemplate(
            RetryPolicy.builder().maxRetries(maxRetries).delay(Duration.ZERO).build());
    return new KafkaFhirResourceRepository(retryTemplate, TOPIC, kafkaTemplate);
  }

  private static Bundle bundleWithFullUrl() {
    var bundle = new Bundle();
    bundle.addEntry().setFullUrl(KEY).setResource(new Patient().setId(KEY));
    return bundle;
  }

  private static CompletableFuture<SendResult<String, Bundle>> acknowledged() {
    return CompletableFuture.completedFuture(new SendResult<>(null, null));
  }

  private static CompletableFuture<@Nullable SendResult<String, Bundle>> failedSend() {
    return CompletableFuture.failedFuture(new IllegalStateException("broker unavailable"));
  }
}
