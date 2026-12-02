
package br.ufrn.imd.imdtravel.client;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;

import br.ufrn.imd.imdtravel.config.ExternalServicesProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class ExchangeClient {

    private static final BigDecimal MIN_RATE = new BigDecimal("5.00");
    private static final BigDecimal MAX_RATE = new BigDecimal("6.00");

    private final RestClient restClient;

    private final URI baseUrl;
    private final long fallbackMaxAgeMs;
    private final BigDecimal initialRate;
    private volatile CachedConversion cachedConversion;

    public ExchangeClient(
            @Qualifier("exchangeRestClient") RestClient restClient,
            ExternalServicesProperties properties) {
        this(restClient, properties, 30000, new BigDecimal("5.50"));
    }

    public ExchangeClient(
            RestClient restClient,
            ExternalServicesProperties properties,
            long fallbackMaxAgeMs) {
        this(restClient, properties, fallbackMaxAgeMs, new BigDecimal("5.50"));
    }

    @Autowired
    public ExchangeClient(
            @Qualifier("exchangeRestClient") RestClient restClient,
            ExternalServicesProperties properties,
            @Value("${EXCHANGE_FALLBACK_MAX_AGE_MS:30000}") long fallbackMaxAgeMs,
            @Value("${EXCHANGE_INITIAL_RATE:5.50}") BigDecimal initialRate) {
        this.restClient = restClient;
        this.baseUrl = properties.getExchange().getBaseUrl();
        if (fallbackMaxAgeMs < 0) {
            throw new IllegalArgumentException("EXCHANGE_FALLBACK_MAX_AGE_MS must not be negative.");
        }
        this.fallbackMaxAgeMs = fallbackMaxAgeMs;
        if (initialRate == null
                || initialRate.compareTo(MIN_RATE) < 0
                || initialRate.compareTo(MAX_RATE) > 0) {
            throw new IllegalArgumentException(
                    "EXCHANGE_INITIAL_RATE must be between 5.00 and 6.00.");
        }
        this.initialRate = initialRate;
    }

    public ConversionResponse getConversion() {
        URI uri = UriComponentsBuilder.fromUri(baseUrl)
                .pathSegment("convert")
                .build()
                .toUri();

        try {
            ConversionResponse response = restClient.get()
                    .uri(uri)
                    .retrieve()
                    .body(ConversionResponse.class);
            validateAndCache(response);
            return response;
        } catch (RestClientException | IllegalStateException exception) {
            if (exception instanceof HttpClientErrorException) {
                throw exception;
            }
            CachedConversion cached = cachedConversion;
            if (cached == null) {
                OffsetDateTime asOf = OffsetDateTime.now();
                cached = new CachedConversion(
                        new ConversionResponse(initialRate, asOf),
                        asOf.toInstant());
                cachedConversion = cached;
            }
            if (isWithinFallbackAge(cached.dataAsOf())) {
                throw new ExchangeFallbackException(cached.response(), exception);
            }
            throw exception;
        }
    }

    private boolean isWithinFallbackAge(Instant dataAsOf) {
        if (fallbackMaxAgeMs == 0) {
            return false;
        }
        Duration age = Duration.between(dataAsOf, Instant.now());
        return !age.isNegative() && age.compareTo(Duration.ofMillis(fallbackMaxAgeMs)) <= 0;
    }

    private void validateAndCache(ConversionResponse response) {
        if (response == null || response.rate() == null || response.asOf() == null) {
            throw new IllegalStateException("Exchange retornou uma cotação inválida.");
        }
        if (response.rate().compareTo(MIN_RATE) < 0
                || response.rate().compareTo(MAX_RATE) > 0) {
            throw new IllegalStateException(
                    "Cotação inválida recebida do Exchange: " + response.rate()
            );
        }
        cachedConversion = new CachedConversion(response, response.asOf().toInstant());
    }

    public record ConversionResponse(BigDecimal rate, OffsetDateTime asOf) {
    }

    private record CachedConversion(ConversionResponse response, Instant dataAsOf) {
    }
}
