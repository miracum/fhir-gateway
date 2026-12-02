package org.miracum.etl.fhirgateway.stores;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.parser.IParser;
import ca.uhn.fhir.rest.client.api.IGenericClient;
import org.hl7.fhir.r4.model.Bundle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExpression("${services.fhirServer.enabled}")
public class FhirServerResourceRepository implements FhirResourceRepository {

  private static final Logger log = LoggerFactory.getLogger(FhirServerResourceRepository.class);

  private final IParser fhirParser;
  private final IGenericClient client;
  private final RetryTemplate retryTemplate;

  @Autowired
  public FhirServerResourceRepository(
      FhirContext fhirContext,
      IGenericClient client,
      @Qualifier("fhirServerRetryTemplate") RetryTemplate retryTemplate) {
    this.fhirParser = fhirContext.newJsonParser();
    this.client = client;
    this.retryTemplate = retryTemplate;
  }

  @Override
  public void save(Bundle bundle) {
    // encoding the bundles is costly, so only done if they are actually logged
    if (log.isDebugEnabled()) {
      log.debug("Sending bundle with contents {}", fhirParser.encodeResourceToString(bundle));
    }

    var response = retryTemplate.invoke(() -> client.transaction().withBundle(bundle).execute());

    if (log.isDebugEnabled()) {
      log.debug("Received response with contents {}", fhirParser.encodeResourceToString(response));
    }
  }
}
