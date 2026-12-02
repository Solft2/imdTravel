package br.ufrn.imd.imdtravel.controller;

import java.util.Map;

import br.ufrn.imd.imdtravel.resilience.CircuitBreaker;
import br.ufrn.imd.imdtravel.resilience.DependencyCircuitBreakers;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class StatusController {

	private final DependencyCircuitBreakers circuitBreakers;

	public StatusController(DependencyCircuitBreakers circuitBreakers) {
		this.circuitBreakers = circuitBreakers;
	}

	@GetMapping("/status")
	public StatusResponse status() {
		return new StatusResponse(circuitBreakers.snapshots());
	}

	public record StatusResponse(Map<String, CircuitBreaker.Snapshot> circuits) {
	}
}
