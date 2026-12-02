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
	private final String catalogFlights;
	private final String catalogBasePrices;
	private final java.math.BigDecimal catalogPriceStep;
	private final java.time.LocalDate catalogStartDate;
	private final int catalogDays;
	private final Map<String, CachedFlight> flightCache = new ConcurrentHashMap<>();

	public AirlinesHubClient(
			@Qualifier("flightRestClient") RestClient flightRestClient,
			@Qualifier("sellRestClient") RestClient sellRestClient,
			ExternalServicesProperties properties) {
		this(
				flightRestClient,
				sellRestClient,
				properties,
				30000,
				"IMD100,IMD200,IMD300",
				"350.50,420.50,510.50",
				new BigDecimal("12.25"),
				java.time.LocalDate.parse("2026-12-01"),
				7);
	}

	public AirlinesHubClient(
			RestClient flightRestClient,
			RestClient sellRestClient,
			ExternalServicesProperties properties,
			long fallbackMaxAgeMs) {
		this(
				flightRestClient,
				sellRestClient,
				properties,
				fallbackMaxAgeMs,
				"IMD100,IMD200,IMD300",
				"350.50,420.50,510.50",
				new BigDecimal("12.25"),
				java.time.LocalDate.parse("2026-12-01"),
				7);
	}

	@Autowired
	public AirlinesHubClient(
			@Qualifier("flightRestClient") RestClient flightRestClient,
			@Qualifier("sellRestClient") RestClient sellRestClient,
			ExternalServicesProperties properties,
			@Value("${FLIGHT_FALLBACK_MAX_AGE_MS:30000}") long fallbackMaxAgeMs,
			@Value("${CATALOG_FLIGHTS:IMD100,IMD200,IMD300}") String catalogFlights,
			@Value("${CATALOG_BASE_PRICES:350.50,420.50,510.50}") String catalogBasePrices,
			@Value("${CATALOG_PRICE_STEP_PER_DAY:12.25}") BigDecimal catalogPriceStep,
			@Value("${CATALOG_START_DATE:2026-12-01}") java.time.LocalDate catalogStartDate,
			@Value("${CATALOG_DAYS:7}") int catalogDays) {
		this.flightRestClient = flightRestClient;
		this.sellRestClient = sellRestClient;
		this.baseUrl = properties.getAirlineshub().getBaseUrl();
		this.fallbackMaxAgeMs = fallbackMaxAgeMs;
		this.catalogFlights = catalogFlights;
		this.catalogBasePrices = catalogBasePrices;
		this.catalogPriceStep = catalogPriceStep;
		this.catalogStartDate = catalogStartDate;
		this.catalogDays = catalogDays;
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
			if (cached == null) {
				FlightResponse localFallback = createLocalCatalogFallback(flight, day);
				if (localFallback != null) {
					cached = new CachedFlight(localFallback, Instant.now());
					flightCache.put(flight + "|" + day, cached);
				}
			}
			if (cached != null
					&& Duration.between(cached.cachedAt(), Instant.now()).toMillis() <= fallbackMaxAgeMs) {
				throw new FlightFallbackException(cached.response(), exception);
			}
			throw exception;
		}
	}

	private FlightResponse createLocalCatalogFallback(String flight, String day) {
		String[] flights = catalogFlights.split(",");
		String[] basePrices = catalogBasePrices.split(",");
		if (flights.length != basePrices.length) {
			return null;
		}

		java.time.LocalDate requestedDay;
		try {
			requestedDay = java.time.LocalDate.parse(day);
		} catch (RuntimeException exception) {
			return null;
		}

		long dayIndex = java.time.temporal.ChronoUnit.DAYS.between(catalogStartDate, requestedDay);
		if (dayIndex < 0 || dayIndex >= catalogDays) {
			return null;
		}

		for (int index = 0; index < flights.length; index++) {
			if (flights[index].trim().equals(flight)) {
				try {
					BigDecimal basePrice = new BigDecimal(basePrices[index].trim());
					BigDecimal price = basePrice.add(
							catalogPriceStep.multiply(BigDecimal.valueOf(dayIndex)));
					return new FlightResponse(flight, day, price, 20);
				} catch (RuntimeException exception) {
					return null;
				}
			}
		}
		return null;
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
