package br.ufrn.imd.imdtravel.resilience;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.HttpClientErrorException;

public final class CircuitBreaker {

	private static final Logger logger = LoggerFactory.getLogger(CircuitBreaker.class);

	private final String name;
	private final int failureThreshold;
	private final long openDurationNanos;
	private final int maxConcurrentCalls;
	private final LongSupplier nanoTime;

	private State state = State.CLOSED;
	private int consecutiveFailures;
	private int inFlightCalls;
	private boolean halfOpenProbeInFlight;
	private long openedAtNanos;
	private long totalCalls;
	private long rejectedCalls;

	public CircuitBreaker(
			String name,
			int failureThreshold,
			Duration openDuration,
			int maxConcurrentCalls) {
		this(name, failureThreshold, openDuration, maxConcurrentCalls, System::nanoTime);
	}

	CircuitBreaker(
			String name,
			int failureThreshold,
			Duration openDuration,
			int maxConcurrentCalls,
			LongSupplier nanoTime) {
		if (name == null || name.isBlank()) {
			throw new IllegalArgumentException("Circuit breaker name must not be blank.");
		}
		if (failureThreshold < 1) {
			throw new IllegalArgumentException("Failure threshold must be positive.");
		}
		if (openDuration == null || openDuration.isZero() || openDuration.isNegative()) {
			throw new IllegalArgumentException("Open duration must be positive.");
		}
		if (maxConcurrentCalls < 1) {
			throw new IllegalArgumentException("Maximum concurrent calls must be positive.");
		}

		this.name = name;
		this.failureThreshold = failureThreshold;
		this.openDurationNanos = openDuration.toNanos();
		this.maxConcurrentCalls = maxConcurrentCalls;
		this.nanoTime = Objects.requireNonNull(nanoTime, "Clock must not be null.");
	}

	public <T> T execute(Supplier<T> operation) {
		return execute(operation, ignored -> false);
	}

	public <T> T execute(Supplier<T> operation, Predicate<T> failedResult) {
		Objects.requireNonNull(operation, "Operation must not be null.");
		Objects.requireNonNull(failedResult, "Failure predicate must not be null.");

		Permit permit = acquirePermit();
		try {
			T result = operation.get();
			if (failedResult.test(result)) {
				recordFailure(permit);
			} else {
				recordSuccess(permit);
			}
			return result;
		} catch (HttpClientErrorException exception) {
			if (exception.getStatusCode().value() == 429) {
				recordFailure(permit);
			} else {
				recordSuccess(permit);
			}
			throw exception;
		} catch (RuntimeException exception) {
			recordFailure(permit);
			throw exception;
		} finally {
			releasePermit(permit);
		}
	}

	public synchronized Snapshot snapshot() {
		long retryAfterMs = state == State.OPEN
				? Math.max(0, openDurationNanos - (nanoTime.getAsLong() - openedAtNanos))
						/ 1_000_000
				: 0;
		return new Snapshot(
				name,
				state,
				consecutiveFailures,
				inFlightCalls,
				totalCalls,
				rejectedCalls,
				retryAfterMs);
	}

	private synchronized Permit acquirePermit() {
		long now = nanoTime.getAsLong();
		if (state == State.OPEN) {
			long elapsed = now - openedAtNanos;
			if (elapsed < openDurationNanos) {
				rejectedCalls++;
				throw new CircuitBreakerOpenException(
						name,
						Math.max(0, openDurationNanos - elapsed) / 1_000_000,
						"circuit-open");
			}
			state = State.HALF_OPEN;
		}

		if (state == State.HALF_OPEN) {
			if (halfOpenProbeInFlight || inFlightCalls > 0) {
				rejectedCalls++;
				throw new CircuitBreakerOpenException(
						name, 0, "half-open-probe-in-progress");
			}
			halfOpenProbeInFlight = true;
		} else if (inFlightCalls >= maxConcurrentCalls) {
			rejectedCalls++;
			throw new CircuitBreakerOpenException(name, 0, "concurrency-limit");
		}

		inFlightCalls++;
		totalCalls++;
		return new Permit(state == State.HALF_OPEN);
	}

	private synchronized void recordSuccess(Permit permit) {
		if (permit.halfOpenProbe() && state == State.HALF_OPEN) {
			state = State.CLOSED;
			consecutiveFailures = 0;
			halfOpenProbeInFlight = false;
			logger.info("Circuit breaker {} closed after a successful recovery probe.", name);
		} else if (!permit.halfOpenProbe() && state == State.CLOSED) {
			consecutiveFailures = 0;
		}
	}

	private synchronized void recordFailure(Permit permit) {
		if (permit.halfOpenProbe() && state == State.HALF_OPEN) {
			open();
		} else if (!permit.halfOpenProbe() && state == State.CLOSED) {
			consecutiveFailures++;
			if (consecutiveFailures >= failureThreshold) {
				open();
			}
		}
	}

	private synchronized void releasePermit(Permit permit) {
		inFlightCalls--;
		if (permit.halfOpenProbe()) {
			halfOpenProbeInFlight = false;
		}
	}

	private void open() {
		state = State.OPEN;
		openedAtNanos = nanoTime.getAsLong();
		halfOpenProbeInFlight = false;
		logger.warn(
				"Circuit breaker {} opened after {} consecutive failures.",
				name,
				consecutiveFailures);
	}

	private record Permit(boolean halfOpenProbe) {
	}

	public enum State {
		CLOSED,
		OPEN,
		HALF_OPEN
	}

	public record Snapshot(
			String name,
			State state,
			int consecutiveFailures,
			int inFlightCalls,
			long totalCalls,
			long rejectedCalls,
			long retryAfterMs) {
	}
}
