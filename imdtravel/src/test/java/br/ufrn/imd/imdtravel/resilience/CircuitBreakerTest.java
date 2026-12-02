package br.ufrn.imd.imdtravel.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

class CircuitBreakerTest {

	@Test
	void opensAfterConsecutiveFailuresAndRecoversWithHalfOpenProbe() {
		AtomicLong now = new AtomicLong();
		CircuitBreaker breaker = new CircuitBreaker(
				"exchange-convert", 2, Duration.ofMillis(100), 2, now::get);

		assertThrows(IllegalStateException.class,
				() -> breaker.execute(() -> {
					throw new IllegalStateException("dependency failed");
				}));
		assertThrows(IllegalStateException.class,
				() -> breaker.execute(() -> {
					throw new IllegalStateException("dependency failed");
				}));

		assertEquals(CircuitBreaker.State.OPEN, breaker.snapshot().state());
		assertEquals(2, breaker.snapshot().totalCalls());
		assertThrows(CircuitBreakerOpenException.class,
				() -> breaker.execute(() -> "must not run"));
		assertEquals(2, breaker.snapshot().totalCalls());
		assertEquals(1, breaker.snapshot().rejectedCalls());

		now.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
		assertEquals("recovered", breaker.execute(() -> "recovered"));
		assertEquals(CircuitBreaker.State.CLOSED, breaker.snapshot().state());
		assertEquals(0, breaker.snapshot().consecutiveFailures());
	}

	@Test
	void allowsOnlyOneHalfOpenProbeAtATime() throws Exception {
		AtomicLong now = new AtomicLong();
		CircuitBreaker breaker = new CircuitBreaker(
				"airlineshub-flight", 1, Duration.ofMillis(100), 2, now::get);
		assertThrows(IllegalStateException.class,
				() -> breaker.execute(() -> {
					throw new IllegalStateException("dependency failed");
				}));
		now.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));

		CountDownLatch probeStarted = new CountDownLatch(1);
		CountDownLatch releaseProbe = new CountDownLatch(1);
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Future<String> probe = executor.submit(() -> breaker.execute(() -> {
				probeStarted.countDown();
				try {
					if (!releaseProbe.await(5, TimeUnit.SECONDS)) {
						throw new IllegalStateException("probe was not released");
					}
				} catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException("probe interrupted", exception);
				}
				return "recovered";
			}));

			assertTrue(probeStarted.await(5, TimeUnit.SECONDS));
			assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.snapshot().state());
			assertThrows(CircuitBreakerOpenException.class,
					() -> breaker.execute(() -> "second probe must not run"));

			releaseProbe.countDown();
			assertEquals("recovered", probe.get(5, TimeUnit.SECONDS));
			assertEquals(CircuitBreaker.State.CLOSED, breaker.snapshot().state());
			assertEquals(1, breaker.snapshot().rejectedCalls());
		} finally {
			releaseProbe.countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void rejectsCallsWhenTheDependencyConcurrencyLimitIsReached() throws Exception {
		CircuitBreaker breaker = new CircuitBreaker(
				"fidelity", 2, Duration.ofSeconds(1), 1);
		CountDownLatch callStarted = new CountDownLatch(1);
		CountDownLatch releaseCall = new CountDownLatch(1);
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Future<String> call = executor.submit(() -> breaker.execute(() -> {
				callStarted.countDown();
				try {
					if (!releaseCall.await(5, TimeUnit.SECONDS)) {
						throw new IllegalStateException("call was not released");
					}
				} catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException("call interrupted", exception);
				}
				return "ok";
			}));

			assertTrue(callStarted.await(5, TimeUnit.SECONDS));
			CircuitBreakerOpenException rejected = assertThrows(
					CircuitBreakerOpenException.class,
					() -> breaker.execute(() -> "must not run"));
			assertEquals("concurrency-limit", rejected.reason());
			assertEquals(1, breaker.snapshot().inFlightCalls());

			releaseCall.countDown();
			assertEquals("ok", call.get(5, TimeUnit.SECONDS));
			assertEquals(0, breaker.snapshot().inFlightCalls());
		} finally {
			releaseCall.countDown();
			executor.shutdownNow();
		}
	}
}
