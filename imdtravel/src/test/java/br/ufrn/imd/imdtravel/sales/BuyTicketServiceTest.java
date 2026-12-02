package br.ufrn.imd.imdtravel.sales;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.SocketException;
import java.time.OffsetDateTime;
import java.util.List;

import br.ufrn.imd.imdtravel.client.AirlinesHubClient;
import br.ufrn.imd.imdtravel.client.ExchangeClient;
import br.ufrn.imd.imdtravel.client.ExchangeFallbackException;
import br.ufrn.imd.imdtravel.client.FlightFallbackException;
import br.ufrn.imd.imdtravel.context.CorrelationIdContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

class BuyTicketServiceTest {

	private final AirlinesHubClient airlinesHubClient = mock(AirlinesHubClient.class);
	private final ExchangeClient exchangeClient = mock(ExchangeClient.class);
	private final SalesRepository salesRepository = mock(SalesRepository.class);
	private final PendingBonusRepository pendingBonusRepository = mock(PendingBonusRepository.class);
	private final BonusProcessingService bonusProcessingService = mock(BonusProcessingService.class);
	private final BuyTicketService service = new BuyTicketService(
			airlinesHubClient,
			exchangeClient,
			salesRepository,
			pendingBonusRepository,
			bonusProcessingService);

	@AfterEach
	void clearCorrelationId() {
		CorrelationIdContext.clear();
	}

	@Test
	void completesCallsInOrderAndRecordsTheSale() throws Exception {
		String flightCode = "IMD100";
		String day = "2026-12-01";
		CorrelationIdContext.setCorrelationId("cid-123");
		when(airlinesHubClient.getFlight(flightCode, day))
				.thenReturn(new AirlinesHubClient.FlightResponse(
						flightCode, day, new BigDecimal("350.50"), 20));
		when(exchangeClient.getConversion())
				.thenReturn(new ExchangeClient.ConversionResponse(
						new BigDecimal("5.50"),
						OffsetDateTime.parse("2026-11-18T15:30:00-03:00")));
		when(airlinesHubClient.sellFlight(flightCode, day))
				.thenReturn(new AirlinesHubClient.SellResponse("txn-1", 19));
		stubBonusFlow(PendingBonus.State.COMPLETED);

		BuyTicketResponse response = service.buy(new BuyTicketRequest(flightCode, day, "ana"));

		assertEquals("txn-1", response.transactionId());
		assertEquals(new BigDecimal("350.50"), response.valueUSD());
		assertEquals(new BigDecimal("1927.75"), response.valueBRL());
		assertEquals(350, response.bonus());
		assertFalse(response.degraded());
		assertEquals(List.of(), response.degradations());

		InOrder order = inOrder(
				airlinesHubClient,
				exchangeClient,
				pendingBonusRepository,
				salesRepository,
				bonusProcessingService);
		order.verify(airlinesHubClient).getFlight(flightCode, day);
		order.verify(exchangeClient).getConversion();
		order.verify(airlinesHubClient).sellFlight(flightCode, day);
		order.verify(pendingBonusRepository).registerForTransaction(
				argThat(saleRecord -> "txn-1".equals(saleRecord.transactionId())),
				eq(350));
		ArgumentCaptor<SaleRecord> saleCaptor = ArgumentCaptor.forClass(SaleRecord.class);
		order.verify(salesRepository).add(saleCaptor.capture());
		order.verify(bonusProcessingService).processBonus(anyString());
		assertEquals("cid-123", saleCaptor.getValue().correlationId());
		assertEquals("txn-1", saleCaptor.getValue().transactionId());
		assertEquals("ana", saleCaptor.getValue().user());
	}

