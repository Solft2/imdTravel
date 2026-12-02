package br.ufrn.imd.imdtravel.client;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;

import br.ufrn.imd.imdtravel.config.ExternalServicesProperties;
import br.ufrn.imd.imdtravel.resilience.CircuitBreaker;
import br.ufrn.imd.imdtravel.resilience.CircuitBreakerOpenException;
import br.ufrn.imd.imdtravel.resilience.DependencyCircuitBreakers;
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
	private final CircuitBreaker circuitBreaker;
	private final URI baseUrl;
	private final long fallbackMaxAgeMs;
	private final BigDecimal initialRate;
	private volatile CachedConversion cachedConversion;

	public ExchangeClient(
			RestClient restClient,
			ExternalServicesProperties properties) {
		this(restClient, properties, defaultCircuitBreakers());
	}

	public ExchangeClient(
			RestClient restClient,
			ExternalServicesProperties properties,
			DependencyCircuitBreakers circuitBreakers) {
		this(restClient, properties, circuitBreakers, 30000, new BigDecimal("5.50"));
	}

	public ExchangeClient(
			RestClient restClient,
			ExternalServicesProperties properties,
			long fallbackMaxAgeMs) {
		this(restClient, properties, defaultCircuitBreakers(), fallbackMaxAgeMs, new BigDecimal("5.50"));
	}

	public ExchangeClient(
			RestClient restClient,
			ExternalServicesProperties properties,
			long fallbackMaxAgeMs,
			BigDecimal initialRate) {
		this(restClient, properties, defaultCircuitBreakers(), fallbackMaxAgeMs, initialRate);
	}

	@Autowired
	public ExchangeClient(
			@Qualifier("exchangeRestClient") RestClient restClient,
			ExternalServicesProperties properties,
			DependencyCircuitBreakers circuitBreakers,
			@Value("${EXCHANGE_FALLBACK_MAX_AGE_MS:30000}") long fallbackMaxAgeMs,
			@Value("${EXCHANGE_INITIAL_RATE:5.50}") BigDecimal initialRate) {
		if (fallbackMaxAgeMs < 0) {
			throw new IllegalArgumentException("EXCHANGE_FALLBACK_MAX_AGE_MS must not be negative.");
		}
		if (initialRate == null
				|| initialRate.compareTo(MIN_RATE) < 0
				|| initialRate.compareTo(MAX_RATE) > 0) {
			throw new IllegalArgumentException(
					"EXCHANGE_INITIAL_RATE must be between 5.00 and 6.00.");
		}
		this.restClient = restClient;
		this.circuitBreaker = circuitBreakers.exchange();
		this.baseUrl = properties.getExchange().getBaseUrl();
		this.fallbackMaxAgeMs = fallbackMaxAgeMs;
		this.initialRate = initialRate;
	}

	public ConversionResponse getConversion() {
		try {
			return circuitBreaker.execute(() -> {
				URI uri = UriComponentsBuilder.fromUri(baseUrl)
						.pathSegment("convert")
						.build()
						.toUri();

				ConversionResponse response = restClient.get()
						.uri(uri)
						.retrieve()
						.body(ConversionResponse.class);
				validateAndCache(response);
				return response;
			});
		} catch (HttpClientErrorException exception) {
			throw exception;
		} catch (RestClientException | IllegalStateException exception) {
			return useConversionFallback(exception);
		} catch (CircuitBreakerOpenException exception) {
			return useConversionFallback(exception);
		}
	}

	private ConversionResponse useConversionFallback(RuntimeException cause) {
		CachedConversion cached = cachedConversion;
		if (cached == null) {
			OffsetDateTime asOf = OffsetDateTime.now();
			cached = new CachedConversion(
					new ConversionResponse(initialRate, asOf),
					asOf.toInstant());
			cachedConversion = cached;
		}
		if (isWithinFallbackAge(cached.dataAsOf())) {
			throw new ExchangeFallbackException(cached.response(), cause);
		}
		throw cause;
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
					"Cotação inválida recebida do Exchange: " + response.rate());
		}
		cachedConversion = new CachedConversion(response, response.asOf().toInstant());
	}

	private static DependencyCircuitBreakers defaultCircuitBreakers() {
		return new DependencyCircuitBreakers(2, 5000, 4);
	}

	public record ConversionResponse(BigDecimal rate, OffsetDateTime asOf) {
	}

	private record CachedConversion(ConversionResponse response, Instant dataAsOf) {
	}
}
