package org.miracum.etl.fhirgateway.stores;

import static net.logstash.logback.argument.StructuredArguments.kv;

import java.util.concurrent.ExecutionException;
import org.hl7.fhir.r4.model.Bundle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExpression("${services.kafka.enabled} and ${services.kafka.store-from-api.enabled}")
public class KafkaFhirResourceRepository implements FhirResourceRepository {

  private static final Logger log = LoggerFactory.getLogger(KafkaFhirResourceRepository.class);

  private final RetryTemplate retryTemplate;
  private final KafkaTemplate<String, Bundle> kafkaTemplate;
  private final String topic;

  public KafkaFhirResourceRepository(
      @Qualifier("kafkaRetryTemplate") RetryTemplate retryTemplate,
      @Value("${services.kafka.store-from-api.output-topic}") String topic,
      KafkaTemplate<String, Bundle> kafkaTemplate) {
    this.retryTemplate = retryTemplate;
    this.topic = topic;
    this.kafkaTemplate = kafkaTemplate;
    kafkaTemplate.setDefaultTopic(topic);
  }

  @Override
  public void save(Bundle bundle) {
    var key = bundle.getEntry().stream().map(Bundle.BundleEntryComponent::getFullUrl).findFirst();
    if (key.isPresent()) {
      log.debug("writing bundle {} to {}", kv("key", key.get()), kv("topic", topic));
      retryTemplate.invoke(() -> send(key.get(), bundle));
    } else {
      log.warn("no resource found in bundle");
    }
  }

  /**
   * Sends the bundle and waits until the broker acknowledged it, so a failed send is retried and
   * surfaces to the caller instead of being lost. The wait is bounded by the producer's
   * delivery.timeout.ms.
   */
  private SendResult<String, Bundle> send(String key, Bundle bundle) {
    try {
      return kafkaTemplate.sendDefault(key, bundle).get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new KafkaException("Interrupted while sending the bundle to " + topic, e);
    } catch (ExecutionException e) {
      throw new KafkaException("Failed to send the bundle to " + topic, e.getCause());
    }
  }
}
