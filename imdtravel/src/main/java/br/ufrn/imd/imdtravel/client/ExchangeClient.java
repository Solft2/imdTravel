
package br.ufrn.imd.imdtravel.client;

import java.math.BigDecimal;
import java.net.URI;
import java.time.OffsetDateTime;

import br.ufrn.imd.imdtravel.config.ExternalServicesProperties;
import br.ufrn.imd.imdtravel.resilience.CircuitBreaker;
import br.ufrn.imd.imdtravel.resilience.DependencyCircuitBreakers;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class ExchangeClient {

    private static final BigDecimal MIN_RATE = new BigDecimal("5.00");
    private static final BigDecimal MAX_RATE = new BigDecimal("6.00");

    private final RestClient restClient;
    private final CircuitBreaker circuitBreaker;

    private final URI baseUrl;

    public ExchangeClient(
            @Qualifier("exchangeRestClient") RestClient restClient,
            ExternalServicesProperties properties,
            DependencyCircuitBreakers circuitBreakers) {
        this.restClient = restClient;
        this.circuitBreaker = circuitBreakers.exchange();
        this.baseUrl = properties.getExchange().getBaseUrl();
    }

    public ConversionResponse getConversion() {
        return circuitBreaker.execute(() -> {
            URI uri = UriComponentsBuilder.fromUri(baseUrl)
                    .pathSegment("convert")
                    .build()
                    .toUri();

            ConversionResponse response = restClient.get()
                    .uri(uri)
                    .retrieve()
                    .body(ConversionResponse.class);

            if (response == null || response.rate() == null) {
                throw new IllegalStateException("Exchange retornou uma cotação inválida.");
            }

            if (response.rate().compareTo(MIN_RATE) < 0
                    || response.rate().compareTo(MAX_RATE) > 0) {
                throw new IllegalStateException(
                        "Cotação inválida recebida do Exchange: " + response.rate());
            }

            return response;
        });
    }

    public record ConversionResponse(BigDecimal rate, OffsetDateTime asOf) {
    }
}
