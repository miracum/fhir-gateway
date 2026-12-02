package org.miracum.etl.fhirgateway.stores;

import static net.logstash.logback.argument.StructuredArguments.kv;

import java.util.Optional;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Bundle.BundleEntryComponent;
import org.jspecify.annotations.Nullable;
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
  }

  @Override
  public void save(Bundle bundle) {
    if (bundle.getEntry().isEmpty()) {
      log.warn("Not writing bundle without any entries to {}", kv("topic", topic));
      return;
    }

    // bundles without any identifiable entry are sent without a key
    var key =
        bundle.getEntry().stream().map(this::messageKey).flatMap(Optional::stream).findFirst();
    log.debug("writing bundle {} to {}", kv("key", key.orElse(null)), kv("topic", topic));
    retryTemplate.invoke(() -> send(key.orElse(null), bundle));
  }

  /**
   * The key identifying an entry: its fullUrl, which is optional in a bundle, falling back to the
   * id of its resource and the URL of its request, e.g. for DELETE entries without a resource.
   */
  private Optional<String> messageKey(BundleEntryComponent entry) {
    if (entry.hasFullUrl()) {
      return Optional.of(entry.getFullUrl());
    }
    if (entry.hasResource() && entry.getResource().hasIdElement()) {
      return Optional.of(entry.getResource().getIdElement().toUnqualifiedVersionless().getValue());
    }
    if (entry.getRequest().hasUrl()) {
      return Optional.of(entry.getRequest().getUrl());
    }
    return Optional.empty();
  }

  /**
   * Sends the bundle and waits until the broker acknowledged it, so a failed send is retried and
   * surfaces to the caller instead of being lost. The wait is bounded by the producer's
   * delivery.timeout.ms.
   */
  private SendResult<String, Bundle> send(@Nullable String key, Bundle bundle) {
    try {
      return kafkaTemplate.send(new ProducerRecord<>(topic, key, bundle)).get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new KafkaException("Interrupted while sending the bundle to " + topic, e);
    } catch (ExecutionException e) {
      throw new KafkaException("Failed to send the bundle to " + topic, e.getCause());
    }
  }
}
