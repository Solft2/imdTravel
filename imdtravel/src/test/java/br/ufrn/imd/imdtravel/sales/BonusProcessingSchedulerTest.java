package br.ufrn.imd.imdtravel.sales;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.ConnectException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import br.ufrn.imd.imdtravel.client.FidelityClient;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.ResourceAccessException;

@SpringBootTest(properties = {
		"bonus.processing.initial-delay-ms=0",
		"bonus.processing.interval-ms=500"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class BonusProcessingSchedulerTest {

	private static final String SALES_DIRECTORY = Path.of(
			"target", "bonus-scheduler-" + UUID.randomUUID()).toAbsolutePath().toString();

	@DynamicPropertySource
	static void configureSalesDirectory(DynamicPropertyRegistry registry) {
		registry.add("SALES_DIR", () -> SALES_DIRECTORY);
	}

	@Autowired
	private JsonMapper jsonMapper;

	@Autowired
	private PendingBonusRepository pendingBonusRepository;

	@MockitoBean
	private FidelityClient fidelityClient;

	@Test
	void automaticallyRetriesPendingBonusAfterARefusedConnection() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		when(fidelityClient.creditBonus("ana", 350)).thenAnswer(invocation -> {
			if (calls.getAndIncrement() == 0) {
				throw new ResourceAccessException(
						"Fidelity connection refused",
						new ConnectException("Connection refused"));
			}
			return new FidelityClient.BonusResponse("ana", 350);
		});

		PendingBonus bonus = PendingBonus.pending("txn-scheduled", "ana", 350);
		pendingBonusRepository.register(bonus);
		PendingBonusRepository recreatedRepository =
				new PendingBonusRepository(jsonMapper, SALES_DIRECTORY);
		assertEquals(
				PendingBonus.State.PENDING,
				recreatedRepository.findById(bonus.id()).orElseThrow().state());

		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		PendingBonus processed = pendingBonusRepository.findById(bonus.id()).orElseThrow();

		while (processed.state() != PendingBonus.State.COMPLETED
				&& System.nanoTime() < deadline) {
			Thread.sleep(25);
			processed = pendingBonusRepository.findById(bonus.id()).orElseThrow();
		}

		assertEquals(PendingBonus.State.COMPLETED, processed.state());
		assertEquals(2, processed.attempts());
		assertNotNull(processed.lastAttemptAt());
		verify(fidelityClient, times(2)).creditBonus("ana", 350);
	}

	@Test
	void scheduledTaskCanRunAgainAfterAProcessingException() throws IOException {
		BonusProcessingService processingService = mock(BonusProcessingService.class);
		when(processingService.processPendingBonuses())
				.thenThrow(new IOException("temporary outbox read failure"))
				.thenReturn(List.of());
		BonusProcessingScheduler scheduler = new BonusProcessingScheduler(processingService);

		scheduler.processPendingBonuses();
		scheduler.processPendingBonuses();

		verify(processingService, times(2)).processPendingBonuses();
	}
}
