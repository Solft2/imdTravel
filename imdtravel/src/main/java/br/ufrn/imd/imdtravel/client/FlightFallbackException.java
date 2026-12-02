package br.ufrn.imd.imdtravel.client;

public class FlightFallbackException extends RuntimeException {

	private final AirlinesHubClient.FlightResponse response;

	public FlightFallbackException(AirlinesHubClient.FlightResponse response, Throwable cause) {
		super("Usando dados em cache do catálogo de voos.", cause);
		this.response = response;
	}

	public AirlinesHubClient.FlightResponse response() {
		return response;
	}
}
