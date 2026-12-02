package org.miracum.etl.fhirgateway.processors;

import java.util.UUID;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Bundle.BundleType;
import org.hl7.fhir.r4.model.Bundle.HTTPVerb;
import org.hl7.fhir.r4.model.Resource;

public final class Bundles {
  private Bundles() {}

  /**
   * Returns the resource itself if it is a Bundle, otherwise wraps it in a transaction bundle with
   * a single entry that sends the resource using the given method.
   */
  public static Bundle of(Resource resource, HTTPVerb method) {
    if (resource instanceof Bundle bundle) {
      return bundle;
    }

    var bundle = new Bundle();
    bundle.setType(BundleType.TRANSACTION);
    bundle.setId(UUID.randomUUID().toString());
    bundle
        .addEntry()
        .setResource(resource)
        .setFullUrl(resource.getId())
        .getRequest()
        .setMethod(method)
        .setUrl(resource.getId());
    return bundle;
  }
}
