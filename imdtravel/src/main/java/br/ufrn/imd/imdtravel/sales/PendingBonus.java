package br.ufrn.imd.imdtravel.sales;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record PendingBonus(
		String id,
		String transactionId,
		String user,
		int points,
		State state,
		int attempts,
		Instant lastAttemptAt,
		SaleRecord saleRecord) {

	public PendingBonus {
		if (id == null || id.isBlank()) {
			throw new IllegalArgumentException("Bonus ID must not be blank.");
		}
		if (transactionId == null || transactionId.isBlank()) {
			throw new IllegalArgumentException("Transaction ID must not be blank.");
		}
		if (user == null || user.isBlank()) {
			throw new IllegalArgumentException("User must not be blank.");
		}
		if (points < 0) {
			throw new IllegalArgumentException("Bonus points must not be negative.");
		}
		Objects.requireNonNull(state, "Bonus state must not be null.");
		if (attempts < 0) {
			throw new IllegalArgumentException("Attempt count must not be negative.");
		}
	}

	public PendingBonus(
			String id,
			String transactionId,
			String user,
			int points,
			State state) {
		this(id, transactionId, user, points, state, 0, null, null);
	}

	public PendingBonus(
			String id,
			String transactionId,
			String user,
			int points,
			State state,
			int attempts,
			Instant lastAttemptAt) {
		this(id, transactionId, user, points, state, attempts, lastAttemptAt, null);
	}

	public static PendingBonus pending(String transactionId, String user, int points) {
		return new PendingBonus(
				UUID.randomUUID().toString(),
				transactionId,
				user,
				points,
				State.PENDING);
	}

	public static PendingBonus pending(SaleRecord saleRecord, int points) {
		Objects.requireNonNull(saleRecord, "Sale record must not be null.");
		return new PendingBonus(
				UUID.randomUUID().toString(),
				saleRecord.transactionId(),
				saleRecord.user(),
				points,
				State.PENDING,
				0,
				null,
				saleRecord);
	}

	public PendingBonus withState(State newState) {
		return new PendingBonus(
				id,
				transactionId,
				user,
				points,
				newState,
				attempts,
				lastAttemptAt,
				saleRecord);
	}

	public PendingBonus withSaleRecord(SaleRecord newSaleRecord) {
		return new PendingBonus(
				id,
				transactionId,
				user,
				points,
				state,
				attempts,
				lastAttemptAt,
				Objects.requireNonNull(newSaleRecord, "Sale record must not be null."));
	}

	public PendingBonus recordAttempt(Instant attemptedAt) {
		return new PendingBonus(
				id,
				transactionId,
				user,
				points,
				state,
				Math.incrementExact(attempts),
				Objects.requireNonNull(attemptedAt, "Attempt time must not be null."),
				saleRecord);
	}

	public enum State {
		PENDING,
		COMPLETED,
		RECONCILING,
		UNKNOWN
	}
}
