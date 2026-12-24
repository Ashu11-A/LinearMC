import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.linear.AbstractRegionFile;
import net.linear.BufferedLinearRegionFile;
import net.linear.ChunkKey;
import net.linear.LinearRegionFile;
import net.linear.buffered.BufferedMaster;
import net.linear.buffered.BufferedSwapFile;
import net.linear.compression.Lz4SlotCodec;
import net.linear.versions.ChunkSlotTable;
import net.linear.versions.Version;
import net.linear.versions.VersionWriteParams;
import net.linear.versions.codecs.PumpkinLinear;
import net.linear.versions.codecs.V1Linear;
import net.linear.versions.codecs.V2Linear;
import net.linear.versions.codecs.V3Linear;

/** Writes and verifies the golden region fixtures with the Java linear-core. Run it through golden.sh. */
public final class Golden {
	static final int SLOTS = 1024, LEVEL = 6, EPOCH = 1_700_000_000;
	static final Map<String, Version> CODECS = Map.of("V1", V1Linear.shared(), "V2", V2Linear.shared(),
		"V3", V3Linear.shared(), "PUMPKIN", PumpkinLinear.shared());
	static final String HEADER = """
		# Expected content of every golden fixture. Tab separated; the first column is the row type.
		# content  name  index  timestamp(s)  bytes  sha256(decompressed payload)    index = x + z * 32
		# file     path  layout  grid(0 = none)  parts  content(- = no chunks)  chunks
		# absent   path  index  timestamp(s) the file really stores for a position without a chunk
		# Positions without a content or absent row have no chunk and timestamp 0.
		# parts: file = one .linear; master = .b_linear alone; swap = .b_linear.swp alone;
		#        master+swap = both, content is the expected merge (a valid swap sector wins).
		# B_LINEAR stores milliseconds: timestamp * 1000 + index % 1000. It cannot store absent timestamps.
		""";

	record Chunk(int time, int size, String sha, byte[] data) {
		Chunk(int time, byte[] data) {
			this(time, data.length, Golden.sha(data), data);
		}
	}

	record Content(String name, String region, TreeMap<Integer, Chunk> chunks, Map<Integer, Integer> absent) {
		Content(String name, String region) {
			this(name, region, new TreeMap<>(), new TreeMap<>());
		}
	}

	final Path out, work;
	final StringBuilder manifest = new StringBuilder(HEADER);
	final StringBuilder files = new StringBuilder();
	int cases;

	Golden(Path out, Path work) {
		this.out = out;
		this.work = work;
	}

	public static void main(String[] args) throws Exception {
		Golden golden = new Golden(Path.of(args[1]), Path.of(args[2]));
		if (args[0].equals("write")) golden.write(Path.of(args[3]));
		else golden.verify();
		System.exit(0); // the core may keep flush threads alive
	}

	// ---- write

	void write(Path coreTests) throws Exception {
		Content empty = new Content("empty", "r.-1.-1");
		Content one = new Content("one", "r.-1.0");
		put(one, 293, 600);
		Content sparse = new Content("sparse", "r.-3.7");
		int[][] shape = {{0, 1}, {31, 255}, {65, 3000}, {190, 70_000}, {500, 1500}, {992, 700}, {1023, 120}};
		for (int[] s : shape) put(sparse, s[0], s[1]);
		sparse.absent.put(1, EPOCH + 1_000_001);
		sparse.absent.put(433, EPOCH + 1_000_433);
		Content full = new Content("full", "r.12.-5");
		for (int i = 0; i < SLOTS; i++) put(full, i, 100 + random("full-size", i).nextInt(101));
		// Swap contents: newer payloads for the same regions, then the merge a reader must return.
		Content oneSwap = new Content("one-swap", "r.-1.0");
		put(oneSwap, 293, 450);
		Content sparseSwap = new Content("sparse-swap", "r.-3.7");
		for (int[] s : new int[][] {{0, 40}, {2, 333}, {190, 900}, {700, 210}}) put(sparseSwap, s[0], s[1]);
		Content merged = new Content("sparse-merged", "r.-3.7");
		merged.chunks.putAll(sparse.chunks);
		merged.chunks.putAll(sparseSwap.chunks);
		for (Content c : List.of(one, sparse, full, oneSwap, sparseSwap, merged)) describe(c);

		for (Content c : List.of(empty, one, sparse, full)) linear("v1", "V1", 0, c);
		for (String layout : List.of("V2", "V3")) {
			for (int grid = 1; grid <= 32; grid *= 2) {
				String dir = layout.toLowerCase() + "-g" + grid;
				for (Content c : List.of(one, sparse)) linear(dir, layout, grid, c);
				if (grid == 8) linear(dir, layout, grid, empty);
			}
		}
		linear("v3-g8", "V3", 8, full);
		for (Content c : List.of(empty, one, sparse, full)) linear("pumpkin-g2", "PUMPKIN", 2, c);
		for (Content c : List.of(one, sparse)) linear("pumpkin-g8", "PUMPKIN", 8, c);

		for (Content c : List.of(empty, one, sparse, full)) buffered("master", c, null, c);
		buffered("master-swap", one, oneSwap, oneSwap);
		buffered("master-swap", sparse, sparseSwap, merged);
		for (Content c : List.of(oneSwap, sparseSwap)) buffered("swap", null, c, c);

		real(coreTests);
		Files.writeString(out.resolve("manifest.tsv"), manifest.append(files));
	}

