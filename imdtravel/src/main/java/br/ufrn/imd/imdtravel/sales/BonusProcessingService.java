package br.ufrn.imd.imdtravel.sales;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;

import br.ufrn.imd.imdtravel.client.FidelityClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

@Service
public class BonusProcessingService {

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
					.filter(bonus -> bonus.state() == PendingBonus.State.PENDING)
					.toList();
			List<PendingBonus> processedBonuses = new ArrayList<>(pendingBonuses.size());

			for (PendingBonus bonus : pendingBonuses) {
				processedBonuses.add(processBonusLocked(bonus.id()));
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

		try {
			fidelityClient.creditBonus(attemptedBonus.user(), attemptedBonus.points());
		} catch (ResourceAccessException exception) {
			if (isConnectionRefused(exception)) {
				return attemptedBonus;
			}
			return pendingBonusRepository.updateState(id, PendingBonus.State.UNKNOWN);
		} catch (RestClientException exception) {
			return pendingBonusRepository.updateState(id, PendingBonus.State.UNKNOWN);
		}

		return pendingBonusRepository.updateState(id, PendingBonus.State.COMPLETED);
	}

	private boolean isConnectionRefused(Throwable failure) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof ConnectException
					&& cause.getMessage() != null
					&& cause.getMessage().toLowerCase(Locale.ROOT).contains("refused")) {
				return true;
			}
		}
		return false;
	}
}
