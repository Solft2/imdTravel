package br.ufrn.imd.imdtravel.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Set;

import br.ufrn.imd.imdtravel.resilience.CircuitBreaker;
import br.ufrn.imd.imdtravel.resilience.CircuitBreakerOpenException;
import br.ufrn.imd.imdtravel.resilience.DependencyCircuitBreakers;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class P7StatusControllerTest {

	@Test
	void statusReportsAllDependencyCircuitBreakers() {
		StatusController controller = new StatusController(
				new DependencyCircuitBreakers(2, 5000, 4));

		StatusController.StatusResponse response = controller.status();

		assertEquals(Set.of(
				"airlineshub-flight",
				"airlineshub-sell",
				"exchange-convert",
				"fidelity"), response.circuits().keySet());
		assertEquals(
				CircuitBreaker.State.CLOSED,
				response.circuits().get("airlineshub-flight").state());
	}

	@Test
	void openCircuitMapsToServiceUnavailable() {
		ApiExceptionHandler handler = new ApiExceptionHandler();

		var response = handler.dependencyUnavailable(
				new CircuitBreakerOpenException("airlineshub-flight", 2500, "circuit-open"));

		assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
		assertEquals(new ApiExceptionHandler.ApiError("dependency-unavailable"), response.getBody());
	}
}
