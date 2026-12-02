package br.ufrn.imd.imdtravel.sales;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

import br.ufrn.imd.imdtravel.client.FidelityClient;
import br.ufrn.imd.imdtravel.client.FidelityClient.BonusResponse;
import br.ufrn.imd.imdtravel.client.FidelityClient.PointsEntry;
import br.ufrn.imd.imdtravel.client.FidelityClient.PointsResponse;
import br.ufrn.imd.imdtravel.context.CorrelationIdContext;
import br.ufrn.imd.imdtravel.resilience.CircuitBreakerOpenException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

@Service
public class BonusProcessingService {

	private static final Logger logger = LoggerFactory.getLogger(BonusProcessingService.class);
	private static final Object PROCESSING_LOCK = new Object();

	private final FidelityClient fidelityClient;
	private final PendingBonusRepository pendingBonusRepository;

	public BonusProcessingService(
			FidelityClient fidelityClient,
			PendingBonusRepository pendingBonusRepository) {
		this.fidelityClient = fidelityClient;
		this.pendingBonusRepository = pendingBonusRepository;
	}

	public PendingBonus processBonus(String id) throws IOException {
		synchronized (PROCESSING_LOCK) {
			return processBonusLocked(id);
		}
	}

	public List<PendingBonus> processPendingBonuses() throws IOException {
		synchronized (PROCESSING_LOCK) {
			List<PendingBonus> pendingBonuses = pendingBonusRepository.findAll().stream()
					.filter(bonus -> bonus.state() == PendingBonus.State.PENDING
							|| bonus.state() == PendingBonus.State.RECONCILING
							|| (bonus.state() == PendingBonus.State.UNKNOWN
									&& bonus.saleRecord() != null))
					.toList();
			List<PendingBonus> processedBonuses = new ArrayList<>(pendingBonuses.size());

			for (PendingBonus bonus : pendingBonuses) {
				PendingBonus processedBonus = bonus.state() == PendingBonus.State.PENDING
						? processBonusLocked(bonus.id())
						: reconcileBonusLocked(bonus);
				processedBonuses.add(processedBonus);
			}

			return List.copyOf(processedBonuses);
		}
	}

	private PendingBonus processBonusLocked(String id) throws IOException {
		PendingBonus bonus = pendingBonusRepository.findById(id)
				.orElseThrow(() -> new NoSuchElementException("Bonus ID does not exist: " + id));
		if (bonus.state() != PendingBonus.State.PENDING) {
			return bonus;
		}

		PendingBonus attemptedBonus = pendingBonusRepository.recordAttempt(id, Instant.now());

		BonusResponse response;
		try {
			response = creditBonusWithSaleCorrelationId(attemptedBonus);
		} catch (CircuitBreakerOpenException exception) {
			logger.info(
					"Fidelity circuit is open for transaction {}; bonus remains pending.",
					id);
			return attemptedBonus;
		} catch (ResourceAccessException exception) {
			if (isPreDeliveryConnectionFailure(exception)) {
				logger.warn(
						"Fidelity connection failed before bonus delivery for transaction {}; leaving bonus pending.",
						id,
						exception);
				return attemptedBonus;
			}
			return markForReconciliation(id, exception);
		} catch (RestClientException exception) {
			return markForReconciliation(id, exception);
		}

		if (response == null
				|| !attemptedBonus.user().equals(response.user())
				|| response.totalPoints() < 0) {
			logger.warn(
					"Fidelity returned no valid confirmation for transaction {}; reconciling against its points ledger.",
					id);
			return pendingBonusRepository.updateState(id, PendingBonus.State.RECONCILING);
		}

		return pendingBonusRepository.updateState(id, PendingBonus.State.COMPLETED);
	}

	private PendingBonus reconcileBonusLocked(PendingBonus bonus) throws IOException {
		SaleRecord saleRecord = bonus.saleRecord();
		if (saleRecord == null || saleRecord.correlationId() == null) {
			logger.error(
					"Cannot reconcile bonus {} without its sale correlation ID; leaving it unresolved.",
					bonus.id());
			return pendingBonusRepository.updateState(bonus.id(), PendingBonus.State.UNKNOWN);
		}

		PointsResponse points;
		try {
			points = fidelityClient.getPoints(bonus.user());
		} catch (CircuitBreakerOpenException exception) {
			logger.info(
					"Fidelity circuit is open while reconciling transaction {}; reconciliation will retry later.",
					bonus.id());
			return bonus;
		} catch (RestClientException exception) {
			logger.warn(
					"Could not query Fidelity's points ledger for transaction {}; reconciliation will retry later.",
					bonus.id(),
					exception);
			return bonus;
		}

		if (points == null
				|| (points.user() != null && !bonus.user().equals(points.user()))
				|| points.totalPoints() < 0
				|| points.entries() == null) {
			logger.warn(
					"Fidelity returned an invalid points ledger for transaction {}; reconciliation will retry later.",
					bonus.id());
			return bonus;
		}

		long matchingEntries = points.entries().stream()
				.filter(entry -> entry != null
						&& saleRecord.correlationId().equals(entry.cid()))
				.count();
		if (matchingEntries == 1) {
			return pendingBonusRepository.updateState(bonus.id(), PendingBonus.State.COMPLETED);
		}
		if (matchingEntries > 1) {
			logger.error(
					"Fidelity points ledger contains {} entries for transaction {}; leaving it unresolved.",
					matchingEntries,
					bonus.id());
			return pendingBonusRepository.updateState(bonus.id(), PendingBonus.State.UNKNOWN);
		}

		PendingBonus pendingBonus = pendingBonusRepository.updateState(
				bonus.id(), PendingBonus.State.PENDING);
		return pendingBonus;
	}

	private PendingBonus markForReconciliation(String id, RestClientException exception)
			throws IOException {
		logger.warn(
				"Fidelity did not confirm bonus delivery for transaction {}; reconciling before any retry.",
				id,
				exception);
		return pendingBonusRepository.updateState(id, PendingBonus.State.RECONCILING);
	}

	private BonusResponse creditBonusWithSaleCorrelationId(PendingBonus bonus) {
		String previousCorrelationId = CorrelationIdContext.getCorrelationId();
		String saleCorrelationId = bonus.saleRecord() == null
				? null
				: bonus.saleRecord().correlationId();
		if (saleCorrelationId != null && !saleCorrelationId.isBlank()) {
			CorrelationIdContext.setCorrelationId(saleCorrelationId);
		}

		try {
			return fidelityClient.creditBonus(bonus.user(), bonus.points());
		} finally {
			if (previousCorrelationId == null) {
				CorrelationIdContext.clear();
			} else {
				CorrelationIdContext.setCorrelationId(previousCorrelationId);
			}
		}
	}

	private boolean isPreDeliveryConnectionFailure(Throwable failure) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof ConnectException
					|| cause instanceof NoRouteToHostException
					|| cause instanceof UnknownHostException
					|| isConnectionRefused(cause)) {
				return true;
			}
		}
		return false;
	}

	private boolean isConnectionRefused(Throwable failure) {
		return failure instanceof SocketException
				&& "Connection refused".equalsIgnoreCase(failure.getMessage());
	}
}
