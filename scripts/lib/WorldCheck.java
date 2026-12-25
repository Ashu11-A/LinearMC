import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import net.jpountz.lz4.LZ4BlockInputStream;
import net.linear.AbstractRegionFile;
import net.linear.BufferedLinearRegionFile;
import net.linear.ChunkKey;
import net.linear.LinearRegionFile;
import net.linear.versions.RegionFormatDetector;

/**
 * Decodes every stored chunk of a STOPPED world and compares marker blocks with what was placed.
 *
 * <p>usage: java WorldCheck folder markers-file|- layout|-
 * <br>markers: one "x y z block" per line, overworld. layout: the only layout allowed for the regions
 * that hold markers (ANVIL, V1, V2, V3, B_LINEAR, PUMPKIN).
 * <br>BAD lines: chunk that does not decode or sits at the wrong position, region stored twice, leftover
 * temporary or set-aside file, wrong marker. The last line is the summary. Exit 1 with any BAD line.
 * Reads copies only: opening a .b_linear creates files beside it.
 */
public final class WorldCheck {
    private static final Pattern REGION = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.(mca|linear|b_linear)");
    private static final Pattern LEFTOVER = Pattern.compile(".*\\.(tmp|wip|part)$|.*\\.corrupt-.*|r\\..*\\.linear\\..+");
    private static final List<String> listed = new ArrayList<>();
    private static int bad;

    public static void main(final String[] args) throws Exception {
        final Path root = Path.of(args[0]).toRealPath();
        final Map<Long, List<String[]>> markers = new HashMap<>();
        int total = 0;
        if (!args[1].equals("-")) {
            for (final String line : Files.readAllLines(Path.of(args[1]))) {
                final String[] m = line.trim().split("\\s+");
                if (m.length != 4) throw new IOException("bad marker line: " + line);
                markers.computeIfAbsent(key(Integer.parseInt(m[0]) >> 4, Integer.parseInt(m[2]) >> 4), k -> new ArrayList<>()).add(m);
                total++;
            }
        }
        final Map<String, Path> regions = new TreeMap<>(); // folder/r.x.z -> file
        final List<Path> files;
        try (Stream<Path> walk = Files.walk(root)) {
            files = walk.filter(Files::isRegularFile).sorted().toList();
        }
        for (final Path file : files) {
            final String name = file.getFileName().toString();
            final String folder = file.getParent().getFileName().toString();
            if (file.toString().contains("linear-conflicts")) bad("set aside: " + root.relativize(file));
            if (!folder.equals("region") && !folder.equals("entities") && !folder.equals("poi")) continue;
            // A swap file whose master is gone still holds chunks.
            final boolean orphan = name.endsWith(".b_linear.swp") && !Files.exists(file.resolveSibling(name.replace(".swp", "")));
            final Matcher m = REGION.matcher(orphan ? name.replace(".swp", "") : name);
            if (m.matches()) {
                final Path old = regions.put(file.getParent() + "/r." + m.group(1) + "." + m.group(2), file.resolveSibling(m.group()));
                if (old != null) bad("stored twice: " + root.relativize(old) + " and " + name);
            } else if (LEFTOVER.matcher(name).matches()) {
                bad("leftover file: " + root.relativize(file));
            }
        }
        final Map<String, Integer> layouts = new TreeMap<>();
        final Map<String, Integer> chunks = new TreeMap<>();
        final Path work = Files.createTempDirectory(Path.of("").toAbsolutePath(), "world-check");
        int found = 0;
        for (final Map.Entry<String, Path> entry : regions.entrySet()) {
            final Path file = entry.getValue();
            final String kind = file.getParent().getFileName().toString();
            final Matcher m = REGION.matcher(file.getFileName().toString());
            m.matches();
            final int rx = Integer.parseInt(m.group(1)), rz = Integer.parseInt(m.group(2));
            final Path above = file.getParent().getParent();
            final boolean overworld = kind.equals("region") && (above.endsWith("overworld") || !(above + "/").matches(".*/(dimensions|DIM-?1)/.*"));
            boolean marked = false;
            String layout = "?";
            try (Region region = open(file, work, m.group(3), rx, rz)) {
                layout = region.layout();
                for (int i = 0; i < 1024; i++) {
                    final int x = rx * 32 + i % 32, z = rz * 32 + i / 32;
                    Map<?, ?> chunk = null;
                    try {
                        final byte[] raw = region.read(x, z);
                        if (raw == null) continue;
                        chunk = nbt(raw);
                        chunks.merge(kind, 1, Integer::sum);
                        listed.add(root.relativize(file.getParent()) + " " + x + " " + z + " " + Integer.toHexString(java.util.Arrays.hashCode(raw)) + " " + raw.length);
                        if (kind.equals("entities")) entities((List<?>) chunk.get("Entities"), root.relativize(file.getParent()) + " " + x + " " + z);
                        checkPosition(kind, chunk, x, z);
                    } catch (final Exception e) {
                        bad(kind + " chunk " + x + "," + z + " in " + file.getFileName() + ": " + e);
                    }
                    if (chunk == null || !overworld) continue;
                    final List<String[]> here = markers.remove(key(x, z));
                    if (here == null) continue;
                    marked = true;
                    for (final String[] want : here) {
                        String got;
                        try {
                            got = block(chunk, Integer.parseInt(want[0]), Integer.parseInt(want[1]), Integer.parseInt(want[2]));
                        } catch (final RuntimeException e) {
                            got = e.toString();
                        }
                        if (got.equals("minecraft:" + want[3])) found++;
                        else bad("marker " + String.join(" ", want) + " (chunk " + x + "," + z + "): stored " + got);
                    }
                }
            } catch (final Exception e) {
                bad(root.relativize(file) + ": " + e);
            }
            layouts.merge(kind + "/" + layout, 1, Integer::sum);
            if (marked && !args[2].equals("-") && !layout.equals(args[2])) bad(root.relativize(file) + " is " + layout + ", want " + args[2]);
        }
        for (final List<String[]> lost : markers.values()) {
            for (final String[] m : lost) bad("marker " + String.join(" ", m) + ": chunk not stored");
        }
        clear(work);
        Files.delete(work);
        if (System.getProperty("list") != null) Files.write(Path.of(System.getProperty("list")), listed); // -Dlist=file: every stored chunk
        System.out.println("markers=" + found + "/" + total + " chunks=" + chunks + " files=" + layouts + " bad=" + bad);
        System.exit(bad == 0 ? 0 : 1);
    }

