package br.ufrn.imd.imdtravel.resilience;

public class CircuitBreakerOpenException extends RuntimeException {

	private final String dependency;
	private final long retryAfterMs;
	private final String reason;

	public CircuitBreakerOpenException(String dependency, long retryAfterMs, String reason) {
		super("Circuit breaker for " + dependency + " rejected the call: " + reason);
		this.dependency = dependency;
		this.retryAfterMs = retryAfterMs;
		this.reason = reason;
	}

	public String dependency() {
		return dependency;
	}

	public long retryAfterMs() {
		return retryAfterMs;
	}

	public String reason() {
		return reason;
	}
}
