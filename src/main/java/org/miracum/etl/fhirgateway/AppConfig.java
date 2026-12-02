package org.miracum.etl.fhirgateway;

import static net.logstash.logback.argument.StructuredArguments.kv;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.okhttp.client.OkHttpRestfulClientFactory;
import ca.uhn.fhir.rest.client.api.IGenericClient;
import ca.uhn.fhir.rest.client.exceptions.FhirClientConnectionException;
import ca.uhn.fhir.rest.client.interceptor.BasicAuthInterceptor;
import ca.uhn.fhir.rest.server.exceptions.BaseServerResponseException;
import ca.uhn.fhir.rest.server.exceptions.InternalErrorException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.binder.okhttp3.OkHttpMetricsEventListener;
import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import okhttp3.ConnectionPool;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import okio.GzipSink;
import okio.Okio;
import org.jspecify.annotations.Nullable;
import org.miracum.etl.fhirgateway.config.FhirClientTimeoutConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.retry.RetryListener;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryState;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.core.retry.Retryable;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

@Configuration
public class AppConfig {
  private static final Logger LOG = LoggerFactory.getLogger(AppConfig.class);

  private static final int KEEP_ALIVE_DURATION_MILLISECONDS = 100;

  private static final Set<Integer> TRANSIENT_HTTP_STATUS_CODES = Set.of(502, 503, 504);

  private static final long INDEFINITELY = Long.MAX_VALUE;

  // i.e. 5 attempts in total
  private static final long MAX_RETRIES_WITHOUT_KAFKA = 4;

  @Bean
  FhirContext fhirContext(
      @Value("${features.use-load-balancer-optimized-connection-pool}")
          boolean useLoadBalancerConnectionPool,
      @Value("${features.use-fhir-client-request-compression}") boolean useRequestCompression,
      @Value("${features.connection-pool-max-idle-connections}") int maxIdleConnections,
      FhirClientTimeoutConfig timeoutConfig) {
    var fhirContext = FhirContext.forR4();

    var connectionPool = new ConnectionPool();
    if (useLoadBalancerConnectionPool) {
      connectionPool =
          new ConnectionPool(
              maxIdleConnections, KEEP_ALIVE_DURATION_MILLISECONDS, TimeUnit.MILLISECONDS);
    }

    var clientBuilder =
        new OkHttpClient.Builder()
            .connectionPool(connectionPool)
            .callTimeout(timeoutConfig.call())
            .readTimeout(timeoutConfig.read())
            .connectTimeout(timeoutConfig.connect())
            .eventListener(
                OkHttpMetricsEventListener.builder(Metrics.globalRegistry, "fhir.client").build());

    if (useRequestCompression) {
      clientBuilder.addInterceptor(new GzipRequestInterceptor());
    }

    var okHttpFactory = new OkHttpRestfulClientFactory(fhirContext);
    okHttpFactory.setHttpClient(clientBuilder.build());

    fhirContext.setRestfulClientFactory(okHttpFactory);
    return fhirContext;
  }

  @Bean
  IGenericClient fhirClient(
      FhirContext fhirContext,
      @Value("${services.fhirServer.auth.basic.username}") String username,
      @Value("${services.fhirServer.auth.basic.password}") String password,
      @Value("${services.fhirServer.auth.basic.enabled}") boolean isBasicAuthEnabled,
      @Value("${services.fhirServer.url}") String fhirServerUrl) {
    var client = fhirContext.newRestfulGenericClient(fhirServerUrl);

    if (isBasicAuthEnabled) {
      client.registerInterceptor(new BasicAuthInterceptor(username, password));
    }

    return client;
  }

  @Bean
  public RestTemplate restTemplate(
      RestTemplateBuilder builder,
      @Value("${services.loinc.conversions.client-timeouts.connect}") Duration connectTimeout,
      @Value("${services.loinc.conversions.client-timeouts.read}") Duration readTimeout) {
    // without them, a hung LOINC conversion service would block processing forever, as the
    // request would neither complete nor fail and so never be retried
    return builder.connectTimeout(connectTimeout).readTimeout(readTimeout).build();
  }

  /** Retries calls to the pseudonymizer and the LOINC conversion service. */
  @Bean
  @Primary
  @Qualifier("restRetryTemplate")
  public RetryTemplate retryTemplate(@Value("${services.kafka.enabled}") boolean isKafkaEnabled) {
    return retryTemplate(
        "HTTP request", maxRetries(isKafkaEnabled), AppConfig::isRetryableRestFailure, null);
  }

  @Bean
  @Qualifier("fhirServerRetryTemplate")
  @ConditionalOnExpression("${services.fhirServer.enabled}")
  public RetryTemplate fhirServerRetryTemplate(
      @Value("${services.kafka.enabled}") boolean isKafkaEnabled) {
    return retryTemplate(
        "Sending the bundle to the FHIR server",
        maxRetries(isKafkaEnabled),
        AppConfig::isRetryableRestFailure,
        Metrics.counter("fhirgateway.fhirserver.transact.errors"));
  }

