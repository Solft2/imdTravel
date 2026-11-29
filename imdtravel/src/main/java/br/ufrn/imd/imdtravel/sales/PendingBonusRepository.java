package br.ufrn.imd.imdtravel.sales;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class PendingBonusRepository {

	private static final ConcurrentMap<Path, Object> FILE_LOCKS = new ConcurrentHashMap<>();
	private static final byte LINE_FEED = (byte) '\n';

	private final Path outboxFile;
	private final JsonMapper jsonMapper;
	private final Object fileLock;

	public PendingBonusRepository(
			JsonMapper jsonMapper,
			@Value("${SALES_DIR:./data}") String salesDirectory) throws IOException {
		this.jsonMapper = jsonMapper;
		Path directory = Path.of(salesDirectory).toAbsolutePath().normalize();
		Files.createDirectories(directory);
		this.outboxFile = directory.resolve("bonus-outbox.jsonl");
		this.fileLock = FILE_LOCKS.computeIfAbsent(outboxFile, ignored -> new Object());
	}

	public void register(PendingBonus bonus) throws IOException {
		Objects.requireNonNull(bonus, "Bonus must not be null.");
		if (bonus.state() != PendingBonus.State.PENDING) {
			throw new IllegalArgumentException("Only pending bonuses can be registered.");
		}

		synchronized (fileLock) {
			Map<String, PendingBonus> bonuses = readLatestLocked();
			if (bonuses.containsKey(bonus.id())) {
				throw new IllegalStateException("Bonus ID already exists: " + bonus.id());
			}
			if (findByTransactionId(bonuses, bonus.transactionId()) != null) {
				throw new IllegalStateException(
						"A bonus already exists for transaction: " + bonus.transactionId());
			}
			appendDurably(bonus);
		}
	}

	public PendingBonus registerForTransaction(
			String transactionId,
			String user,
			int points) throws IOException {
		return registerForTransaction(transactionId, user, points, null);
	}

	public PendingBonus registerForTransaction(SaleRecord saleRecord, int points) throws IOException {
		Objects.requireNonNull(saleRecord, "Sale record must not be null.");
		return registerForTransaction(
				saleRecord.transactionId(),
				saleRecord.user(),
				points,
				saleRecord);
	}

	private PendingBonus registerForTransaction(
			String transactionId,
			String user,
			int points,
			SaleRecord saleRecord) throws IOException {
		PendingBonus newBonus = saleRecord == null
				? PendingBonus.pending(transactionId, user, points)
				: PendingBonus.pending(saleRecord, points);

		synchronized (fileLock) {
			Map<String, PendingBonus> bonuses = readLatestLocked();
			PendingBonus existing = findByTransactionId(bonuses, transactionId);
			if (existing != null) {
				if (!existing.user().equals(user) || existing.points() != points) {
					throw new IllegalStateException(
							"Bonus details differ for transaction: " + transactionId);
				}
				if (saleRecord != null) {
					if (existing.saleRecord() == null) {
						PendingBonus updated = existing.withSaleRecord(saleRecord);
						appendDurably(updated);
						return updated;
					}
					if (!sameSale(existing.saleRecord(), saleRecord)) {
						throw new IllegalStateException(
								"Sale details differ for transaction: " + transactionId);
					}
				}
				return existing;
			}
			appendDurably(newBonus);
			return newBonus;
		}
	}

	private boolean sameSale(SaleRecord first, SaleRecord second) {
		return Objects.equals(first.transactionId(), second.transactionId())
				&& Objects.equals(first.flight(), second.flight())
				&& Objects.equals(first.day(), second.day())
				&& Objects.equals(first.user(), second.user())
				&& Objects.equals(first.valueUSD(), second.valueUSD())
				&& Objects.equals(first.valueBRL(), second.valueBRL());
	}

	public List<PendingBonus> findAll() throws IOException {
		synchronized (fileLock) {
			return List.copyOf(new ArrayList<>(readLatestLocked().values()));
		}
	}

	public Optional<PendingBonus> findById(String id) throws IOException {
		Objects.requireNonNull(id, "Bonus ID must not be null.");
		synchronized (fileLock) {
			return Optional.ofNullable(readLatestLocked().get(id));
		}
	}

	public PendingBonus updateState(String id, PendingBonus.State state) throws IOException {
		Objects.requireNonNull(id, "Bonus ID must not be null.");
		Objects.requireNonNull(state, "Bonus state must not be null.");

		synchronized (fileLock) {
			PendingBonus current = readLatestLocked().get(id);
			if (current == null) {
				throw new NoSuchElementException("Bonus ID does not exist: " + id);
			}
			if (current.state() == state) {
				return current;
			}

			PendingBonus updated = current.withState(state);
			appendDurably(updated);
			return updated;
		}
	}

	public PendingBonus recordAttempt(String id, Instant attemptedAt) throws IOException {
		Objects.requireNonNull(id, "Bonus ID must not be null.");
		Objects.requireNonNull(attemptedAt, "Attempt time must not be null.");

		synchronized (fileLock) {
			PendingBonus current = readLatestLocked().get(id);
			if (current == null) {
				throw new NoSuchElementException("Bonus ID does not exist: " + id);
			}

			PendingBonus updated = current.recordAttempt(attemptedAt);
			appendDurably(updated);
			return updated;
		}
	}

	private PendingBonus findByTransactionId(
			Map<String, PendingBonus> bonuses,
			String transactionId) {
		PendingBonus matchingBonus = null;
		for (PendingBonus bonus : bonuses.values()) {
			if (bonus.transactionId().equals(transactionId)) {
				if (matchingBonus != null) {
					throw new IllegalStateException(
							"Multiple bonuses exist for transaction: " + transactionId);
				}
				matchingBonus = bonus;
			}
		}
		return matchingBonus;
	}

	private LinkedHashMap<String, PendingBonus> readLatestLocked() throws IOException {
		LinkedHashMap<String, PendingBonus> bonuses = new LinkedHashMap<>();
		if (!Files.exists(outboxFile)) {
			return bonuses;
		}

		byte[] contents = Files.readAllBytes(outboxFile);
		int lineStart = 0;
		int lastCompleteLineEnd = 0;

		for (int index = 0; index < contents.length; index++) {
			if (contents[index] == LINE_FEED) {
				readRecord(contents, lineStart, index, bonuses, index + 1);
				lineStart = index + 1;
				lastCompleteLineEnd = lineStart;
			}
		}

		if (lineStart < contents.length) {
			try {
				readRecord(contents, lineStart, contents.length, bonuses, contents.length);
			} catch (IOException | RuntimeException exception) {
				truncateIncompleteTail(lastCompleteLineEnd);
			}
		}

		return bonuses;
	}

	private void readRecord(
			byte[] contents,
			int start,
			int end,
			Map<String, PendingBonus> bonuses,
			int recordEnd) throws IOException {
		String line = decode(contents, start, end);
		if (line.isBlank()) {
			return;
		}

		try {
			PendingBonus bonus = jsonMapper.readValue(line, PendingBonus.class);
			if (bonus == null) {
				throw new IOException("Outbox record must not be null.");
			}
			bonuses.put(bonus.id(), bonus);
		} catch (IOException | RuntimeException exception) {
			throw new IOException("Invalid complete outbox record ending at byte " + recordEnd + ".", exception);
		}
	}

	private String decode(byte[] contents, int start, int end) throws CharacterCodingException {
		return StandardCharsets.UTF_8.newDecoder()
				.onMalformedInput(CodingErrorAction.REPORT)
				.onUnmappableCharacter(CodingErrorAction.REPORT)
				.decode(ByteBuffer.wrap(contents, start, end - start))
				.toString();
	}

	private void truncateIncompleteTail(long validLength) throws IOException {
		try (FileChannel channel = FileChannel.open(outboxFile, StandardOpenOption.WRITE)) {
			channel.truncate(validLength);
			channel.force(true);
		}
	}

	private void appendDurably(PendingBonus bonus) throws IOException {
		byte[] serialized = jsonMapper.writeValueAsBytes(bonus);
		try (FileChannel channel = FileChannel.open(
				outboxFile,
				StandardOpenOption.CREATE,
				StandardOpenOption.READ,
				StandardOpenOption.WRITE)) {
			long size = channel.size();
			if (size > 0) {
				ByteBuffer lastByte = ByteBuffer.allocate(1);
				channel.position(size - 1);
				while (lastByte.hasRemaining()) {
					if (channel.read(lastByte) < 0) {
						throw new IOException("Could not read the end of the bonus outbox.");
					}
				}
				if (lastByte.get(0) != LINE_FEED) {
					channel.position(size);
					writeFully(channel, ByteBuffer.wrap(new byte[] { LINE_FEED }));
				}
			}

			channel.position(channel.size());
			writeFully(channel, ByteBuffer.wrap(serialized));
			writeFully(channel, ByteBuffer.wrap(new byte[] { LINE_FEED }));
			channel.force(true);
		}
	}

	private void writeFully(FileChannel channel, ByteBuffer buffer) throws IOException {
		while (buffer.hasRemaining()) {
			channel.write(buffer);
		}
	}
}
