package br.ufrn.imd.imdtravel.sales;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class BonusProcessingScheduler {

	private static final Logger logger = LoggerFactory.getLogger(BonusProcessingScheduler.class);

	private final BonusProcessingService bonusProcessingService;

	public BonusProcessingScheduler(BonusProcessingService bonusProcessingService) {
		this.bonusProcessingService = bonusProcessingService;
	}

	@Scheduled(
			initialDelayString = "${bonus.processing.initial-delay-ms:0}",
			fixedDelayString = "${bonus.processing.interval-ms:30000}")
	public void processPendingBonuses() {
		try {
			bonusProcessingService.processPendingBonuses();
		} catch (IOException | RuntimeException exception) {
			logger.error("Bonus processing failed; the scheduled worker will try again later.", exception);
		}
	}
}
