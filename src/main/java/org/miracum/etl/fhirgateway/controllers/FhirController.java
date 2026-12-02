package org.miracum.etl.fhirgateway.controllers;

import static net.logstash.logback.argument.StructuredArguments.kv;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.parser.IParser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Bundle.BundleType;
import org.hl7.fhir.r4.model.Bundle.HTTPVerb;
import org.hl7.fhir.r4.model.Resource;
import org.miracum.etl.fhirgateway.processors.Bundles;
import org.miracum.etl.fhirgateway.processors.ResourcePipeline;
import org.miracum.etl.fhirgateway.stores.KafkaFhirResourceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(
    value = "/fhir",
    produces = {"application/json", "application/fhir+json"})
@ResponseBody
public class FhirController {
  private static final Logger log = LoggerFactory.getLogger(FhirController.class);

  private final IParser fhirParser;
  private final ResourcePipeline pipeline;
  private final Optional<KafkaFhirResourceRepository> kafkaStore;
  private final String capabilityStatement;

  @Autowired
  public FhirController(
      FhirContext fhirContext,
      ResourcePipeline pipeline,
      Optional<KafkaFhirResourceRepository> kafkaStore) {
    this.fhirParser = fhirContext.newJsonParser();
    this.pipeline = pipeline;
    this.kafkaStore = kafkaStore;
    this.capabilityStatement = loadCapabilityStatement();
  }

  private static String loadCapabilityStatement() {
    try {
      return new ClassPathResource("static/fhir-metadata.json")
          .getContentAsString(StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to load the FHIR capability statement", e);
    }
  }

  @PostMapping
  public ResponseEntity<String> postFhirRoot(@RequestBody String body) {
    var resource = fhirParser.parseResource(body);

    if (resource instanceof Bundle bundle) {
      log.debug("Got bundle of size {}", kv("bundleSize", bundle.getEntry().size()));

      if (bundle.isEmpty()) {
        log.error("Received empty bundle");
        return new ResponseEntity<>(HttpStatus.BAD_REQUEST);
      }

      var processed = pipeline.process(bundle);
      if (kafkaStore.isPresent()) {
        this.kafkaStore.get().save(processed);
      }

      return ResponseEntity.ok(fhirParser.encodeResourceToString(processed));
    } else {
      log.error("Received a non-Bundle resource on the base endpoint");
      return new ResponseEntity<>(HttpStatus.BAD_REQUEST);
    }
  }

  @GetMapping(value = "/metadata")
  public String getCapabilities() {
    return capabilityStatement;
  }

  @PostMapping(value = {"/{resourceType}", "/{resourceType}/{id}"})
  public ResponseEntity<String> postResource(@RequestBody String body) {
    return handlePostPutResource(body, HTTPVerb.POST);
  }

  @PutMapping(value = {"/{resourceType}", "/{resourceType}/{id}"})
  public ResponseEntity<String> putResource(@RequestBody String body) {
    return handlePostPutResource(body, HTTPVerb.PUT);
  }

  @DeleteMapping(value = {"/{resourceType}/{id}"})
  public ResponseEntity<String> deleteResource(
      @PathVariable(value = "resourceType") String resourceType,
      @PathVariable(value = "id") String resourceId) {
    var resourceUrl = String.format("%s/%s", resourceType, resourceId);

    var bundle = new Bundle();
    bundle.setType(BundleType.BATCH);
    bundle.setId(UUID.randomUUID().toString());
    bundle.addEntry().getRequest().setMethod(HTTPVerb.DELETE).setUrl(resourceUrl);

    var processed = pipeline.process(bundle);
    return ResponseEntity.ok(fhirParser.encodeResourceToString(processed));
  }

  private ResponseEntity<String> handlePostPutResource(String body, HTTPVerb method) {
    var resource = (Resource) fhirParser.parseResource(body);

    var processed = pipeline.process(Bundles.of(resource, method));
    if (kafkaStore.isPresent()) {
      this.kafkaStore.get().save(processed);
    }
    return ResponseEntity.ok(fhirParser.encodeResourceToString(processed));
  }
}