  @Bean
  @Qualifier("databaseRetryTemplate")
  @ConditionalOnExpression("${services.psql.enabled}")
  public RetryTemplate databaseRetryTemplate(
      @Value("${services.kafka.enabled}") boolean isKafkaEnabled) {
    return retryTemplate(
        "Database operation",
        maxRetries(isKafkaEnabled),
        throwable -> true,
        Metrics.counter("fhirgateway.postgres.batchupdate.errors"));
  }

  @Bean
  @Qualifier("kafkaRetryTemplate")
  @ConditionalOnExpression("${services.kafka.store-from-api.enabled}")
  public RetryTemplate kafkaRetryTemplate() {
    return retryTemplate("Producing to Kafka", INDEFINITELY, throwable -> true, null);
  }

  /**
   * When consuming from Kafka, failures are retried indefinitely instead of moving on to the next
   * message, so a temporarily unavailable service doesn't cause messages to be skipped.
   */
  static long maxRetries(boolean isKafkaEnabled) {
    return isKafkaEnabled ? INDEFINITELY : MAX_RETRIES_WITHOUT_KAFKA;
  }

  static RetryTemplate retryTemplate(
      String operation,
      long maxRetries,
      Predicate<Throwable> isRetryable,
      @Nullable Counter failedAttempts) {
    var policy =
        RetryPolicy.builder()
            .maxRetries(maxRetries)
            .delay(Duration.ofSeconds(5))
            .jitter(Duration.ofSeconds(2))
            .multiplier(2)
            .maxDelay(Duration.ofMinutes(5))
            .predicate(isRetryable)
            .build();

    var retryTemplate = new RetryTemplate(policy);
    retryTemplate.setRetryListener(
        new RetryListener() {
          @Override
          public void onRetryableExecution(
              RetryPolicy retryPolicy, Retryable<?> retryable, RetryState state) {
            if (state.isSuccessful()) {
              return;
            }
            var lastException = state.getLastException();
            LOG.warn(
                "{} failed: {}. Attempt {} of at most {}",
                operation,
                lastException == null ? "unknown error" : lastException.getMessage(),
                kv("attempt", state.getRetryCount() + 1),
                kv("maxAttempts", maxRetries == INDEFINITELY ? "unlimited" : maxRetries + 1));
            if (failedAttempts != null) {
              failedAttempts.increment();
            }
          }
        });
    return retryTemplate;
  }

  /**
   * Which failures of a REST call (to the FHIR server, the pseudonymizer, or the LOINC conversion
   * service) are worth retrying. Anything not retried - e.g. a 422 from the pseudonymizer for a
   * value its pseudonymization service rejects - propagates, so the message ends up in the dead
   * letter topic instead of blocking its partition.
   */
  static boolean isRetryableRestFailure(Throwable throwable) {
    // HAPI has no dedicated exception for these, they surface as an
    // UnclassifiedServerFailureException, so are told apart by their status code instead.
    if (throwable instanceof BaseServerResponseException exc
        && TRANSIENT_HTTP_STATUS_CODES.contains(exc.getStatusCode())) {
      return true;
    }
    return throwable instanceof HttpServerErrorException
        || throwable instanceof ResourceAccessException
        || throwable instanceof FhirClientConnectionException
        || throwable instanceof InternalErrorException;
  }

  // <https://github.com/square/okhttp/blob/master/samples/guide/src/main/java/okhttp3/recipes/RequestBodyCompression.java>
  static class GzipRequestInterceptor implements Interceptor {
    @Override
    public Response intercept(Chain chain) throws IOException {
      Request originalRequest = chain.request();
      if (originalRequest.body() == null || originalRequest.header("Content-Encoding") != null) {
        return chain.proceed(originalRequest);
      }

      Request compressedRequest =
          originalRequest
              .newBuilder()
              .header("Content-Encoding", "gzip")
              .method(originalRequest.method(), gzip(originalRequest.body()))
              .build();
      return chain.proceed(compressedRequest);
    }

    // <https://github.com/square/okhttp/commit/71a759f77e7dc31939954b5eeb70065f29ee59ad>
    private RequestBody gzip(final RequestBody body) {
      return new RequestBody() {
        @Override
        public MediaType contentType() {
          return body.contentType();
        }

        @Override
        public long contentLength() {
          return -1; // We don't know the compressed length in advance!
        }

        @Override
        public void writeTo(BufferedSink sink) throws IOException {
          BufferedSink gzipSink = Okio.buffer(new GzipSink(sink));
          body.writeTo(gzipSink);
          gzipSink.close();
        }
      };
    }
  }
}
