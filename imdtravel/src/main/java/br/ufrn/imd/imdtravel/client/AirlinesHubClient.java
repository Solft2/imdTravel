package br.ufrn.imd.imdtravel.client;

import java.math.BigDecimal;
import java.net.URI;

import br.ufrn.imd.imdtravel.config.ExternalServicesProperties;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class AirlinesHubClient {

	private final RestClient flightRestClient;
	private final RestClient sellRestClient;

	private final URI baseUrl;

	public AirlinesHubClient(
			@Qualifier("flightRestClient") RestClient flightRestClient,
			@Qualifier("sellRestClient") RestClient sellRestClient,
			ExternalServicesProperties properties) {
		this.flightRestClient = flightRestClient;
		this.sellRestClient = sellRestClient;
		this.baseUrl = properties.getAirlineshub().getBaseUrl();
	}

	public FlightResponse getFlight(String flight, String day) {
		URI uri = UriComponentsBuilder.fromUri(baseUrl)
				.pathSegment("flight")
				.queryParam("flight", flight)
				.queryParam("day", day)
				.build()
				.encode()
				.toUri();

		return flightRestClient.get()
				.uri(uri)
				.retrieve()
				.body(FlightResponse.class);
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

	public record SellRequest(String flight, String day) {
	}

	public record SellResponse(String transactionId, int seatsRemaining) {
	}
}
