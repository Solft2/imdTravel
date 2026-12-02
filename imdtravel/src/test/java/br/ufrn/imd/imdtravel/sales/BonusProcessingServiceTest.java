package br.ufrn.imd.imdtravel.sales;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import br.ufrn.imd.imdtravel.client.FidelityClient;
import br.ufrn.imd.imdtravel.context.CorrelationIdContext;
import br.ufrn.imd.imdtravel.resilience.CircuitBreakerOpenException;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.client.ResourceAccessException;

@SpringBootTest
class BonusProcessingServiceTest {

	@TempDir
	private Path tempDirectory;

	@Autowired
	private JsonMapper jsonMapper;

	private FidelityClient fidelityClient;
	private PendingBonusRepository pendingBonusRepository;
	private BonusProcessingService service;

	@BeforeEach
	void setUp() throws IOException {
		CorrelationIdContext.clear();
		fidelityClient = mock(FidelityClient.class);
		pendingBonusRepository = newRepository();
		service = new BonusProcessingService(fidelityClient, pendingBonusRepository);
	}

	@Test
	void marksBonusCompletedAfterConfirmedCredit() throws IOException {
		PendingBonus bonus = registerPendingBonus("bonus-1");
		when(fidelityClient.creditBonus("ana", 350))
				.thenReturn(new FidelityClient.BonusResponse("ana", 350));

		PendingBonus result = service.processBonus(bonus.id());

		assertEquals(PendingBonus.State.COMPLETED, result.state());
		assertEquals(1, result.attempts());
		assertNotNull(result.lastAttemptAt());
		assertEquals(result, newRepository().findById(bonus.id()).orElseThrow());
		verify(fidelityClient).creditBonus("ana", 350);
	}

	@Test
	void marksBonusForReconciliationWhenFidelityDoesNotConfirmTheCredit() throws IOException {
		PendingBonus bonus = registerPendingBonus("bonus-1");
		when(fidelityClient.creditBonus("ana", 350)).thenReturn(null);

		PendingBonus result = service.processBonus(bonus.id());

		assertEquals(PendingBonus.State.RECONCILING, result.state());
		assertEquals(1, result.attempts());
		assertEquals(result, newRepository().findById(bonus.id()).orElseThrow());
	}

	@Test
	void keepsBonusPendingForConnectExceptionRegardlessOfMessage() throws IOException {
		PendingBonus bonus = registerPendingBonus("bonus-1");
		doThrow(new ResourceAccessException(
				"Could not connect to Fidelity",
				new ConnectException("Could not connect")))
				.when(fidelityClient).creditBonus("ana", 350);

		PendingBonus result = service.processBonus(bonus.id());

		assertEquals(PendingBonus.State.PENDING, result.state());
		assertEquals(1, result.attempts());
		assertNotNull(result.lastAttemptAt());
		assertEquals(result, newRepository().findById(bonus.id()).orElseThrow());
	}

	@Test
	void keepsBonusPendingForSocketLevelConnectionRefusal() throws IOException {
		PendingBonus bonus = registerPendingBonus("bonus-1");
		doThrow(new ResourceAccessException(
				"Could not connect to Fidelity",
				new SocketException("Connection refused")))
				.when(fidelityClient).creditBonus("ana", 350);

		PendingBonus result = service.processBonus(bonus.id());

		assertEquals(PendingBonus.State.PENDING, result.state());
		assertEquals(1, result.attempts());
		assertEquals(result, newRepository().findById(bonus.id()).orElseThrow());
	}

	@Test
	void keepsBonusPendingWhenFidelityRouteIsUnavailable() throws IOException {
		PendingBonus bonus = registerPendingBonus("bonus-1");
		doThrow(new ResourceAccessException(
				"Fidelity route is unavailable",
				new NoRouteToHostException("No route to host")))
				.when(fidelityClient).creditBonus("ana", 350);

		PendingBonus result = service.processBonus(bonus.id());

		assertEquals(PendingBonus.State.PENDING, result.state());
		assertEquals(1, result.attempts());
		assertEquals(result, newRepository().findById(bonus.id()).orElseThrow());
	}

	@Test
	void keepsBonusPendingWhenFidelityCircuitIsOpen() throws IOException {
		PendingBonus bonus = registerPendingBonusWithSale("bonus-1", "cid-1");
		doThrow(new CircuitBreakerOpenException("fidelity", 3000, "circuit-open"))
				.when(fidelityClient).creditBonus("ana", 350);

		PendingBonus result = service.processBonus(bonus.id());

		assertEquals(PendingBonus.State.PENDING, result.state());
		assertEquals(1, result.attempts());
		verify(fidelityClient).creditBonus("ana", 350);
		verify(fidelityClient, never()).getPoints("ana");
	}