    /** Lists every entity with its passengers as "ENTITY uuid type folder x z". */
    private static void entities(final List<?> all, final String where) {
        if (all == null) return;
        for (final Object o : all) {
            final Map<?, ?> entity = (Map<?, ?>) o;
            listed.add("ENTITY " + java.util.Arrays.toString((int[]) entity.get("UUID")).replace(" ", "") + " " + entity.get("id") + " " + where
                + (entity.get("Item") instanceof final Map<?, ?> item ? " " + item.get("id") + "*" + item.get("count") + " age=" + entity.get("Age") : ""));
            entities((List<?>) entity.get("Passengers"), where);
        }
    }

    private static void bad(final String what) {
        bad++;
        System.out.println("BAD " + what);
    }

    private static long key(final int x, final int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    private static void checkPosition(final String kind, final Map<?, ?> chunk, final int x, final int z) throws IOException {
        Object px = chunk.get("xPos"), pz = chunk.get("zPos");
        if (kind.equals("entities")) {
            final int[] p = (int[]) chunk.get("Position");
            px = p == null ? null : p[0];
            pz = p == null ? null : p[1];
        }
        if (!kind.equals("poi") && !(Integer.valueOf(x).equals(px) && Integer.valueOf(z).equals(pz))) throw new IOException("holds chunk " + px + "," + pz);
    }

    private static String block(final Map<?, ?> chunk, final int x, final int y, final int z) {
        for (final Object o : (List<?>) chunk.get("sections")) {
            final Map<?, ?> section = (Map<?, ?>) o;
            if (((Number) section.get("Y")).intValue() != y >> 4 || !section.containsKey("block_states")) continue;
            final Map<?, ?> states = (Map<?, ?>) section.get("block_states");
            final List<?> palette = (List<?>) states.get("palette");
            int index = 0;
            if (palette.size() > 1) {
                final int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1)), per = 64 / bits;
                final int n = (y & 15) << 8 | (z & 15) << 4 | x & 15;
                index = (int) (((long[]) states.get("data"))[n / per] >>> n % per * bits & (1L << bits) - 1);
            }
            final Object state = palette.get(index);
            if (!(state instanceof final Map<?, ?> map)) return state.toString();
            return String.valueOf(map.containsKey("Name") ? map.get("Name") : map.get(""));
        }
        return "no section";
    }

    private interface Region extends AutoCloseable {
        /** Uncompressed NBT, or null when the chunk is not stored. */
        byte[] read(int x, int z) throws IOException;

        String layout();

        @Override
        void close() throws IOException;
    }

    private static Region open(final Path file, final Path work, final String extension, final int rx, final int rz) throws IOException {
        if (extension.equals("mca")) return new Anvil(file, Files.readAllBytes(file));
        clear(work); // a region that failed to open leaves its copy
        final Path copy = work.resolve(file.getFileName());
        if (Files.exists(file)) Files.copy(file, copy, StandardCopyOption.REPLACE_EXISTING);
        final Path swap = file.resolveSibling(file.getFileName() + ".swp");
        if (Files.exists(swap)) Files.copy(swap, work.resolve(swap.getFileName()), StandardCopyOption.REPLACE_EXISTING);
        final boolean buffered = extension.equals("b_linear");
        final String layout = buffered ? "B_LINEAR" : RegionFormatDetector.shared().detect(ByteBuffer.wrap(Files.readAllBytes(copy)), rx, rz).name();
        final AbstractRegionFile region = buffered ? new BufferedLinearRegionFile(copy, 1) : new LinearRegionFile(copy, 1);
        return new Region() {
            @Override
            public byte[] read(final int x, final int z) throws IOException {
                final long key = ChunkKey.of(x, z);
                if (!region.hasChunk(key)) return null;
                try (DataInputStream in = region.getChunkDataInputStream(key)) {
                    if (in == null) throw new IOException("listed, but has no data");
                    return in.readAllBytes();
                }
            }

            @Override
            public String layout() {
                return layout;
            }

            @Override
            public void close() throws IOException {
                region.close();
                clear(work);
            }
        };
    }

    private static void clear(final Path folder) throws IOException {
        try (Stream<Path> left = Files.walk(folder)) { // the reader may add a linear-conflicts folder
            for (final Path p : left.sorted(Comparator.reverseOrder()).toList()) if (!p.equals(folder)) Files.delete(p);
        }
    }

    private record Anvil(Path file, byte[] image) implements Region {
        @Override
        public byte[] read(final int x, final int z) throws IOException {
            if (this.image.length < 8192) return null;
            final ByteBuffer in = ByteBuffer.wrap(this.image);
            final int location = in.getInt(((x & 31) + (z & 31) * 32) * 4);
            if (location == 0) return null;
            final int at = (location >>> 8) * 4096, length = in.getInt(at), type = in.get(at + 4);
            final byte[] data;
            if ((type & 0x80) != 0) {
                data = Files.readAllBytes(this.file.resolveSibling("c." + x + "." + z + ".mcc"));
            } else {
                data = new byte[length - 1];
                in.get(at + 5, data);
            }
            final InputStream raw = new ByteArrayInputStream(data);
            try (InputStream chunk = switch (type & 0x7F) {
                case 1 -> new GZIPInputStream(raw);
                case 2 -> new InflaterInputStream(raw);
                case 3 -> raw;
                case 4 -> new LZ4BlockInputStream(raw);
                default -> throw new IOException("compression type " + type);
            }) {
                return chunk.readAllBytes();
            }
        }

        @Override
        public String layout() {
            return "ANVIL";
        }

        @Override
        public void close() {
        }
    }

    private static Map<?, ?> nbt(final byte[] raw) throws IOException {
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
        if (in.readByte() != 10) throw new IOException("not NBT");
        in.readUTF();
        return (Map<?, ?>) value(in, 10);
    }

    private static Object value(final DataInputStream in, final int type) throws IOException {
        switch (type) {
            case 0: return null; // element type of an empty list
            case 1: return in.readByte();
            case 2: return in.readShort();
            case 3: return in.readInt();
            case 4: return in.readLong();
            case 5: return in.readFloat();
            case 6: return in.readDouble();
            case 7: {
                final byte[] a = new byte[in.readInt()];
                in.readFully(a);
                return a;
            }
            case 8: return in.readUTF();
            case 9: {
                final int element = in.readByte(), size = in.readInt();
                final List<Object> list = new ArrayList<>();
                for (int i = 0; i < size; i++) list.add(value(in, element));
                return list;
            }
            case 10: {
                final Map<String, Object> map = new HashMap<>();
                for (int t = in.readByte(); t != 0; t = in.readByte()) map.put(in.readUTF(), value(in, t));
                return map;
            }
            case 11: {
                final int[] a = new int[in.readInt()];
                for (int i = 0; i < a.length; i++) a[i] = in.readInt();
                return a;
            }
            case 12: {
                final long[] a = new long[in.readInt()];
                for (int i = 0; i < a.length; i++) a[i] = in.readLong();
                return a;
            }
            default: throw new IOException("NBT tag " + type);
        }
    }
}