	/** Upstream writer output kept as base64 in the core tests. Payloads are the ones asserted there, and so are the Pumpkin times;
	 * the V2 and V3 times are the literal bytes 65 53 F1 00 to 02 in the uncompressed start of their zstd frames. */
	void real(Path tests) throws Exception {
		Content v2 = new Content("real-v2", "r.0.0"), v3 = new Content("real-v3", "r.1.0");
		byte[] first = "golden-divine-v2-chunk".repeat(16).getBytes(StandardCharsets.UTF_8);
		v2.chunks.put(65, new Chunk(EPOCH, first));
		v2.chunks.put(1022, new Chunk(EPOCH + 1, "golden-divine-v2-other".repeat(16).getBytes(StandardCharsets.UTF_8)));
		v3.chunks.put(229, new Chunk(EPOCH + 2, first));
		Content pumpkin = new Content("real-pumpkin", "r.0.0");
		String test = Files.readString(tests.resolve("PumpkinLinearTest.java"));
		Matcher slot = Pattern.compile("assertRealSlot\\(table, (\\d+), (\\d+),\\s*\"(\\w{64})\", ([\\d_]+)\\)").matcher(test);
		while (slot.find()) pumpkin.chunks.put(Integer.valueOf(slot.group(1)), new Chunk(
			Integer.parseInt(slot.group(4).replace("_", "")), Integer.parseInt(slot.group(2)), slot.group(3), null));
		if (pumpkin.chunks.size() != 5) throw new IOException("Expected 5 Pumpkin slots, got " + pumpkin.chunks.keySet());
		for (Content c : List.of(v2, v3, pumpkin)) describe(c);
		String divine = Files.readString(tests.resolve("LinearBucketReaderTest.java"));
		save("real-v2/r.0.0.linear", base64(divine, "GOLDEN_V2"), "V2", 8, "file", v2);
		save("real-v3/r.1.0.linear", base64(divine, "GOLDEN_V3"), "V3", 8, "file", v3);
		save("real-pumpkin/r.0.0.linear", base64(test, "GOLDEN_PUMPKIN_REAL"), "PUMPKIN", 2, "file", pumpkin);
	}

	static byte[] base64(String source, String field) throws IOException {
		Matcher m = Pattern.compile("String " + field + " =\\s*\"([^\"]+)\"").matcher(source);
		if (!m.find()) throw new IOException("Missing " + field);
		return Base64.getDecoder().decode(m.group(1));
	}

	void linear(String dir, String layout, int grid, Content c) throws IOException {
		ChunkSlotTable table = new ChunkSlotTable();
		long newest = 0;
		for (var e : c.chunks.entrySet()) {
			int i = e.getKey();
			table.lz4Payloads[i] = Lz4SlotCodec.pack(ByteBuffer.wrap(e.getValue().data));
			table.uncompressedSize[i] = e.getValue().size;
			table.timestamps[i] = e.getValue().time;
			newest = Math.max(newest, e.getValue().time);
		}
		c.absent.forEach((i, time) -> table.timestamps[i] = time);
		String[] xz = c.region.split("\\.");
		String path = dir + "/" + c.region + ".linear";
		save(path, bytes(CODECS.get(layout).flush(table, new VersionWriteParams(LEVEL, grid,
			Integer.parseInt(xz[1]), Integer.parseInt(xz[2]), newest, 0, 0))), layout, grid, "file", c);
		// V2 and V3 omit a bucket without chunks, and its timestamps with it.
		c.absent.forEach((i, time) -> files.append(row("absent", path, i,
			!layout.startsWith("V") || grid == 0 || c.chunks.keySet().stream().anyMatch(k -> bucket(k, grid) == bucket(i, grid)) ? time : 0)));
	}

