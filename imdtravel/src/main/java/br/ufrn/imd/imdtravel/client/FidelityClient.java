package br.ufrn.imd.imdtravel.client;

import java.net.URI;
import java.util.List;

import br.ufrn.imd.imdtravel.config.ExternalServicesProperties;
import br.ufrn.imd.imdtravel.resilience.CircuitBreaker;
import br.ufrn.imd.imdtravel.resilience.DependencyCircuitBreakers;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class FidelityClient {

	private final RestClient restClient;
	private final CircuitBreaker circuitBreaker;
	private final URI baseUrl;

	public FidelityClient(
			@Qualifier("fidelityRestClient") RestClient restClient,
			ExternalServicesProperties properties,
			DependencyCircuitBreakers circuitBreakers) {
		this.restClient = restClient;
		this.circuitBreaker = circuitBreakers.fidelity();
		this.baseUrl = properties.getFidelity().getBaseUrl();
	}

	public BonusResponse creditBonus(String user, int bonus) {
		return circuitBreaker.execute(() -> {
			URI uri = UriComponentsBuilder.fromUri(baseUrl)
					.pathSegment("bonus")
					.build()
					.toUri();

			return restClient.post()
					.uri(uri)
					.contentType(MediaType.APPLICATION_JSON)
					.body(new BonusRequest(user, bonus))
					.retrieve()
					.body(BonusResponse.class);
		});
	}

	public PointsResponse getPoints(String user) {
		return circuitBreaker.execute(() -> {
			URI uri = UriComponentsBuilder.fromUri(baseUrl)
					.pathSegment("points")
					.queryParam("user", user)
					.build()
					.encode()
					.toUri();

			return restClient.get()
					.uri(uri)
					.retrieve()
					.body(PointsResponse.class);
		});
	}

	public record BonusRequest(String user, int bonus) {
	}

	public record BonusResponse(String user, int totalPoints) {
	}

	public record PointsResponse(String user, int totalPoints, List<PointsEntry> entries) {
	}

	public record PointsEntry(String cid) {
	}
}
