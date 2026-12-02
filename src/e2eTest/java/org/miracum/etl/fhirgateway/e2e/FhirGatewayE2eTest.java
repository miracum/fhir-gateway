package org.miracum.etl.fhirgateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.rest.client.api.IGenericClient;
import ca.uhn.fhir.rest.client.api.ServerValidationModeEnum;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.Stream;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * End-to-end tests of the FHIR Gateway container image together with the services it depends on:
 * the LOINC converter, the FHIR Pseudonymizer backed by Vfps, and a PostgreSQL database.
 *
 * <p>The image under test is set via the {@code FHIR_GATEWAY_IMAGE_NAME} environment variable.
 */
class FhirGatewayE2eTest {

  // the dependency images are kept in sync with dev/docker-compose.gw-deps.yml. Renovate updates
  // them via the custom manager in .renovaterc.json, which expects the "name:tag@digest" form.
  private static final String POSTGRES_IMAGE =
      "docker.io/library/postgres:18.6@sha256:e3d24f6906d0760bf4da0dae872415391ededefad23fd471c47dc53b0ddf3c42";
  private static final String VFPS_IMAGE =
      "ghcr.io/miracum/vfps:v1.31.3@sha256:bce851b0b50539562cbd8de47712fafc71a18e5f4a94623d6db8c3ea05aeed46";
  private static final String FHIR_PSEUDONYMIZER_IMAGE =
      "ghcr.io/miracum/fhir-pseudonymizer:v2.38.0@sha256:d9d10c0ecab62da080730759d48176bb1512522e9fec4171367dda8849361fa8";
  private static final String LOINC_CONVERTER_IMAGE =
      "ghcr.io/miracum/loinc-conversion:v1.16.38@sha256:6a4e30ca600c2b4341a80d8d2275c3957da00f3fab11b6ecf7418b829b800e51";

  private static final String GATEWAY_IMAGE_ENV = "FHIR_GATEWAY_IMAGE_NAME";
  private static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(3);
  private static final FhirContext FHIR_CONTEXT = FhirContext.forR4();

  private static Network network;
  private static PostgreSQLContainer vfpsDb;
  private static GenericContainer<?> vfps;
  private static GenericContainer<?> fhirPseudonymizer;
  private static GenericContainer<?> loincConverter;
  private static PostgreSQLContainer fhirDb;
  private static GenericContainer<?> gateway;
  private static IGenericClient client;

  @BeforeAll
  static void startContainers() throws IOException, InterruptedException {
    var gatewayImage = System.getenv(GATEWAY_IMAGE_ENV);
    if (gatewayImage == null || gatewayImage.isBlank()) {
      throw new IllegalStateException(
          GATEWAY_IMAGE_ENV
              + " must be set to the FHIR Gateway image to test, e.g. one built using"
              + " `docker build -t fhir-gateway:e2e .`");
    }

    network = Network.newNetwork();

    vfpsDb = postgres("vfps-db", "vfps");

    vfps =
        new GenericContainer<>(image(VFPS_IMAGE))
            .withNetwork(network)
            .withNetworkAliases("vfps")
            .withEnv("DOTNET_EnableDiagnostics", "0")
            .withEnv("ForceRunDatabaseMigrations", "true")
            .withEnv(
                "ConnectionStrings__PostgreSQL",
                "Host=vfps-db:5432;Database=vfps;Timeout=60;Max Auto Prepare=5;"
                    + "Application Name=vfps;Maximum Pool Size=50;")
            .withEnv("PGUSER", vfpsDb.getUsername())
            .withEnv("PGPASSWORD", vfpsDb.getPassword())
            .withEnv("Pseudonymization__Caching__Namespaces__IsEnabled", "true")
            .withExposedPorts(8080)
            // /healthz includes the database connection, unlike /readyz
            .waitingFor(Wait.forHttp("/healthz").withStartupTimeout(STARTUP_TIMEOUT))
            .withLogConsumer(containerLogs("vfps"))
            .dependsOn(vfpsDb);

    fhirPseudonymizer =
        new GenericContainer<>(image(FHIR_PSEUDONYMIZER_IMAGE))
            .withNetwork(network)
            .withNetworkAliases("fhir-pseudonymizer")
            .withEnv("DOTNET_EnableDiagnostics", "0")
            .withEnv("Vfps__Address", "dns:///vfps:8081")
            .withEnv("UseSystemTextJsonFhirSerializer", "true")
            .withEnv("PseudonymizationService", "Vfps")
            .withCopyFileToContainer(
                MountableFile.forHostPath(anonymizationConfigPath()), "/etc/anonymization.yaml")
            .withExposedPorts(8080)
            .waitingFor(Wait.forHttp("/ready").withStartupTimeout(STARTUP_TIMEOUT))
            .withLogConsumer(containerLogs("fhir-pseudonymizer"))
            .dependsOn(vfps);

    loincConverter =
        new GenericContainer<>(image(LOINC_CONVERTER_IMAGE))
            .withNetwork(network)
            .withNetworkAliases("loinc-converter")
            .withExposedPorts(8080)
            .waitingFor(Wait.forHttp("/ready").withStartupTimeout(STARTUP_TIMEOUT))
            .withLogConsumer(containerLogs("loinc-converter"));

    fhirDb = postgres("fhir-db", "fhir");

    gateway =
        new GenericContainer<>(DockerImageName.parse(gatewayImage))
            .withNetwork(network)
            .withNetworkAliases("gateway")
            .withEnv("SPRING_DATASOURCE_URL", "jdbc:postgresql://fhir-db:5432/fhir")
            .withEnv("SPRING_DATASOURCE_USERNAME", fhirDb.getUsername())
            .withEnv("SPRING_DATASOURCE_PASSWORD", fhirDb.getPassword())
            .withEnv("SERVICES_PSEUDONYMIZER_ENABLED", "true")
            .withEnv("SERVICES_PSEUDONYMIZER_URL", "http://fhir-pseudonymizer:8080/fhir")
            .withEnv("SERVICES_LOINC_CONVERSIONS_ENABLED", "true")
            .withEnv("SERVICES_LOINC_CONVERSIONS_URL", "http://loinc-converter:8080/api/v1")
            .withEnv("SERVICES_FHIRSERVER_ENABLED", "false")
            .withEnv("SERVICES_PSQL_ENABLED", "true")
            .withEnv("SERVICES_KAFKA_ENABLED", "false")
            .withExposedPorts(8080)
            .waitingFor(
                Wait.forHttp("/actuator/health/readiness").withStartupTimeout(STARTUP_TIMEOUT))
            .withLogConsumer(containerLogs("gateway"))
            .dependsOn(fhirDb, fhirPseudonymizer, loincConverter);

    // starts the containers in parallel, each only once the ones it depends on are up
    Startables.deepStart(gateway).join();

    createVfpsNamespace("PATIENT", "p-");
    createVfpsNamespace("FALL", "f-");

    FHIR_CONTEXT.getRestfulClientFactory().setServerValidationMode(ServerValidationModeEnum.NEVER);
    client =
        FHIR_CONTEXT.newRestfulGenericClient(
            "http://%s:%d/fhir".formatted(gateway.getHost(), gateway.getMappedPort(8080)));
  }