	@Test
	void keepsBonusPendingWhenFidelityHostCannotBeResolved() throws IOException {
		PendingBonus bonus = registerPendingBonus("bonus-1");
		doThrow(new ResourceAccessException(
				"Fidelity host could not be resolved",
				new UnknownHostException("fidelity")))
				.when(fidelityClient).creditBonus("ana", 350);

		PendingBonus result = service.processBonus(bonus.id());

		assertEquals(PendingBonus.State.PENDING, result.state());
		assertEquals(1, result.attempts());
		assertEquals(result, newRepository().findById(bonus.id()).orElseThrow());
	}

	@Test
	void marksBonusForReconciliationWhenDeliveryOutcomeIsAmbiguous() throws IOException {
		PendingBonus bonus = registerPendingBonusWithSale("bonus-1", "cid-1");
		doThrow(new ResourceAccessException(
				"Fidelity read timed out",
				new SocketTimeoutException("Read timed out")))
				.when(fidelityClient).creditBonus("ana", 350);

		PendingBonus result = service.processBonus(bonus.id());

		assertEquals(PendingBonus.State.RECONCILING, result.state());
		assertEquals(1, result.attempts());
		assertNotNull(result.lastAttemptAt());
		assertEquals(result, newRepository().findById(bonus.id()).orElseThrow());
	}

	@Test
	void completesAmbiguousDeliveryWithoutResendingWhenLedgerContainsCorrelationId() throws IOException {
		PendingBonus bonus = registerPendingBonusWithSale("bonus-1", "cid-1");
		doThrow(new ResourceAccessException(
				"Fidelity closed the connection",
				new SocketException("Unexpected end of file from server")))
				.when(fidelityClient).creditBonus("ana", 350);
		when(fidelityClient.getPoints("ana"))
				.thenReturn(new FidelityClient.PointsResponse(
						"ana", 350, List.of(new FidelityClient.PointsEntry("cid-1"))));

		PendingBonus initialResult = service.processBonus(bonus.id());
		assertEquals(PendingBonus.State.RECONCILING, initialResult.state());

		List<PendingBonus> results = service.processPendingBonuses();

		assertEquals(PendingBonus.State.COMPLETED, results.getFirst().state());
		assertEquals(
				PendingBonus.State.COMPLETED,
				pendingBonusRepository.findById(bonus.id()).orElseThrow().state());
		verify(fidelityClient, times(1)).creditBonus("ana", 350);
		verify(fidelityClient).getPoints("ana");
	}

	@Test
	void retriesAfterThePointsLedgerConfirmsAnAbruptlyClosedRequestWasNotApplied() throws IOException {
		PendingBonus bonus = registerPendingBonusWithSale("bonus-1", "cid-1");
		when(fidelityClient.getPoints("ana"))
				.thenReturn(new FidelityClient.PointsResponse("ana", 0, List.of()));
		List<String> observedCorrelationIds = new ArrayList<>();
		doAnswer(invocation -> {
			observedCorrelationIds.add(CorrelationIdContext.getCorrelationId());
			if (observedCorrelationIds.size() == 1) {
				throw new ResourceAccessException(
						"Fidelity closed the connection",
						new SocketException("Unexpected end of file from server"));
			}
			return new FidelityClient.BonusResponse("ana", 350);
		}).when(fidelityClient).creditBonus("ana", 350);

		PendingBonus initialResult = service.processBonus(bonus.id());
		assertEquals(PendingBonus.State.RECONCILING, initialResult.state());

		List<PendingBonus> firstReconciliation = service.processPendingBonuses();
		assertEquals(PendingBonus.State.PENDING, firstReconciliation.getFirst().state());
		assertEquals(1, firstReconciliation.getFirst().attempts());

		List<PendingBonus> results = service.processPendingBonuses();

		assertEquals(PendingBonus.State.COMPLETED, results.getFirst().state());
		assertEquals(2, results.getFirst().attempts());
		assertEquals(List.of("cid-1", "cid-1"), observedCorrelationIds);
		assertNull(CorrelationIdContext.getCorrelationId());
		verify(fidelityClient, times(2)).creditBonus("ana", 350);
		verify(fidelityClient).getPoints("ana");
	}

