
package br.ufrn.imd.imdtravel.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void invalidExchangeResponseReturnsBadGateway() {
        var response = handler.invalidExchangeResponse(
                new IllegalStateException("Cotação inválida")
        );

        assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
        assertEquals(
                "invalid-exchange-response",
                response.getBody().error()
        );
    }
}