	@Test
	void returnsUnknownSaleWhenSellCommunicationFailsWithoutRetryingOrRecording() throws Exception {
		String flightCode = "IMD100";
		String day = "2026-12-01";
		configureFlightAndConversion(flightCode, day);
		when(airlinesHubClient.sellFlight(flightCode, day))
				.thenThrow(new ResourceAccessException("connection timed out"));

		BuyTicketResponse response = service.buy(new BuyTicketRequest(flightCode, day, "ana"));

		assertNull(response.transactionId());
		assertTrue(response.degraded());
		assertEquals(List.of("sell-unknown"), response.degradations());
		assertEquals(0, response.bonus());
		verify(airlinesHubClient, times(1)).sellFlight(flightCode, day);
		verify(salesRepository, never()).add(any(SaleRecord.class));
		verify(pendingBonusRepository, never())
				.registerForTransaction(any(SaleRecord.class), anyInt());
		verify(bonusProcessingService, never()).processBonus(anyString());
	}

	@Test
	void returnsUnknownSaleWhenSellConnectionClosesAfterTheSale() throws Exception {
		String flightCode = "IMD100";
		String day = "2026-12-01";
		configureFlightAndConversion(flightCode, day);
		when(airlinesHubClient.sellFlight(flightCode, day))
				.thenThrow(new RestClientException(
						"AirlinesHub closed the connection",
						new SocketException("Unexpected end of file from server")));

		BuyTicketResponse response = service.buy(new BuyTicketRequest(flightCode, day, "ana"));

		assertNull(response.transactionId());
		assertTrue(response.degraded());
		assertEquals(List.of("sell-unknown"), response.degradations());
		verify(airlinesHubClient, times(1)).sellFlight(flightCode, day);
		verify(salesRepository, never()).add(any(SaleRecord.class));
		verify(pendingBonusRepository, never())
				.registerForTransaction(any(SaleRecord.class), anyInt());
	}

	@Test
	void rejectsInvalidExchangeRateBeforeSellingOrRecording() throws Exception {
		String flightCode = "IMD100";
		String day = "2026-12-01";
		when(airlinesHubClient.getFlight(flightCode, day))
				.thenReturn(new AirlinesHubClient.FlightResponse(
						flightCode, day, new BigDecimal("350.50"), 20));
		when(exchangeClient.getConversion())
				.thenThrow(new IllegalStateException("Invalid exchange rate"));

		assertThrows(
				IllegalStateException.class,
				() -> service.buy(new BuyTicketRequest(flightCode, day, "ana")));

		verify(airlinesHubClient, never()).sellFlight(anyString(), anyString());
		verify(salesRepository, never()).add(any(SaleRecord.class));
		verify(pendingBonusRepository, never())
				.registerForTransaction(any(SaleRecord.class), anyInt());
		verify(bonusProcessingService, never()).processBonus(anyString());
	}

	@Test
	void returnsPendingDegradationWhenBonusProcessingLeavesBonusPending() throws Exception {
		String flightCode = "IMD100";
		String day = "2026-12-01";
		configureFlightAndConversion(flightCode, day);
		when(airlinesHubClient.sellFlight(flightCode, day))
				.thenReturn(new AirlinesHubClient.SellResponse("txn-1", 19));
		stubBonusFlow(PendingBonus.State.PENDING);

		BuyTicketResponse response = service.buy(new BuyTicketRequest(flightCode, day, "ana"));

		assertEquals("txn-1", response.transactionId());
		assertTrue(response.degraded());
		assertEquals(List.of("bonus-pending"), response.degradations());
		assertEquals(350, response.bonus());
		InOrder order = inOrder(pendingBonusRepository, salesRepository, bonusProcessingService);
		order.verify(pendingBonusRepository).registerForTransaction(
				argThat(saleRecord -> "txn-1".equals(saleRecord.transactionId())),
				eq(350));
		order.verify(salesRepository).add(argThat(
				sale -> "txn-1".equals(sale.transactionId())));
		order.verify(bonusProcessingService).processBonus(anyString());
	}

