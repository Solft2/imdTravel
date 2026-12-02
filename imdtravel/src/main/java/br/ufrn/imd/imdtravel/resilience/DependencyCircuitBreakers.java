package br.ufrn.imd.imdtravel.resilience;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class DependencyCircuitBreakers {

	private final CircuitBreaker airlinesHubFlight;
	private final CircuitBreaker airlinesHubSell;
	private final CircuitBreaker exchange;
	private final CircuitBreaker fidelity;

	public DependencyCircuitBreakers(
			@Value("${CIRCUIT_BREAKER_FAILURE_THRESHOLD:2}") int failureThreshold,
			@Value("${CIRCUIT_BREAKER_OPEN_DURATION_MS:5000}") long openDurationMs,
			@Value("${CIRCUIT_BREAKER_MAX_CONCURRENT_CALLS:4}") int maxConcurrentCalls) {
		Duration openDuration = Duration.ofMillis(openDurationMs);
		this.airlinesHubFlight = new CircuitBreaker(
				"airlineshub-flight", failureThreshold, openDuration, maxConcurrentCalls);
		this.airlinesHubSell = new CircuitBreaker(
				"airlineshub-sell", failureThreshold, openDuration, maxConcurrentCalls);
		this.exchange = new CircuitBreaker(
				"exchange-convert", failureThreshold, openDuration, maxConcurrentCalls);
		this.fidelity = new CircuitBreaker(
				"fidelity", failureThreshold, openDuration, maxConcurrentCalls);
	}

	public CircuitBreaker airlinesHubFlight() {
		return airlinesHubFlight;
	}

	public CircuitBreaker airlinesHubSell() {
		return airlinesHubSell;
	}

	public CircuitBreaker exchange() {
		return exchange;
	}

	public CircuitBreaker fidelity() {
		return fidelity;
	}

	public Map<String, CircuitBreaker.Snapshot> snapshots() {
		Map<String, CircuitBreaker.Snapshot> snapshots = new LinkedHashMap<>();
		addSnapshot(snapshots, airlinesHubFlight);
		addSnapshot(snapshots, airlinesHubSell);
		addSnapshot(snapshots, exchange);
		addSnapshot(snapshots, fidelity);
		return Map.copyOf(snapshots);
	}

	private void addSnapshot(
			Map<String, CircuitBreaker.Snapshot> snapshots,
			CircuitBreaker circuitBreaker) {
		CircuitBreaker.Snapshot snapshot = circuitBreaker.snapshot();
		snapshots.put(snapshot.name(), snapshot);
	}
}
