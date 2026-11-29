package br.ufrn.imd.imdtravel.sales;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class SalesRepositoryTest {

	@TempDir
	private Path tempDirectory;

	@Autowired
	private JsonMapper jsonMapper;

	@Test
	void reconstructsSaleMissingAfterOutboxWasPersisted() throws IOException {
		PendingBonusRepository originalOutbox =
				new PendingBonusRepository(jsonMapper, tempDirectory.toString());
		SaleRecord sale = saleRecord("txn-recover");
		originalOutbox.registerForTransaction(sale, 350);

		assertFalse(Files.exists(tempDirectory.resolve("sales.jsonl")));

		PendingBonusRepository recoveredOutbox =
				new PendingBonusRepository(jsonMapper, tempDirectory.toString());
		SalesRepository recoveredSales =
				new SalesRepository(jsonMapper, tempDirectory.toString(), recoveredOutbox);

		assertEquals(List.of(sale), recoveredSales.findAll());
	}

	@Test
	void reusingTransactionDoesNotDuplicateBonusOrSale() throws IOException {
		PendingBonusRepository outbox =
				new PendingBonusRepository(jsonMapper, tempDirectory.toString());
		SaleRecord sale = saleRecord("txn-duplicate");
		PendingBonus firstBonus = outbox.registerForTransaction(sale, 350);
		SalesRepository sales =
				new SalesRepository(jsonMapper, tempDirectory.toString(), outbox);

		PendingBonus repeatedBonus = outbox.registerForTransaction(sale, 350);
		sales.add(repeatedBonus.saleRecord());

		assertEquals(firstBonus.id(), repeatedBonus.id());
		assertEquals(1, outbox.findAll().size());
		assertEquals(List.of(sale), sales.findAll());
	}

	@Test
	void recoversSaleWhenSalesAppendWasInterruptedPartwayThrough() throws IOException {
		PendingBonusRepository outbox =
				new PendingBonusRepository(jsonMapper, tempDirectory.toString());
		SaleRecord existingSale = saleRecord("txn-existing");
		SaleRecord recoveredSale = saleRecord("txn-partial");
		SalesRepository initialSales =
				new SalesRepository(jsonMapper, tempDirectory.toString(), outbox);
		initialSales.add(existingSale);
		outbox.registerForTransaction(recoveredSale, 350);
		Files.writeString(
				tempDirectory.resolve("sales.jsonl"),
				"{\"transactionId\":\"incomplete",
				StandardCharsets.UTF_8,
				StandardOpenOption.APPEND);

		PendingBonusRepository recoveredOutbox =
				new PendingBonusRepository(jsonMapper, tempDirectory.toString());
		SalesRepository recoveredSales =
				new SalesRepository(jsonMapper, tempDirectory.toString(), recoveredOutbox);

		assertEquals(List.of(existingSale, recoveredSale), recoveredSales.findAll());
	}

	@Test
	void saleAndOutboxStateSurviveRepositoryRecreation() throws IOException {
		PendingBonusRepository originalOutbox =
				new PendingBonusRepository(jsonMapper, tempDirectory.toString());
		SaleRecord sale = saleRecord("txn-restart");
		PendingBonus bonus = originalOutbox.registerForTransaction(sale, 350);
		originalOutbox.updateState(bonus.id(), PendingBonus.State.UNKNOWN);

		PendingBonusRepository recoveredOutbox =
				new PendingBonusRepository(jsonMapper, tempDirectory.toString());
		SalesRepository recoveredSales =
				new SalesRepository(jsonMapper, tempDirectory.toString(), recoveredOutbox);

		assertEquals(
				PendingBonus.State.UNKNOWN,
				recoveredOutbox.findById(bonus.id()).orElseThrow().state());
		assertEquals(List.of(sale), recoveredSales.findAll());
	}

	private SaleRecord saleRecord(String transactionId) {
		return new SaleRecord(
				"cid-" + transactionId,
				transactionId,
				"IMD100",
				"2026-12-01",
				"ana",
				new BigDecimal("350.50"),
				new BigDecimal("1927.75"),
				"2026-11-29T15:00:00Z");
	}
}