	@Test
	void keepsBonusInReconciliationWhenPointsLedgerIsUnavailable() throws IOException {
		PendingBonus bonus = registerPendingBonusWithSale("bonus-1", "cid-1");
		pendingBonusRepository.updateState(bonus.id(), PendingBonus.State.RECONCILING);
		doThrow(new ResourceAccessException("Fidelity points endpoint unavailable"))
				.when(fidelityClient).getPoints("ana");

		List<PendingBonus> results = service.processPendingBonuses();

		assertEquals(PendingBonus.State.RECONCILING, results.getFirst().state());
		verify(fidelityClient).getPoints("ana");
		verify(fidelityClient, never()).creditBonus("ana", 350);
	}

	@Test
	void keepsAmbiguousBonusInReconciliationWhenFidelityCircuitIsOpen() throws IOException {
		PendingBonus bonus = registerPendingBonusWithSale("bonus-1", "cid-1");
		pendingBonusRepository.updateState(bonus.id(), PendingBonus.State.RECONCILING);
		doThrow(new CircuitBreakerOpenException("fidelity", 3000, "circuit-open"))
				.when(fidelityClient).getPoints("ana");

		List<PendingBonus> results = service.processPendingBonuses();

		assertEquals(PendingBonus.State.RECONCILING, results.getFirst().state());
		verify(fidelityClient).getPoints("ana");
		verify(fidelityClient, never()).creditBonus("ana", 350);
	}

	@Test
	void reconcilesOneExistingLedgerEntryWithoutResendingTheBonus() throws IOException {
		PendingBonus bonus = registerPendingBonusWithSale("bonus-1", "cid-1");
		pendingBonusRepository.updateState(bonus.id(), PendingBonus.State.RECONCILING);
		when(fidelityClient.getPoints("ana"))
				.thenReturn(new FidelityClient.PointsResponse(
						"ana", 350, List.of(new FidelityClient.PointsEntry("cid-1"))));

		List<PendingBonus> results = service.processPendingBonuses();

		assertEquals(PendingBonus.State.COMPLETED, results.getFirst().state());
		verify(fidelityClient).getPoints("ana");
		verify(fidelityClient, never()).creditBonus("ana", 350);
	}

	@Test
	void reconcilesPersistedUnknownBonusBeforeRetryingIt() throws IOException {
		PendingBonus bonus = registerPendingBonusWithSale("bonus-1", "cid-1");
		pendingBonusRepository.updateState(bonus.id(), PendingBonus.State.UNKNOWN);
		when(fidelityClient.getPoints("ana"))
				.thenReturn(new FidelityClient.PointsResponse("ana", 0, List.of()));
		when(fidelityClient.creditBonus("ana", 350))
				.thenReturn(new FidelityClient.BonusResponse("ana", 350));

		List<PendingBonus> firstReconciliation = service.processPendingBonuses();
		assertEquals(PendingBonus.State.PENDING, firstReconciliation.getFirst().state());

		List<PendingBonus> results = service.processPendingBonuses();

		assertEquals(PendingBonus.State.COMPLETED, results.getFirst().state());
		verify(fidelityClient).getPoints("ana");
		verify(fidelityClient).creditBonus("ana", 350);
	}

	@Test
	void doesNotSendCompletedBonusAgain() throws IOException {
		PendingBonus bonus = registerPendingBonus("bonus-1");
		pendingBonusRepository.updateState(bonus.id(), PendingBonus.State.COMPLETED);

		PendingBonus result = service.processBonus(bonus.id());

		assertEquals(PendingBonus.State.COMPLETED, result.state());
		verifyNoInteractions(fidelityClient);
	}

	@Test
	void doesNotSendUnknownBonusAgain() throws IOException {
		PendingBonus bonus = registerPendingBonus("bonus-1");
		pendingBonusRepository.updateState(bonus.id(), PendingBonus.State.UNKNOWN);

		PendingBonus result = service.processBonus(bonus.id());

		assertEquals(PendingBonus.State.UNKNOWN, result.state());
		verifyNoInteractions(fidelityClient);
	}

	@Test
	void processPendingBonusesCreditsEachPendingBonusOnlyOnce() throws IOException {
		PendingBonus first = registerPendingBonus("bonus-batch-1");
		PendingBonus second = registerPendingBonus("bonus-batch-2");
		when(fidelityClient.creditBonus("ana", 350))
				.thenReturn(new FidelityClient.BonusResponse("ana", 350));

		service.processPendingBonuses();
		service.processPendingBonuses();

		assertEquals(PendingBonus.State.COMPLETED,
				pendingBonusRepository.findById(first.id()).orElseThrow().state());
		assertEquals(PendingBonus.State.COMPLETED,
				pendingBonusRepository.findById(second.id()).orElseThrow().state());
		verify(fidelityClient, times(2)).creditBonus("ana", 350);
	}

