package br.ufrn.imd.imdtravel.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

import br.ufrn.imd.imdtravel.sales.BuyTicketRequest;
import br.ufrn.imd.imdtravel.sales.BuyTicketResponse;
import br.ufrn.imd.imdtravel.sales.BuyTicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class BuyTicketControllerTest {

	private final BuyTicketService buyTicketService = mock(BuyTicketService.class);
	private MockMvc mockMvc;

	@BeforeEach
	void setUp() {
		mockMvc = MockMvcBuilders
				.standaloneSetup(new BuyTicketController(buyTicketService))
				.build();
	}

	@Test
	void returnsCreatedWhenSaleIsConfirmed() throws Exception {
		when(buyTicketService.buy(any(BuyTicketRequest.class)))
				.thenReturn(response("txn-1", false, List.of()));

		mockMvc.perform(post("/buyTicket")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"flight":"IMD100","day":"2026-12-01","user":"ana"}
								"""))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.transactionId").value("txn-1"))
				.andExpect(jsonPath("$.degraded").value(false));
	}

	@Test
	void returnsOkWhenSaleOutcomeIsUnknown() throws Exception {
		when(buyTicketService.buy(any(BuyTicketRequest.class)))
				.thenReturn(response(null, true, List.of("sell-unknown")));

		mockMvc.perform(post("/buyTicket")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"flight":"IMD100","day":"2026-12-01","user":"ana"}
								"""))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.transactionId").value(nullValue()))
				.andExpect(jsonPath("$.degraded").value(true))
				.andExpect(jsonPath("$.degradations[0]").value("sell-unknown"));
	}

	private BuyTicketResponse response(
			String transactionId,
			boolean degraded,
			List<String> degradations) {
		return new BuyTicketResponse(
				transactionId,
				"IMD100",
				"2026-12-01",
				"ana",
				new BigDecimal("350.50"),
				new BigDecimal("1927.75"),
				new BigDecimal("5.50"),
				OffsetDateTime.parse("2026-11-18T15:30:00-03:00"),
				350,
				degraded,
				degradations);
	}
}
