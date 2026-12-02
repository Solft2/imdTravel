package br.ufrn.imd.imdtravel.client;

public class ExchangeFallbackException extends RuntimeException {

	private final ExchangeClient.ConversionResponse response;

	public ExchangeFallbackException(ExchangeClient.ConversionResponse response, Throwable cause) {
		super("Usando cotação em cache do Exchange.", cause);
		this.response = response;
	}

	public ExchangeClient.ConversionResponse response() {
		return response;
	}
}
