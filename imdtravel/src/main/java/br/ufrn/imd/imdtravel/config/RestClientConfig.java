package br.ufrn.imd.imdtravel.config;

import br.ufrn.imd.imdtravel.context.CorrelationIdContext;
import java.time.Duration;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

@Configuration
public class RestClientConfig {

	private static final String CORRELATION_ID_HEADER = "X-Correlation-Id";
	private static final long MAX_EXTERNAL_WAIT_BUDGET_MS = 4000;

	@Value("${HTTP_CONNECT_TIMEOUT_MS:100}")
	private long connectTimeoutMs;

	@Value("${FLIGHT_READ_TIMEOUT_MS:900}")
	private long flightReadTimeoutMs;

	@Value("${EXCHANGE_READ_TIMEOUT_MS:500}")
	private long exchangeReadTimeoutMs;

	@Value("${SELL_READ_TIMEOUT_MS:1200}")
	private long sellReadTimeoutMs;

	@Value("${FIDELITY_READ_TIMEOUT_MS:300}")
	private long fidelityReadTimeoutMs;

	@PostConstruct
	void validateExternalWaitBudget() {
		long[] timeouts = {
				connectTimeoutMs,
				flightReadTimeoutMs,
				exchangeReadTimeoutMs,
				sellReadTimeoutMs,
				fidelityReadTimeoutMs
		};
		for (long timeout : timeouts) {
			if (timeout <= 0 || timeout > MAX_EXTERNAL_WAIT_BUDGET_MS) {
				throw new IllegalArgumentException(
						"HTTP timeouts must be positive and no greater than "
								+ MAX_EXTERNAL_WAIT_BUDGET_MS + " ms.");
			}
		}

		long totalWaitMs = 4 * connectTimeoutMs
				+ flightReadTimeoutMs
				+ exchangeReadTimeoutMs
				+ sellReadTimeoutMs
				+ fidelityReadTimeoutMs;
		if (totalWaitMs > MAX_EXTERNAL_WAIT_BUDGET_MS) {
			throw new IllegalArgumentException(
					"Combined HTTP timeout budget must not exceed "
							+ MAX_EXTERNAL_WAIT_BUDGET_MS + " ms.");
		}
	}

	@Bean
	public RestClient flightRestClient() {
		return buildRestClient(Duration.ofMillis(connectTimeoutMs), Duration.ofMillis(flightReadTimeoutMs));
	}

	@Bean
	public RestClient sellRestClient() {
		return buildRestClient(Duration.ofMillis(connectTimeoutMs), Duration.ofMillis(sellReadTimeoutMs));
	}

	@Bean
	public RestClient exchangeRestClient() {
		return buildRestClient(Duration.ofMillis(connectTimeoutMs), Duration.ofMillis(exchangeReadTimeoutMs));
	}

	@Bean
	public RestClient fidelityRestClient() {
		return buildRestClient(Duration.ofMillis(connectTimeoutMs), Duration.ofMillis(fidelityReadTimeoutMs));
	}

	RestClient buildRestClient(Duration connectTimeout, Duration readTimeout) {
		SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
		requestFactory.setConnectTimeout(connectTimeout);
		requestFactory.setReadTimeout(readTimeout);
		return buildRestClient(RestClient.builder().requestFactory(requestFactory));
	}

	RestClient buildRestClient(RestClient.Builder builder) {
		ClientHttpRequestInterceptor correlationIdInterceptor = (request, body, execution) -> {
			String correlationId = CorrelationIdContext.getCorrelationId();
			if (StringUtils.hasText(correlationId)) {
				request.getHeaders().set(CORRELATION_ID_HEADER, correlationId);
			}
			return execution.execute(request, body);
		};

		return builder
				.requestInterceptor(correlationIdInterceptor)
				.build();
	}
}