  @AfterAll
  static void stopContainers() {
    Stream.of(gateway, fhirDb, loincConverter, fhirPseudonymizer, vfps, vfpsDb)
        .filter(c -> c != null)
        .forEach(GenericContainer::stop);
    if (network != null) {
      network.close();
    }
  }

  @Test
  void observationLoincIsHarmonized() {
    var response = send(loadBundle("bundle.json"));

    var observation = (Observation) response.getEntryFirstRep().getResource();
    var quantity = observation.getValueQuantity();

    assertThat(quantity.getValue()).isEqualByComparingTo("113.526");
    assertThat(quantity.getUnit()).isEqualTo("mg/dL");
    assertThat(quantity.getCode()).isEqualTo("mg/dL");
  }

  @Test
  void observationIsPseudonymized() {
    var bundle = loadBundle("bundle.json");
    var original = (Observation) bundle.getEntryFirstRep().getResource();
    var originalEncounterId = original.getEncounter().getReferenceElement().getIdPart();
    var originalSubjectId = original.getSubject().getReferenceElement().getIdPart();

    var response = send(bundle);

    var observation = (Observation) response.getEntryFirstRep().getResource();
    assertThat(observation.getEncounter().getReference()).doesNotContain(originalEncounterId);
    assertThat(observation.getSubject().getReference()).doesNotContain(originalSubjectId);
  }

  @Test
  void patientIsPseudonymized() {
    var bundle = loadBundle("bundle.json");
    var originalPatientId = bundle.getEntry().get(1).getResource().getIdPart();

    var response = send(bundle);

    var patient = (Patient) response.getEntry().get(1).getResource();
    assertThat(patient.getIdPart()).isNotBlank().doesNotContain(originalPatientId);
  }

  @Test
  void deleteBundleIsAccepted() {
    var response = send(loadBundle("delete-bundle.json"));

    assertThat(response).isNotNull();
    assertThat(response.getEntry()).isNotEmpty();
  }

  private static Bundle send(Bundle bundle) {
    return client.transaction().withBundle(bundle).execute();
  }

  private static Bundle loadBundle(String name) {
    try (InputStream stream = FhirGatewayE2eTest.class.getResourceAsStream("/" + name)) {
      if (stream == null) {
        throw new IllegalArgumentException("test resource not found: " + name);
      }
      return FHIR_CONTEXT.newJsonParser().parseResource(Bundle.class, stream);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static PostgreSQLContainer postgres(String alias, String databaseName) {
    return new PostgreSQLContainer(image(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))
        .withNetwork(network)
        .withNetworkAliases(alias)
        .withDatabaseName(databaseName)
        .withLogConsumer(containerLogs(alias));
  }

  private static void createVfpsNamespace(String name, String prefix)
      throws IOException, InterruptedException {
    var body =
        """
        {"name": "%s", "pseudonymGenerationMethod": 0, "pseudonymLength": 32, \
        "pseudonymPrefix": "%s"}"""
            .formatted(name, prefix);
    var request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://%s:%d/v1/namespaces"
                        .formatted(vfps.getHost(), vfps.getMappedPort(8080))))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();

    try (var http = HttpClient.newHttpClient()) {
      var response = http.send(request, HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode())
          .as("creating the vfps namespace %s: %s", name, response.body())
          .isBetween(200, 299);
    }
  }

  private static DockerImageName image(String reference) {
    return DockerImageName.parse(reference);
  }

  private static Path anonymizationConfigPath() {
    var path = System.getProperty("e2e.anonymizationConfigPath");
    return path != null ? Path.of(path) : Path.of("dev", "anonymization.yaml");
  }

  private static Slf4jLogConsumer containerLogs(String name) {
    return new Slf4jLogConsumer(LoggerFactory.getLogger("container." + name))
        .withSeparateOutputStreams();
  }
}
