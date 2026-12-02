
package br.ufrn.imd.imdtravel.sales;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;

import br.ufrn.imd.imdtravel.client.AirlinesHubClient;
import br.ufrn.imd.imdtravel.client.ExchangeClient;
import br.ufrn.imd.imdtravel.context.CorrelationIdContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

@Service
public class BuyTicketService {

    private static final Logger logger = LoggerFactory.getLogger(BuyTicketService.class);

    private final AirlinesHubClient airlinesHubClient;
    private final ExchangeClient exchangeClient;
    private final SalesRepository salesRepository;
    private final PendingBonusRepository pendingBonusRepository;
    private final BonusProcessingService bonusProcessingService;

    public BuyTicketService(
            AirlinesHubClient airlinesHubClient,
            ExchangeClient exchangeClient,
            SalesRepository salesRepository,
            PendingBonusRepository pendingBonusRepository,
            BonusProcessingService bonusProcessingService) {
        this.airlinesHubClient = airlinesHubClient;
        this.exchangeClient = exchangeClient;
        this.salesRepository = salesRepository;
        this.pendingBonusRepository = pendingBonusRepository;
        this.bonusProcessingService = bonusProcessingService;
    }

    public BuyTicketResponse buy(BuyTicketRequest request) throws IOException {
        AirlinesHubClient.FlightResponse flight;

        try {
            flight = airlinesHubClient.getFlight(request.flight(), request.day());
        } catch (HttpClientErrorException.NotFound exception) {
            throw new FlightNotFoundException(exception);
        }

        ExchangeClient.ConversionResponse conversion =
                exchangeClient.getConversion();

        BigDecimal valueBRL = flight.priceUSD()
                .multiply(conversion.rate())
                .setScale(2, RoundingMode.HALF_UP);

        AirlinesHubClient.SellResponse sale;

        try {
            sale = airlinesHubClient.sellFlight(
                    request.flight(), request.day());
        } catch (HttpClientErrorException.Conflict exception) {
            throw new SoldOutException(exception);
        } catch (RestClientException exception) {
            logger.warn(
                    "AirlinesHub sell outcome is unknown for {}/{}; the request will not be retried.",
                    request.flight(),
                    request.day(),
                    exception);
            return unknownSale(request, flight, conversion, valueBRL);
        }

        if (sale == null || sale.transactionId() == null) {
            return unknownSale(request, flight, conversion, valueBRL);
        }

        int bonus = flight.priceUSD()
                .setScale(0, RoundingMode.FLOOR)
                .intValueExact();

        String correlationId = CorrelationIdContext.getCorrelationId();
        SaleRecord confirmedSale = new SaleRecord(
                correlationId,
                sale.transactionId(),
                request.flight(),
                request.day(),
                request.user(),
                flight.priceUSD(),
                valueBRL,
                Instant.now().toString());

        PendingBonus pendingBonus = pendingBonusRepository.registerForTransaction(
                confirmedSale,
                bonus);

        salesRepository.add(pendingBonus.saleRecord());

        PendingBonus processedBonus = bonusProcessingService.processBonus(pendingBonus.id());
        List<String> degradations = switch (processedBonus.state()) {
            case COMPLETED -> List.of();
            case PENDING -> List.of("bonus-pending");
            case RECONCILING -> List.of("bonus-reconciling");
            case UNKNOWN -> List.of("bonus-unknown");
        };

        return new BuyTicketResponse(
                sale.transactionId(),
                request.flight(),
                request.day(),
                request.user(),
                flight.priceUSD(),
                valueBRL,
                conversion.rate(),
                conversion.asOf(),
                bonus,
                !degradations.isEmpty(),
                degradations);
    }

    private BuyTicketResponse unknownSale(
            BuyTicketRequest request,
            AirlinesHubClient.FlightResponse flight,
            ExchangeClient.ConversionResponse conversion,
            BigDecimal valueBRL) {

        return new BuyTicketResponse(
                null,
                request.flight(),
                request.day(),
                request.user(),
                flight.priceUSD(),
                valueBRL,
                conversion.rate(),
                conversion.asOf(),
                0,
                true,
                List.of("sell-unknown"));
    }
}