	@Test
	void preventsConcurrentProcessingOfTheSameBonus() throws Exception {
		PendingBonus bonus = registerPendingBonus("bonus-1");
		CountDownLatch fidelityCallStarted = new CountDownLatch(1);
		CountDownLatch allowFidelityCallToFinish = new CountDownLatch(1);
		CountDownLatch secondCallStarted = new CountDownLatch(1);
		AtomicInteger callsInProgress = new AtomicInteger();
		AtomicInteger maximumConcurrentCalls = new AtomicInteger();
		doAnswer(invocation -> {
			int currentCalls = callsInProgress.incrementAndGet();
			maximumConcurrentCalls.accumulateAndGet(currentCalls, Math::max);
			fidelityCallStarted.countDown();
			try {
				if (!allowFidelityCallToFinish.await(5, TimeUnit.SECONDS)) {
					throw new AssertionError("Fidelity call was not released.");
				}
			} finally {
				callsInProgress.decrementAndGet();
			}
			return new FidelityClient.BonusResponse("ana", 350);
		}).when(fidelityClient).creditBonus("ana", 350);

		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<PendingBonus> firstCall = executor.submit(
					() -> service.processBonus(bonus.id()));
			assertTrue(fidelityCallStarted.await(5, TimeUnit.SECONDS));

			Future<PendingBonus> secondCall = executor.submit(() -> {
				secondCallStarted.countDown();
				return new BonusProcessingService(fidelityClient, pendingBonusRepository)
						.processBonus(bonus.id());
			});
			assertTrue(secondCallStarted.await(5, TimeUnit.SECONDS));
			assertFalse(secondCall.isDone());

			allowFidelityCallToFinish.countDown();
			assertEquals(PendingBonus.State.COMPLETED, firstCall.get().state());
			assertEquals(PendingBonus.State.COMPLETED, secondCall.get().state());
			assertEquals(1, maximumConcurrentCalls.get());
			verify(fidelityClient, times(1)).creditBonus("ana", 350);
		} finally {
			allowFidelityCallToFinish.countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void completedUnknownAndReconcilingStatesSurviveRepositoryRecreation() throws IOException {
		PendingBonus completed = registerPendingBonus("bonus-completed");
		PendingBonus unknown = registerPendingBonus("bonus-unknown");
		PendingBonus reconciling = registerPendingBonus("bonus-reconciling");
		pendingBonusRepository.updateState(completed.id(), PendingBonus.State.COMPLETED);
		pendingBonusRepository.updateState(unknown.id(), PendingBonus.State.UNKNOWN);
		pendingBonusRepository.updateState(reconciling.id(), PendingBonus.State.RECONCILING);

		PendingBonusRepository recreatedRepository = newRepository();

		assertEquals(
				PendingBonus.State.COMPLETED,
				recreatedRepository.findById(completed.id()).orElseThrow().state());
		assertEquals(
				PendingBonus.State.UNKNOWN,
				recreatedRepository.findById(unknown.id()).orElseThrow().state());
		assertEquals(
				PendingBonus.State.RECONCILING,
				recreatedRepository.findById(reconciling.id()).orElseThrow().state());
	}

	private PendingBonus registerPendingBonusWithSale(String id, String correlationId) throws IOException {
		SaleRecord saleRecord = new SaleRecord(
				correlationId,
				"txn-" + id,
				"IMD100",
				"2026-12-01",
				"ana",
				new BigDecimal("350.50"),
				new BigDecimal("1925.00"),
				Instant.now().toString());
		PendingBonus bonus = new PendingBonus(
				id,
				"txn-" + id,
				"ana",
				350,
				PendingBonus.State.PENDING,
				0,
				null,
				saleRecord);
		pendingBonusRepository.register(bonus);
		return bonus;
	}

	private PendingBonus registerPendingBonus(String id) throws IOException {
		PendingBonus bonus = new PendingBonus(
				id,
				"txn-" + id,
				"ana",
				350,
				PendingBonus.State.PENDING);
		pendingBonusRepository.register(bonus);
		return bonus;
	}

	private PendingBonusRepository newRepository() throws IOException {
		return new PendingBonusRepository(jsonMapper, tempDirectory.toString());
	}
}