	static int bucket(int index, int grid) {
		int cell = 32 / grid;
		return index % 32 / cell * grid + index / 32 / cell;
	}

	void buffered(String parts, Content master, Content swap, Content expected) throws IOException {
		String path = "blinear-" + parts + "/" + expected.region + ".b_linear";
		if (master != null) save(path, master(master), "B_LINEAR", 0, parts.replace('-', '+'), expected);
		if (swap == null) return;
		byte[] raw = swap(swap);
		if (master == null) save(path + ".swp", raw, "B_LINEAR", 0, parts, expected);
		else Files.write(out.resolve(path + ".swp"), raw);
	}

	/** The core stamps writes with the clock, so the input goes in as a swap with fixed times and the core flushes it. */
	byte[] master(Content c) throws IOException {
		Path file = scratch(c.region + ".b_linear");
		if (!c.chunks.isEmpty()) {
			long[] offset = new long[SLOTS], length = new long[SLOTS];
			boolean[] live = new boolean[SLOTS];
			long end = BufferedSwapFile.SWAP_HEADER_SIZE;
			try (FileChannel channel = FileChannel.open(Path.of(file + ".swp"), java.nio.file.StandardOpenOption.CREATE_NEW,
					java.nio.file.StandardOpenOption.WRITE)) {
				for (var e : c.chunks.entrySet()) {
					int i = e.getKey();
					byte[] sector = BufferedMaster.lz4Outer(BufferedMaster.encodeInner(e.getValue().data,
						millis(e.getValue().time, i), BufferedSwapFile.DEFAULT_SEED));
					channel.write(ByteBuffer.wrap(sector), end);
					offset[i] = end;
					length[i] = sector.length;
					live[i] = true;
					end += sector.length;
				}
				BufferedSwapFile.writeSwapHeadersLocked(channel, end, BufferedSwapFile.DEFAULT_SEED, offset, length, live, true);
			}
		}
		try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, LEVEL)) {
			if (c.chunks.isEmpty()) region.clear(ChunkKey.of(0, 0)); // marks it dirty, so an empty master is written
			region.flush();
			return Files.readAllBytes(file);
		}
	}

	/** Opening a master without a swap makes the core write a complete swap, original times included. */
	byte[] swap(Content c) throws IOException {
		byte[] master = master(c);
		Path file = scratch(c.region + ".b_linear");
		Files.write(file, master);
		try (BufferedLinearRegionFile region = new BufferedLinearRegionFile(file, LEVEL)) {
			return Files.readAllBytes(Path.of(file + ".swp"));
		}
	}

	void save(String path, byte[] raw, String layout, int grid, String parts, Content c) throws IOException {
		Path file = out.resolve(path);
		Files.createDirectories(file.getParent());
		Files.write(file, raw);
		files.append(row("file", path, layout, grid, parts, c.chunks.isEmpty() ? "-" : c.name, c.chunks.size()));
	}

	void describe(Content c) {
		c.chunks.forEach((i, chunk) -> manifest.append(row("content", c.name, i, chunk.time, chunk.size, chunk.sha)));
	}

	/** 3000 is incompressible, 70000 crosses the 64 KiB LZ4 window, the rest is text-like. */
	static void put(Content c, int index, int size) {
		Random random = random(c.name, index);
		byte[] data = new byte[size];
		if (size == 3000) random.nextBytes(data);
		else for (int i = 0; i < size; i++) data[i] = size == 70_000 && i >= 64 ? data[i - 64] : (byte) ('a' + random.nextInt(16));
		c.chunks.put(index, new Chunk(EPOCH + (c.name.endsWith("swap") ? 500_000 : 0) + index * 7, data));
	}

	static Random random(String name, int index) {
		return new Random(name.hashCode() * 31L + index);
	}

	// ---- verify

	void verify() throws Exception {
		Map<String, Map<Integer, String[]>> contents = new HashMap<>(Map.of("-", Map.of()));
		Map<String, Map<Integer, Integer>> absent = new HashMap<>();
		List<String[]> rows = new ArrayList<>();
		for (String line : Files.readAllLines(out.resolve("manifest.tsv"))) {
			if (line.startsWith("#")) continue;
			String[] f = line.split("\t");
			switch (f[0]) {
				case "content" -> contents.computeIfAbsent(f[1], k -> new HashMap<>()).put(Integer.valueOf(f[2]), f);
				case "absent" -> absent.computeIfAbsent(f[1], k -> new HashMap<>()).put(Integer.valueOf(f[2]), Integer.valueOf(f[3]));
				case "file" -> rows.add(f);
				default -> throw new IOException("Unknown row " + line);
			}
		}
		Set<String> known = new HashSet<>(Set.of("manifest.tsv", "SHA256SUMS"));
		int chunks = 0, times = 0, empties = 0;
		for (String[] f : rows) {
			String path = f[1], parts = f[4];
			boolean buffered = f[2].equals("B_LINEAR");
			Map<Integer, String[]> want = contents.get(f[5]);
			check(want.size() == Integer.parseInt(f[6]), path, "chunk count in manifest");
			known.add(path);
			// Opening a region may change files on disk, so only copies are opened.
			Path copy = scratch(Path.of(path).getFileName().toString());
			Files.copy(out.resolve(path), copy);
			Path file = parts.equals("swap") ? copy.resolveSibling(copy.getFileName().toString().replace(".swp", "")) : copy;
			if (parts.equals("master+swap")) {
				known.add(path + ".swp");
				Files.copy(out.resolve(path + ".swp"), Path.of(file + ".swp"));
			}
			long[] stored = new long[SLOTS];
			try (AbstractRegionFile region = buffered ? new BufferedLinearRegionFile(file, LEVEL) : new LinearRegionFile(file, LEVEL)) {
				if (region instanceof LinearRegionFile linear) {
					check(linear.linear$detectedFormat().name().equals(f[2]), path, "layout");
					check(linear.linear$detectedGrid() == Integer.parseInt(f[3]), path, "grid");
					ChunkSlotTable table = new ChunkSlotTable();
					CODECS.get(f[2]).parse(ByteBuffer.wrap(Files.readAllBytes(copy)), table);
					for (int i = 0; i < SLOTS; i++) stored[i] = table.timestamps[i];
				} else stored = swapTimes(Path.of(file + ".swp"));
				for (int i = 0; i < SLOTS; i++) {
					String[] chunk = want.get(i);
					try (var in = region.getChunkDataInputStream(ChunkKey.of(i % 32, i / 32))) {
						check((in != null) == (chunk != null), path, "presence of " + i);
						if (chunk != null) {
							byte[] data = in.readAllBytes();
							check(data.length == Integer.parseInt(chunk[4]) && sha(data).equals(chunk[5]), path, "payload of " + i);
							chunks++;
						}
					}
					long time = chunk != null ? Integer.parseInt(chunk[3]) : absent.getOrDefault(path, Map.of()).getOrDefault(i, 0);
					check(stored[i] == (buffered && chunk != null ? millis(time, i) : time), path, "timestamp of " + i + ": " + stored[i]);
					if (chunk != null) times++;
					else if (!buffered) empties++;
				}
			}
		}
		try (var walk = Files.walk(out)) {
			for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator)
				check(known.contains(out.relativize(p).toString()), p.toString(), "not in the manifest");
		}
		System.out.printf("OK: %d regions in %d files, %d chunk payloads, %d chunk timestamps, %d timestamps of positions without a chunk%n",
			rows.size(), known.size() - 2, chunks, times, empties);
	}

	static long[] swapTimes(Path swap) throws IOException {
		long[] offset = new long[SLOTS], length = new long[SLOTS], times = new long[SLOTS];
		boolean[] live = new boolean[SLOTS];
		try (FileChannel channel = FileChannel.open(swap)) {
			BufferedSwapFile.readSwapHeaders(channel, swap, offset, length, live, new int[1]);
		}
		byte[] raw = Files.readAllBytes(swap);
		for (int i = 0; i < SLOTS; i++) {
			if (live[i]) times[i] = BufferedMaster.envelopeTimestamp(BufferedMaster.decodeOuterToEnvelope(
				java.util.Arrays.copyOfRange(raw, (int) offset[i], (int) (offset[i] + length[i])), i, swap));
		}
		return times;
	}

	static void check(boolean ok, String path, String what) throws IOException {
		if (!ok) throw new IOException("MISMATCH " + path + ": " + what);
	}

	// ---- shared

	Path scratch(String name) throws IOException {
		return Files.createDirectories(work.resolve(String.valueOf(cases++))).resolve(name);
	}

	static long millis(long seconds, int index) {
		return seconds * 1000 + index % 1000;
	}

	static byte[] bytes(ByteBuffer buffer) {
		byte[] raw = new byte[buffer.remaining()];
		buffer.get(raw);
		return raw;
	}

	static String row(Object... cells) {
		return String.join("\t", java.util.Arrays.stream(cells).map(String::valueOf).toList()) + "\n";
	}

	static String sha(byte[] data) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