	@Test
	void reportsUnknownBonusAsUnknownDegradation() throws Exception {
		String flightCode = "IMD100";
		String day = "2026-12-01";
		configureFlightAndConversion(flightCode, day);
		when(airlinesHubClient.sellFlight(flightCode, day))
				.thenReturn(new AirlinesHubClient.SellResponse("txn-1", 19));
		stubBonusFlow(PendingBonus.State.UNKNOWN);

		BuyTicketResponse response = service.buy(new BuyTicketRequest(flightCode, day, "ana"));

		assertEquals("txn-1", response.transactionId());
		assertTrue(response.degraded());
		assertEquals(List.of("bonus-unknown"), response.degradations());
		verify(salesRepository).add(argThat(
				sale -> "txn-1".equals(sale.transactionId())));
	}

	@Test
	void reportsBonusReconciliationAsADegradation() throws Exception {
		String flightCode = "IMD100";
		String day = "2026-12-01";
		configureFlightAndConversion(flightCode, day);
		when(airlinesHubClient.sellFlight(flightCode, day))
				.thenReturn(new AirlinesHubClient.SellResponse("txn-1", 19));
		stubBonusFlow(PendingBonus.State.RECONCILING);

		BuyTicketResponse response = service.buy(new BuyTicketRequest(flightCode, day, "ana"));

		assertEquals("txn-1", response.transactionId());
		assertTrue(response.degraded());
		assertEquals(List.of("bonus-reconciling"), response.degradations());
		verify(salesRepository).add(argThat(
				sale -> "txn-1".equals(sale.transactionId())));
	}

	@Test
	void completesWithCatalogAndExchangeFallbackData() throws Exception {
		String flightCode = "IMD100";
		String day = "2026-12-01";
		AirlinesHubClient.FlightResponse cachedFlight =
				new AirlinesHubClient.FlightResponse(
						flightCode, day, new BigDecimal("350.50"), 20);
		ExchangeClient.ConversionResponse cachedConversion =
				new ExchangeClient.ConversionResponse(
						new BigDecimal("5.50"),
						OffsetDateTime.parse("2026-11-18T15:30:00-03:00"));

		when(airlinesHubClient.getFlight(flightCode, day))
				.thenThrow(new FlightFallbackException(
						cachedFlight, new ResourceAccessException("flight timeout")));
		when(exchangeClient.getConversion())
				.thenThrow(new ExchangeFallbackException(
						cachedConversion, new IllegalStateException("invalid rate")));
		when(airlinesHubClient.sellFlight(flightCode, day))
				.thenReturn(new AirlinesHubClient.SellResponse("txn-cache", 19));
		stubBonusFlow(PendingBonus.State.COMPLETED);

		BuyTicketResponse response = service.buy(new BuyTicketRequest(flightCode, day, "ana"));

		assertEquals("txn-cache", response.transactionId());
		assertTrue(response.degraded());
		assertEquals(List.of("flight-fallback", "exchange-fallback"), response.degradations());
		assertEquals(new BigDecimal("1927.75"), response.valueBRL());
		verify(salesRepository).add(argThat(
				sale -> "txn-cache".equals(sale.transactionId())));
	}

	private void stubBonusFlow(PendingBonus.State resultState) throws IOException {
		when(pendingBonusRepository.registerForTransaction(any(SaleRecord.class), eq(350)))
				.thenAnswer(invocation -> {
					SaleRecord saleRecord = invocation.getArgument(0);
					return PendingBonus.pending(saleRecord, 350);
				});
		when(bonusProcessingService.processBonus(anyString()))
				.thenAnswer(invocation -> new PendingBonus(
						invocation.getArgument(0),
						"txn-1",
						"ana",
						350,
						resultState));
	}

	private void configureFlightAndConversion(String flightCode, String day) {
		when(airlinesHubClient.getFlight(flightCode, day))
				.thenReturn(new AirlinesHubClient.FlightResponse(
						flightCode, day, new BigDecimal("350.50"), 20));
		when(exchangeClient.getConversion())
				.thenReturn(new ExchangeClient.ConversionResponse(
						new BigDecimal("5.50"),
						OffsetDateTime.parse("2026-11-18T15:30:00-03:00")));
	}
}
