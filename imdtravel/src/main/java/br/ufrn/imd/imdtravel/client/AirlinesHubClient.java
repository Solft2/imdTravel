package br.ufrn.imd.imdtravel.client;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import br.ufrn.imd.imdtravel.config.ExternalServicesProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class AirlinesHubClient {

	private final RestClient flightRestClient;
	private final RestClient sellRestClient;

	private final URI baseUrl;
	private final long fallbackMaxAgeMs;
	private final Map<String, CachedFlight> flightCache = new ConcurrentHashMap<>();

	public AirlinesHubClient(
			@Qualifier("flightRestClient") RestClient flightRestClient,
			@Qualifier("sellRestClient") RestClient sellRestClient,
			ExternalServicesProperties properties) {
		this(flightRestClient, sellRestClient, properties, 30000);
	}

	@Autowired
	public AirlinesHubClient(
			@Qualifier("flightRestClient") RestClient flightRestClient,
			@Qualifier("sellRestClient") RestClient sellRestClient,
			ExternalServicesProperties properties,
			@Value("${FLIGHT_FALLBACK_MAX_AGE_MS:30000}") long fallbackMaxAgeMs) {
		this.flightRestClient = flightRestClient;
		this.sellRestClient = sellRestClient;
		this.baseUrl = properties.getAirlineshub().getBaseUrl();
		this.fallbackMaxAgeMs = fallbackMaxAgeMs;
	}

	public FlightResponse getFlight(String flight, String day) {
		URI uri = UriComponentsBuilder.fromUri(baseUrl)
				.pathSegment("flight")
				.queryParam("flight", flight)
				.queryParam("day", day)
				.build()
				.encode()
				.toUri();

		try {
			FlightResponse response = flightRestClient.get()
					.uri(uri)
					.retrieve()
					.body(FlightResponse.class);
			if (response == null) {
				throw new IllegalStateException("AirlinesHub retornou um voo vazio.");
			}
			if (response.priceUSD() == null
					|| response.priceUSD().compareTo(BigDecimal.ZERO) < 0) {
				throw new IllegalStateException("AirlinesHub retornou um preço de voo inválido.");
			}
			flightCache.put(flight + "|" + day, new CachedFlight(response, Instant.now()));
			return response;
		} catch (RestClientException | IllegalStateException exception) {
			if (exception instanceof HttpClientErrorException.NotFound) {
				throw (HttpClientErrorException.NotFound) exception;
			}
			CachedFlight cached = flightCache.get(flight + "|" + day);
			if (cached != null
					&& Duration.between(cached.cachedAt(), Instant.now()).toMillis() <= fallbackMaxAgeMs) {
				throw new FlightFallbackException(cached.response(), exception);
			}
			throw exception;
		}
	}

	public SellResponse sellFlight(String flight, String day) {
		URI uri = UriComponentsBuilder.fromUri(baseUrl)
				.pathSegment("sell")
				.build()
				.toUri();

		return sellRestClient.post()
				.uri(uri)
				.contentType(MediaType.APPLICATION_JSON)
				.body(new SellRequest(flight, day))
				.retrieve()
				.body(SellResponse.class);
	}

	public record FlightResponse(String flight, String day, BigDecimal priceUSD, int seatsAvailable) {
	}

	private record CachedFlight(FlightResponse response, Instant cachedAt) {
	}

	public record SellRequest(String flight, String day) {
	}

	public record SellResponse(String transactionId, int seatsRemaining) {
	}
}
