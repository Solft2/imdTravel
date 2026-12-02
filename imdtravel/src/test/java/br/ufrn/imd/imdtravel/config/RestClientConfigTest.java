package br.ufrn.imd.imdtravel.config;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import br.ufrn.imd.imdtravel.context.CorrelationIdContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

class RestClientConfigTest {

	private static final String REQUEST_URI = "https://example.test/itinerary";
	private static final String CORRELATION_ID_HEADER = "X-Correlation-Id";

	@AfterEach
	void clearCorrelationId() {
		CorrelationIdContext.clear();
	}

	@Test
	void propagatesCorrelationIdFromContext() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		RestClient client = new RestClientConfig().buildRestClient(builder);
		String correlationId = "request-123";
		CorrelationIdContext.setCorrelationId(correlationId);

		server.expect(requestTo(REQUEST_URI))
				.andExpect(header(CORRELATION_ID_HEADER, correlationId))
				.andRespond(withSuccess());

		client.get().uri(REQUEST_URI).retrieve().toBodilessEntity();

		server.verify();
	}

	@Test
	void doesNotAddCorrelationIdWhenContextIsEmpty() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		RestClient client = new RestClientConfig().buildRestClient(builder);

		server.expect(requestTo(REQUEST_URI))
				.andExpect(headerDoesNotExist(CORRELATION_ID_HEADER))
				.andRespond(withSuccess());

		client.get().uri(REQUEST_URI).retrieve().toBodilessEntity();

		server.verify();
	}

	@Test
	void stopsWaitingWhenReadTimeoutExpires() throws IOException {
		HttpServer delayedServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		delayedServer.createContext("/", exchange -> {
			try {
				Thread.sleep(600);
				exchange.sendResponseHeaders(200, -1);
			} catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
			} catch (IOException ignored) {
				// The client closes the connection when its read timeout expires.
			} finally {
				exchange.close();
			}
		});
		delayedServer.start();

		try {
			RestClient client = new RestClientConfig().buildRestClient(
					Duration.ofMillis(100),
					Duration.ofMillis(100));
			long startedAt = System.nanoTime();

			assertThrows(ResourceAccessException.class,
					() -> client.get()
							.uri("http://127.0.0.1:" + delayedServer.getAddress().getPort() + "/")
							.retrieve()
							.toBodilessEntity());

			long elapsedMs = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
			assertTrue(elapsedMs < 1500, "HTTP read timeout should abort the delayed request");
		} finally {
			delayedServer.stop(0);
		}
	}

	@Test
	void acceptsTimeoutsWithinTheFourSecondExternalBudget() {
		RestClientConfig config = configWithTimeouts(100, 900, 500, 1200, 300);

		config.validateExternalWaitBudget();
	}

	@Test
	void rejectsTimeoutsThatExceedTheFourSecondExternalBudget() {
		RestClientConfig config = configWithTimeouts(100, 1200, 1200, 1200, 1000);

		assertThrows(IllegalArgumentException.class, config::validateExternalWaitBudget);
	}

	private RestClientConfig configWithTimeouts(
			long connect,
			long flight,
			long exchange,
			long sell,
			long fidelity) {
		RestClientConfig config = new RestClientConfig();
		ReflectionTestUtils.setField(config, "connectTimeoutMs", connect);
		ReflectionTestUtils.setField(config, "flightReadTimeoutMs", flight);
		ReflectionTestUtils.setField(config, "exchangeReadTimeoutMs", exchange);
		ReflectionTestUtils.setField(config, "sellReadTimeoutMs", sell);
		ReflectionTestUtils.setField(config, "fidelityReadTimeoutMs", fidelity);
		return config;
	}
}
