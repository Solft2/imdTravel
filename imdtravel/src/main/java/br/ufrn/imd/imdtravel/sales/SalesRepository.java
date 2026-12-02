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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class SalesRepository {

	private final Path salesDirectory;
	private final Path salesFile;
	private final JsonMapper jsonMapper;

	public SalesRepository(JsonMapper jsonMapper, String salesDirectory) throws IOException {
		this(jsonMapper, salesDirectory, null);
	}

	@Autowired
	public SalesRepository(
			JsonMapper jsonMapper,
			@Value("${SALES_DIR:./data}") String salesDirectory,
			PendingBonusRepository pendingBonusRepository) throws IOException {
		this.jsonMapper = jsonMapper;
		this.salesDirectory = Path.of(salesDirectory).toAbsolutePath().normalize();
		Files.createDirectories(this.salesDirectory);
		this.salesFile = this.salesDirectory.resolve("sales.jsonl");

		if (pendingBonusRepository != null) {
			for (PendingBonus bonus : pendingBonusRepository.findAll()) {
				if (bonus.saleRecord() != null) {
					add(bonus.saleRecord());
				}
			}
		}
	}

	public synchronized void add(SaleRecord sale) throws IOException {
		boolean alreadyRecorded = findAll().stream()
				.anyMatch(existing -> Objects.equals(existing.transactionId(), sale.transactionId()));
		if (alreadyRecorded) {
			return;
		}

		appendDurably(sale);
	}

	public synchronized List<SaleRecord> findAll() throws IOException {
		if (!Files.exists(salesFile)) {
			return List.of();
		}

		List<SaleRecord> sales = new ArrayList<>();
		byte[] contents = Files.readAllBytes(salesFile);
		int lineStart = 0;
		int lastCompleteLineEnd = 0;

		for (int index = 0; index < contents.length; index++) {
			if (contents[index] == '\n') {
				readRecord(contents, lineStart, index, sales, index + 1);
				lineStart = index + 1;
				lastCompleteLineEnd = lineStart;
			}
		}

		if (lineStart < contents.length) {
			try {
				readRecord(contents, lineStart, contents.length, sales, contents.length);
			} catch (IOException | RuntimeException exception) {
				truncateIncompleteTail(lastCompleteLineEnd);
			}
		}

		return List.copyOf(sales);
	}

	public boolean isAvailable() {
		return Files.isDirectory(salesDirectory) && Files.isWritable(salesDirectory);
	}

	private void readRecord(
			byte[] contents,
			int start,
			int end,
			List<SaleRecord> sales,
			int recordEnd) throws IOException {
		String line;
		try {
			line = StandardCharsets.UTF_8.newDecoder()
					.onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT)
					.decode(ByteBuffer.wrap(contents, start, end - start))
					.toString();
		} catch (CharacterCodingException exception) {
			throw new IOException("Invalid sales record ending at byte " + recordEnd + ".", exception);
		}
		if (line.isBlank()) {
			return;
		}

		try {
			SaleRecord sale = jsonMapper.readValue(line, SaleRecord.class);
			if (sale == null) {
				throw new IOException("Sales record must not be null.");
			}
			sales.add(sale);
		} catch (IOException | RuntimeException exception) {
			throw new IOException("Invalid sales record ending at byte " + recordEnd + ".", exception);
		}
	}

	private void truncateIncompleteTail(long validLength) throws IOException {
		try (FileChannel channel = FileChannel.open(salesFile, StandardOpenOption.WRITE)) {
			channel.truncate(validLength);
			channel.force(true);
		}
	}

	private void appendDurably(SaleRecord sale) throws IOException {
		byte[] serialized = jsonMapper.writeValueAsBytes(sale);
		try (FileChannel channel = FileChannel.open(
				salesFile,
				StandardOpenOption.CREATE,
				StandardOpenOption.READ,
				StandardOpenOption.WRITE)) {
			long size = channel.size();
			if (size > 0) {
				ByteBuffer lastByte = ByteBuffer.allocate(1);
				channel.position(size - 1);
				while (lastByte.hasRemaining()) {
					if (channel.read(lastByte) < 0) {
						throw new IOException("Could not read the end of the sales file.");
					}
				}
				if (lastByte.get(0) != '\n') {
					channel.position(size);
					writeFully(channel, ByteBuffer.wrap(new byte[] { '\n' }));
				}
			}

			channel.position(channel.size());
			writeFully(channel, ByteBuffer.wrap(serialized));
			writeFully(channel, ByteBuffer.wrap(new byte[] { '\n' }));
			channel.force(true);
		}
	}

	private void writeFully(FileChannel channel, ByteBuffer buffer) throws IOException {
		while (buffer.hasRemaining()) {
			channel.write(buffer);
		}
	}
}
