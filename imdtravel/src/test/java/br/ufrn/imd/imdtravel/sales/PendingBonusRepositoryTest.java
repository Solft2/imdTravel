package br.ufrn.imd.imdtravel.sales;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class PendingBonusRepositoryTest {

	@TempDir
	private Path tempDirectory;

	@Autowired
	private JsonMapper jsonMapper;

	@Test
	void registersAndRecoversPendingBonus() throws IOException {
		PendingBonusRepository repository = newRepository();
		PendingBonus bonus = newPendingBonus("bonus-1");

		repository.register(bonus);

		assertEquals(java.util.List.of(bonus), repository.findAll());
		assertEquals(bonus, repository.findById(bonus.id()).orElseThrow());
	}

	@Test
	void recoversBonusAfterRepositoryIsRecreated() throws IOException {
		PendingBonus bonus = newPendingBonus("bonus-1");
		newRepository().register(bonus);

		PendingBonusRepository recreatedRepository = newRepository();

		assertEquals(java.util.List.of(bonus), recreatedRepository.findAll());
	}

	@Test
	void readsOutboxRecordsWrittenBeforeSaleSnapshotWasAdded() throws IOException {
		Path outbox = tempDirectory.resolve("bonus-outbox.jsonl");
		Files.writeString(
				outbox,
				"{\"id\":\"legacy\",\"transactionId\":\"txn-legacy\","
						+ "\"user\":\"ana\",\"points\":350,\"state\":\"PENDING\","
						+ "\"attempts\":0,\"lastAttemptAt\":null}\n",
				StandardCharsets.UTF_8);

		PendingBonus legacyBonus = newRepository().findById("legacy").orElseThrow();

		assertEquals("txn-legacy", legacyBonus.transactionId());
		assertNull(legacyBonus.saleRecord());
	}

	@Test
	void rejectsDuplicateIdsEvenAfterStateUpdate() throws IOException {
		PendingBonusRepository repository = newRepository();
		PendingBonus bonus = newPendingBonus("bonus-1");
		repository.register(bonus);
		repository.updateState(bonus.id(), PendingBonus.State.COMPLETED);

		assertThrows(IllegalStateException.class, () -> repository.register(bonus));
		assertEquals(1, repository.findAll().size());
	}

	@Test
	void reusesExistingBonusForTheSameTransaction() throws IOException {
		PendingBonusRepository repository = newRepository();

		PendingBonus first = repository.registerForTransaction("txn-1", "ana", 350);
		repository.updateState(first.id(), PendingBonus.State.COMPLETED);
		PendingBonus repeated = repository.registerForTransaction("txn-1", "ana", 350);

		assertEquals(first.id(), repeated.id());
		assertEquals(PendingBonus.State.COMPLETED, repeated.state());
		assertEquals(1, repository.findAll().size());
	}

	@Test
	void rejectsConflictingBonusDetailsForTheSameTransaction() throws IOException {
		PendingBonusRepository repository = newRepository();
		repository.registerForTransaction("txn-1", "ana", 350);

		assertThrows(
				IllegalStateException.class,
				() -> repository.registerForTransaction("txn-1", "ana", 351));
		assertEquals(1, repository.findAll().size());
	}

	@Test
	void updatesStateAndPersistsAttemptMetadata() throws IOException {
		PendingBonusRepository repository = newRepository();
		PendingBonus bonus = newPendingBonus("bonus-1");
		Instant attemptTime = Instant.parse("2026-11-29T15:00:00Z");
		repository.register(bonus);

		PendingBonus attempted = repository.recordAttempt(bonus.id(), attemptTime);
		PendingBonus completed = repository.updateState(
				bonus.id(), PendingBonus.State.COMPLETED);

		assertEquals(1, attempted.attempts());
		assertEquals(attemptTime, attempted.lastAttemptAt());
		assertEquals(PendingBonus.State.COMPLETED, completed.state());
		assertEquals(attempted.attempts(), completed.attempts());
		assertEquals(completed, newRepository().findById(bonus.id()).orElseThrow());
	}

	@Test
	void truncatesIncompleteFinalRecordAndPreservesEarlierRecords() throws IOException {
		PendingBonusRepository repository = newRepository();
		PendingBonus first = newPendingBonus("bonus-1");
		PendingBonus second = newPendingBonus("bonus-2");
		repository.register(first);
		repository.register(second);

		Path outbox = tempDirectory.resolve("bonus-outbox.jsonl");
		long validLength = Files.size(outbox);
		Files.writeString(
				outbox,
				"{\"id\":\"incomplete",
				StandardCharsets.UTF_8,
				StandardOpenOption.APPEND);

		PendingBonusRepository recoveredRepository = newRepository();

		assertEquals(java.util.List.of(first, second), recoveredRepository.findAll());
		assertEquals(validLength, Files.size(outbox));

		PendingBonus third = newPendingBonus("bonus-3");
		recoveredRepository.register(third);
		assertEquals(java.util.List.of(first, second, third), recoveredRepository.findAll());
	}

	@Test
	void appendsAfterAValidFinalRecordWithoutLineFeed() throws IOException {
		PendingBonusRepository repository = newRepository();
		PendingBonus first = newPendingBonus("bonus-1");
		repository.register(first);

		Path outbox = tempDirectory.resolve("bonus-outbox.jsonl");
		try (var channel = java.nio.channels.FileChannel.open(outbox, StandardOpenOption.WRITE)) {
			channel.truncate(Files.size(outbox) - 1);
		}

		PendingBonus second = newPendingBonus("bonus-2");
		newRepository().register(second);

		assertEquals(java.util.List.of(first, second), newRepository().findAll());
	}

	@Test
	void preventsConcurrentRegistrationOfTheSameIdAcrossRepositoryInstances() throws Exception {
		PendingBonusRepository firstRepository = newRepository();
		PendingBonusRepository secondRepository = newRepository();
		PendingBonus bonus = newPendingBonus("bonus-1");
		CountDownLatch ready = new CountDownLatch(2);
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService executor = Executors.newFixedThreadPool(2);

		try {
			Future<Boolean> firstResult = executor.submit(
					() -> registerAfterSignal(firstRepository, bonus, ready, start));
			Future<Boolean> secondResult = executor.submit(
					() -> registerAfterSignal(secondRepository, bonus, ready, start));

			ready.await();
			start.countDown();

			int successfulRegistrations = (firstResult.get() ? 1 : 0)
					+ (secondResult.get() ? 1 : 0);
			assertEquals(1, successfulRegistrations);
			assertEquals(1, firstRepository.findAll().size());
		} finally {
			executor.shutdownNow();
		}
	}

	private boolean registerAfterSignal(
			PendingBonusRepository repository,
			PendingBonus bonus,
			CountDownLatch ready,
			CountDownLatch start) throws Exception {
		ready.countDown();
		start.await();
		try {
			repository.register(bonus);
			return true;
		} catch (IllegalStateException exception) {
			return false;
		}
	}

	private PendingBonusRepository newRepository() throws IOException {
		return new PendingBonusRepository(jsonMapper, tempDirectory.toString());
	}

	private PendingBonus newPendingBonus(String id) {
		return new PendingBonus(
				id,
				"txn-" + id,
				"ana",
				350,
				PendingBonus.State.PENDING);
	}
}
