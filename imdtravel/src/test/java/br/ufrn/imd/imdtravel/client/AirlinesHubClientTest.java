package br.ufrn.imd.imdtravel.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.math.BigDecimal;
import java.net.URI;

import br.ufrn.imd.imdtravel.config.ExternalServicesProperties;
import br.ufrn.imd.imdtravel.resilience.DependencyCircuitBreakers;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

class AirlinesHubClientTest {

	private static final String BASE_URL = "http://airlineshub:8080";
	private static final String FLIGHT = "IM123";
	private static final String DAY = "2026-11-18";

	@Test
	void getsFlightAndMapsResponse() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		RestClient restClient = builder.build();
		AirlinesHubClient client = new AirlinesHubClient(
				restClient, restClient, properties(), circuitBreakers());

		server.expect(requestTo(BASE_URL + "/flight?flight=" + FLIGHT + "&day=" + DAY))
				.andExpect(method(HttpMethod.GET))
				.andRespond(withSuccess(
						"{\"flight\":\"IM123\",\"day\":\"2026-11-18\",\"priceUSD\":325.50,\"seatsAvailable\":7}",
						MediaType.APPLICATION_JSON));

		AirlinesHubClient.FlightResponse response = client.getFlight(FLIGHT, DAY);

		assertEquals(FLIGHT, response.flight());
		assertEquals(DAY, response.day());
		assertEquals(new BigDecimal("325.50"), response.priceUSD());
		assertEquals(7, response.seatsAvailable());
		server.verify();
	}

	@Test
	void postsSellRequestAndMapsResponse() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		RestClient restClient = builder.build();
		AirlinesHubClient client = new AirlinesHubClient(
				restClient, restClient, properties(), circuitBreakers());

		server.expect(requestTo(BASE_URL + "/sell"))
				.andExpect(method(HttpMethod.POST))
				.andExpect(content().json("{\"flight\":\"IM123\",\"day\":\"2026-11-18\"}"))
				.andRespond(withSuccess(
						"{\"transactionId\":\"txn-456\",\"seatsRemaining\":6}",
						MediaType.APPLICATION_JSON));

		AirlinesHubClient.SellResponse response = client.sellFlight(FLIGHT, DAY);

		assertEquals("txn-456", response.transactionId());
		assertEquals(6, response.seatsRemaining());
		server.verify();
	}

	@Test
	void propagatesConflictWhenNoSeatsAreAvailable() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		RestClient restClient = builder.build();
		AirlinesHubClient client = new AirlinesHubClient(
				restClient, restClient, properties(), circuitBreakers());

		server.expect(requestTo(BASE_URL + "/sell"))
				.andExpect(method(HttpMethod.POST))
				.andRespond(withStatus(HttpStatus.CONFLICT));

		assertThrows(HttpClientErrorException.Conflict.class,
				() -> client.sellFlight(FLIGHT, DAY));
		server.verify();
	}

	@Test
	void usesValidCachedFlightWhenCurrentResponseIsInvalid() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		RestClient restClient = builder.build();
		AirlinesHubClient client = new AirlinesHubClient(
				restClient, restClient, properties(), 30000);

		server.expect(requestTo(BASE_URL + "/flight?flight=" + FLIGHT + "&day=" + DAY))
				.andExpect(method(HttpMethod.GET))
				.andRespond(withSuccess(
						"{\"flight\":\"IM123\",\"day\":\"2026-11-18\",\"priceUSD\":325.50,\"seatsAvailable\":7}",
						MediaType.APPLICATION_JSON));
		server.expect(requestTo(BASE_URL + "/flight?flight=" + FLIGHT + "&day=" + DAY))
				.andExpect(method(HttpMethod.GET))
				.andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

		assertEquals(new BigDecimal("325.50"), client.getFlight(FLIGHT, DAY).priceUSD());
		FlightFallbackException fallback = assertThrows(
				FlightFallbackException.class, () -> client.getFlight(FLIGHT, DAY));
		assertEquals(new BigDecimal("325.50"), fallback.response().priceUSD());
		server.verify();
	}

	@Test
	void doesNotReplaceCachedFlightWithResponseForDifferentPair() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		RestClient restClient = builder.build();
		AirlinesHubClient client = new AirlinesHubClient(
				restClient, restClient, properties(), 30000);

		server.expect(requestTo(BASE_URL + "/flight?flight=" + FLIGHT + "&day=" + DAY))
				.andRespond(withSuccess(
						"{\"flight\":\"IM123\",\"day\":\"2026-11-18\",\"priceUSD\":325.50,\"seatsAvailable\":7}",
						MediaType.APPLICATION_JSON));
		server.expect(requestTo(BASE_URL + "/flight?flight=" + FLIGHT + "&day=" + DAY))
				.andRespond(withSuccess(
						"{\"flight\":\"OTHER\",\"day\":\"2026-11-18\",\"priceUSD\":999.00,\"seatsAvailable\":7}",
						MediaType.APPLICATION_JSON));

		assertEquals(new BigDecimal("325.50"), client.getFlight(FLIGHT, DAY).priceUSD());
		FlightFallbackException fallback = assertThrows(
				FlightFallbackException.class, () -> client.getFlight(FLIGHT, DAY));
		assertEquals(new BigDecimal("325.50"), fallback.response().priceUSD());
		server.verify();
	}

	@Test
	void usesFlightFallbackWhenCircuitBreakerIsOpen() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		RestClient restClient = builder.build();
		DependencyCircuitBreakers circuitBreakers = new DependencyCircuitBreakers(1, 5000, 4);
		AirlinesHubClient client = new AirlinesHubClient(
				restClient, restClient, properties(), circuitBreakers);

		server.expect(requestTo(BASE_URL + "/flight?flight=IMD100&day=2026-12-01"))
				.andRespond(withStatus(HttpStatus.GATEWAY_TIMEOUT));

		FlightFallbackException firstFallback = assertThrows(
				FlightFallbackException.class, () -> client.getFlight("IMD100", "2026-12-01"));
		FlightFallbackException openCircuitFallback = assertThrows(
				FlightFallbackException.class, () -> client.getFlight("IMD100", "2026-12-01"));

		assertEquals(firstFallback.response(), openCircuitFallback.response());
		assertEquals(1, circuitBreakers.airlinesHubFlight().snapshot().totalCalls());
		assertEquals(1, circuitBreakers.airlinesHubFlight().snapshot().rejectedCalls());
		server.verify();
	}

	@Test
	void doesNotUseExpiredCachedFlightFallback() throws InterruptedException {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		RestClient restClient = builder.build();
		AirlinesHubClient client = new AirlinesHubClient(
				restClient, restClient, properties(), 1);

		server.expect(requestTo(BASE_URL + "/flight?flight=" + FLIGHT + "&day=" + DAY))
				.andRespond(withSuccess(
						"{\"flight\":\"IM123\",\"day\":\"2026-11-18\",\"priceUSD\":325.50,\"seatsAvailable\":7}",
						MediaType.APPLICATION_JSON));
		server.expect(requestTo(BASE_URL + "/flight?flight=" + FLIGHT + "&day=" + DAY))
				.andRespond(withStatus(HttpStatus.GATEWAY_TIMEOUT));

		client.getFlight(FLIGHT, DAY);
		Thread.sleep(10);

		assertThrows(
				HttpServerErrorException.GatewayTimeout.class,
				() -> client.getFlight(FLIGHT, DAY));
		server.verify();
	}

	@Test
	void zeroFallbackAgeDisablesLocalFallback() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		RestClient restClient = builder.build();
		AirlinesHubClient client = new AirlinesHubClient(
				restClient, restClient, properties(), 0);

		server.expect(requestTo(BASE_URL + "/flight?flight=IMD100&day=2026-12-01"))
				.andRespond(withStatus(HttpStatus.GATEWAY_TIMEOUT));

		assertThrows(
				HttpServerErrorException.GatewayTimeout.class,
				() -> client.getFlight("IMD100", "2026-12-01"));
		server.verify();
	}

	@Test
	void usesDeterministicLocalFlightFallbackOnColdCache() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		RestClient restClient = builder.build();
		AirlinesHubClient client = new AirlinesHubClient(
				restClient, restClient, properties(), 30000,
				"IMD100,IMD200,IMD300",
				"350.50,420.50,510.50",
				new BigDecimal("12.25"),
				java.time.LocalDate.parse("2026-12-01"),
				7,
				12);

		server.expect(requestTo(BASE_URL + "/flight?flight=IMD100&day=2026-12-01"))
				.andExpect(method(HttpMethod.GET))
				.andRespond(withStatus(HttpStatus.GATEWAY_TIMEOUT));

		FlightFallbackException fallback = assertThrows(
				FlightFallbackException.class,
				() -> client.getFlight("IMD100", "2026-12-01"));

		assertEquals(new BigDecimal("350.50"), fallback.response().priceUSD());
		assertEquals(12, fallback.response().seatsAvailable());
		server.verify();
	}

	private ExternalServicesProperties properties() {
		ExternalServicesProperties properties = new ExternalServicesProperties();
		properties.getAirlineshub().setBaseUrl(URI.create(BASE_URL));
		return properties;
	}

	private DependencyCircuitBreakers circuitBreakers() {
		return new DependencyCircuitBreakers(2, 5000, 4);
	}
}
