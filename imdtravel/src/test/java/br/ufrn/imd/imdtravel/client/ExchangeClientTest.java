
package br.ufrn.imd.imdtravel.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.OffsetDateTime;

import br.ufrn.imd.imdtravel.config.ExternalServicesProperties;
import br.ufrn.imd.imdtravel.resilience.DependencyCircuitBreakers;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class ExchangeClientTest {

    private static final String BASE_URL = "http://exchange:8080";
    private static final OffsetDateTime AS_OF =
            OffsetDateTime.now().minusSeconds(1);

    @Test
    void getsConversionAndMapsResponse() {
        ExchangeClient client = createClient(conversionJson("5.25", AS_OF));

        ExchangeClient.ConversionResponse response = client.getConversion();

        assertEquals(new BigDecimal("5.25"), response.rate());
        assertEquals(AS_OF.toInstant(), response.asOf().toInstant());
    }

    @Test
    void acceptsMinimumRate() {
        ExchangeClient client = createClient(conversionJson("5.00", AS_OF));

        ExchangeClient.ConversionResponse response = client.getConversion();

        assertEquals(new BigDecimal("5.00"), response.rate());
    }

    @Test
    void acceptsMaximumRate() {
        ExchangeClient client = createClient(conversionJson("6.00", AS_OF));

        ExchangeClient.ConversionResponse response = client.getConversion();

        assertEquals(new BigDecimal("6.00"), response.rate());
    }

    @Test
    void rejectsRateBelowMinimum() {
        ExchangeClient client = createClient(conversionJson("4.90", AS_OF));

        ExchangeFallbackException fallback = assertThrows(
                ExchangeFallbackException.class, client::getConversion);
        assertEquals(new BigDecimal("5.50"), fallback.response().rate());
    }

    @Test
    void rejectsRateAboveMaximum() {
        ExchangeClient client = createClient(conversionJson("6.20", AS_OF));

        ExchangeFallbackException fallback = assertThrows(
                ExchangeFallbackException.class, client::getConversion);
        assertEquals(new BigDecimal("5.50"), fallback.response().rate());
    }

    @Test
    void usesValidCachedRateWhenCurrentResponseIsInvalid() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo(BASE_URL + "/convert"))
                .andRespond(withSuccess(conversionJson("5.25", AS_OF), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/convert"))
                .andRespond(withSuccess(
                        conversionJson("0", OffsetDateTime.now()),
                        MediaType.APPLICATION_JSON));

        ExchangeClient client = new ExchangeClient(builder.build(), properties(), 30000);

        assertEquals(new BigDecimal("5.25"), client.getConversion().rate());
        ExchangeFallbackException fallback = assertThrows(
                ExchangeFallbackException.class, client::getConversion);
        assertEquals(new BigDecimal("5.25"), fallback.response().rate());
        server.verify();
    }

    @Test
    void doesNotUseRateWhoseSourceTimestampIsOlderThanMaxAge() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        OffsetDateTime staleAsOf = OffsetDateTime.now().minus(Duration.ofSeconds(1));

        server.expect(requestTo(BASE_URL + "/convert"))
                .andRespond(withSuccess(conversionJson("5.25", staleAsOf), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/convert"))
                .andRespond(withSuccess(
                        conversionJson("0", OffsetDateTime.now()),
                        MediaType.APPLICATION_JSON));

        ExchangeClient client = new ExchangeClient(builder.build(), properties(), 10);

        client.getConversion();

        assertThrows(IllegalStateException.class, client::getConversion);
        server.verify();
    }

    @Test
    void usesRateFallbackWhenCircuitBreakerIsOpen() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        DependencyCircuitBreakers circuitBreakers = new DependencyCircuitBreakers(1, 5000, 4);
        server.expect(requestTo(BASE_URL + "/convert"))
                .andRespond(withSuccess(
                        conversionJson("0", OffsetDateTime.now()),
                        MediaType.APPLICATION_JSON));

        ExchangeClient client = new ExchangeClient(
                builder.build(), properties(), circuitBreakers);

        ExchangeFallbackException firstFallback = assertThrows(
                ExchangeFallbackException.class, client::getConversion);
        ExchangeFallbackException openCircuitFallback = assertThrows(
                ExchangeFallbackException.class, client::getConversion);

        assertEquals(firstFallback.response(), openCircuitFallback.response());
        assertEquals(1, circuitBreakers.exchange().snapshot().totalCalls());
        assertEquals(1, circuitBreakers.exchange().snapshot().rejectedCalls());
        server.verify();
    }

    @Test
    void usesFallbackWhenConversionHasNoSourceTimestamp() {
        ExchangeClient client = createClient("{\"rate\":5.25}");

        ExchangeFallbackException fallback = assertThrows(
                ExchangeFallbackException.class, client::getConversion);
        assertEquals(new BigDecimal("5.50"), fallback.response().rate());
    }

    @Test
    void zeroFallbackAgeDisablesColdFallback() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(BASE_URL + "/convert"))
                .andRespond(withSuccess(
                        conversionJson("0", OffsetDateTime.now()),
                        MediaType.APPLICATION_JSON));

        ExchangeClient client = new ExchangeClient(
                builder.build(), properties(), 0, new BigDecimal("5.50"));

        assertThrows(IllegalStateException.class, client::getConversion);
        server.verify();
    }

    @Test
    void usesConfiguredColdFallbackRate() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo(BASE_URL + "/convert"))
                .andRespond(withSuccess(
                        "{\"rate\":0,\"asOf\":\"2026-11-18T15:31:00-03:00\"}",
                        MediaType.APPLICATION_JSON));

        ExchangeClient client = new ExchangeClient(
                builder.build(), properties(), 30000, new BigDecimal("5.50"));

        ExchangeFallbackException fallback = assertThrows(
                ExchangeFallbackException.class, client::getConversion);

        assertEquals(new BigDecimal("5.50"), fallback.response().rate());
        server.verify();
    }

    private ExchangeClient createClient(String responseBody) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo(BASE_URL + "/convert"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(responseBody, MediaType.APPLICATION_JSON));

        return new ExchangeClient(builder.build(), properties(), new DependencyCircuitBreakers(2, 5000, 4));
    }

    private ExternalServicesProperties properties() {
        ExternalServicesProperties properties = new ExternalServicesProperties();
        properties.getExchange().setBaseUrl(URI.create(BASE_URL));
        return properties;
    }

    private static String conversionJson(String rate, OffsetDateTime asOf) {
        return "{\"rate\":" + rate + ",\"asOf\":\"" + asOf + "\"}";
    }
}
