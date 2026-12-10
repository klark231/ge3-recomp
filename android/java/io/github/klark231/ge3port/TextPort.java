package io.github.klark231.ge3port;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

// Loose text mods on the game (as tools/ge3_textmod.py does, at import). A text mod made of
// resource/common/database/text/<language>/*_<language>.u16 files (UTF-16 tables: TextId, TextType, Text, ...: the names
// extractors give them) is never asked for: the game finds its text tables in its PK archives by a hash of a path that
// isn't that one, and has several copies of them (the 2.50 update's database_v250/ among them). Each of
// the mod's tables is matched to the game's table of its language (from the mod's folder: us, fr, ge, it, sp, jp, kr,
// tw...) with the most TextIds in common, and that table is written with the mod's Text and SubTitles put in by TextId
// (rows only one version has stay as the game has them) as resource/pkhash/<hash>.u16, which the runtime puts into the
// archives (nnsdk/fs.cpp, archive_overlay). The PC files it came from are removed from the mod.
final class TextPort {
    private TextPort() {}

    static final class Result {
        int tables, rows, unmatched, files;  // tables: the game's written; files: the mod's that went into them
        String language = "";

        boolean changed() { return tables > 0; }
    }

    private static final String[] COLUMNS = {"Text", "SubTitles"};

    // the language of a mod file, from its folder or name (GOD EATER 3's language codes), or null
    private static String languageOf(String rel) {
        String low = rel.toLowerCase(Locale.ROOT);
        String[][] codes = {{"us", "en"}, {"ue", "en"}, {"fr", "fr"}, {"ge", "de"}, {"it", "it"}, {"sp", "es"},
                {"as", "es"}, {"jp", "ja"}, {"kr", "ko"}, {"tw", "zh"}, {"cn", "zh"}};
        for (String[] c : codes)
            if (low.contains("/text/" + c[0] + "/") || low.endsWith("_" + c[0] + ".u16")) return c[1];
        return null;
    }

    private static final class Table {
        byte[] bom;
        Charset charset;
        String[] header;
        List<String> lines;  // each with its "\r" if it had one, the header first

        Map<String, Map<String, String>> rows() {
            Map<String, Integer> cols = columns();
            Map<String, Map<String, String>> out = new HashMap<>();
            for (int i = 1; i < lines.size(); i++) {
                String[] cells = strip(lines.get(i)).split("\t", -1);
                if (cells.length == 0 || cells[0].isEmpty()) continue;
                Map<String, String> m = new HashMap<>();
                for (Map.Entry<String, Integer> c : cols.entrySet())
                    if (c.getValue() < cells.length) m.put(c.getKey(), cells[c.getValue()]);
                out.put(cells[0], m);
            }
            return out;
        }

        Map<String, Integer> columns() {
            Map<String, Integer> cols = new HashMap<>();
            for (int i = 0; i < header.length; i++)
                for (String c : COLUMNS)
                    if (c.equals(header[i])) cols.put(c, i);
            return cols;
        }

        byte[] bytes() {
            byte[] body = String.join("\n", lines).getBytes(charset);
            byte[] out = new byte[bom.length + body.length];
            System.arraycopy(bom, 0, out, 0, bom.length);
            System.arraycopy(body, 0, out, bom.length, body.length);
            return out;
        }
    }

    private static String strip(String line) {
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }

    private static Table parse(byte[] data) {
        if (data.length < 16) return null;
        Charset cs;
        if ((data[0] & 0xff) == 0xff && (data[1] & 0xff) == 0xfe) cs = StandardCharsets.UTF_16LE;
        else if ((data[0] & 0xff) == 0xfe && (data[1] & 0xff) == 0xff) cs = StandardCharsets.UTF_16BE;
        else return null;
        String text = new String(data, 2, data.length - 2, cs);
        if (!text.startsWith("TextId\t")) return null;
        Table t = new Table();
        t.bom = Arrays.copyOf(data, 2);
        t.charset = cs;
        t.lines = new ArrayList<>(Arrays.asList(text.split("\n", -1)));
        t.header = strip(t.lines.get(0)).split("\t", -1);
        return t;
    }

    // The language of a game table's Text column
    private static final Map<String, String[]> STOP = new HashMap<>();
    static {
        STOP.put("en", new String[] {" the ", " and ", " of ", " to ", " you ", " is "});
        STOP.put("fr", new String[] {" le ", " la ", " les ", " de ", " et ", " vous "});
        STOP.put("de", new String[] {" der ", " die ", " und ", " das ", " ist ", " nicht "});
        STOP.put("it", new String[] {" il ", " di ", " che ", " per ", " non ", " una "});
        STOP.put("es", new String[] {" el ", " los ", " que ", " para ", " por ", " una "});
    }

    private static String language(Table t) {
        Integer col = t.columns().get("Text");
        if (col == null) return "?";
        StringBuilder sb = new StringBuilder(" ");
        int kana = 0, hangul = 0, han = 0;
        for (int i = 1; i < t.lines.size(); i++) {
            String[] cells = strip(t.lines.get(i)).split("\t", -1);
            if (col >= cells.length) continue;
            String s = cells[col];
            for (int k = 0; k < s.length(); k++) {
                char c = s.charAt(k);
                if (c >= '぀' && c <= 'ヿ') kana++;
                else if (c >= '가' && c <= '힯') hangul++;
                else if (c >= '一' && c <= '鿿') han++;
            }
            sb.append(s.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")).append(' ');
        }
        if (hangul > 20) return "ko";
        if (kana > 20) return "ja";
        if (han > 20) return "zh";
        String low = sb.toString();
        String best = "?";
        int bestScore = 0;
        for (Map.Entry<String, String[]> e : STOP.entrySet()) {
            int score = 0;
            for (String w : e.getValue())
                for (int at = low.indexOf(w); at >= 0; at = low.indexOf(w, at + 1)) score++;
            if (score > bestScore) {
                bestScore = score;
                best = e.getKey();
            }
        }
        return best;
    }

    // The first row's TextId of a table's start (null if it isn't a text table): a game table and the mod's from it
    // begin with the same row, so only the tables whose first TextId is one of the mod's are read whole
    private static String firstId(byte[] head) {
        if (head.length < 4) return null;
        Charset cs;
        if ((head[0] & 0xff) == 0xff && (head[1] & 0xff) == 0xfe) cs = StandardCharsets.UTF_16LE;
        else if ((head[0] & 0xff) == 0xfe && (head[1] & 0xff) == 0xff) cs = StandardCharsets.UTF_16BE;
        else return null;
        String text = new String(head, 2, (head.length - 2) & ~1, cs);
        if (!text.startsWith("TextId\t")) return null;
        int nl = text.indexOf('\n');
        if (nl < 0) return null;
        int tab = text.indexOf('\t', nl + 1);
        return tab < 0 ? null : text.substring(nl + 1, tab);
    }

    private static final class Entry {
        String archive, firstId;
        int hash;
        long offset;
        int size, packed;
    }

    private static final class GameTable {
        Entry entry;
        Set<String> ids;
        String language;
    }

    private static byte[] read(RandomAccessFile pk, Entry e, int limit) throws IOException {
        int stored = e.packed != 0 && e.packed != e.size ? e.packed : e.size;
        byte[] raw = new byte[Math.min(stored, limit)];
        pk.seek(e.offset);
        pk.readFully(raw);
        if (stored == e.size) return raw;
        Inflater inf = new Inflater();
        try {
            inf.setInput(raw);
            byte[] out = new byte[limit < stored ? Math.min(e.size, 2048) : e.size];
            int n = 0;
            while (n < out.length && !inf.finished()) {
                int got = inf.inflate(out, n, out.length - n);
                if (got == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                n += got;
            }
            return n == out.length ? out : Arrays.copyOf(out, n);
        } catch (DataFormatException ex) {
            return null;
        } finally {
            inf.end();
        }
    }

    // Every text table in the game's archives (newest archive first, one entry per hash: the one the game uses), with the
    // first row's TextId. Finding them reads the start of each of the ~88,000 entries (a few minutes on a phone's
    // storage), so the list is kept in <cacheDir>/text_tables.idx with the archives' sizes and times, and made again
    // only when they change (another game version).
    private static List<Entry> textIndex(File packs, List<String> names, File cacheDir, ModFiles.Progress progress)
            throws IOException {
        StringBuilder sig = new StringBuilder("ge3 text tables 1");
        for (String name : names) {
            File h = new File(packs, name + ".pkh"), k = new File(packs, name + ".pk");
            sig.append(' ').append(name).append(' ').append(h.length()).append(' ').append(k.length()).append(' ')
                    .append(k.lastModified());
        }
        File idx = cacheDir == null ? null : new File(cacheDir, "text_tables.idx");
        if (idx != null && idx.isFile()) {
            List<String> lines = Files.readAllLines(idx.toPath(), StandardCharsets.UTF_8);
            if (!lines.isEmpty() && lines.get(0).equals(sig.toString())) {
                List<Entry> out = new ArrayList<>();
                for (int i = 1; i < lines.size(); i++) {
                    String[] f = lines.get(i).split("\t", -1);
                    if (f.length < 6) continue;
                    Entry e = new Entry();
                    e.archive = f[0];
                    e.hash = (int) Long.parseLong(f[1], 16);
                    e.offset = Long.parseLong(f[2]);
                    e.size = Integer.parseInt(f[3]);
                    e.packed = Integer.parseInt(f[4]);
                    e.firstId = f[5];
                    out.add(e);
                }
                return out;
            }
        }
        List<Entry> out = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        long total = 0, done = 0;
        for (String name : names) total += Math.max(0, (new File(packs, name + ".pkh").length() - 8) / 24);
        for (String name : names) {
            byte[] h = Files.readAllBytes(new File(packs, name + ".pkh").toPath());
            if (h.length < 8) continue;
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(h);  // big-endian
            int count = b.getInt(4);
            try (RandomAccessFile pk = new RandomAccessFile(new File(packs, name + ".pk"), "r")) {
                for (int i = 0; i < count && 8 + i * 24 + 24 <= h.length; i++) {
                    if ((++done & 255) == 0)
                        progress.at("Finding the game's text (only the first time): " + name + " " + i + "/" + count,
                                (int) (5 + 75 * done / Math.max(1, total)));
                    Entry e = new Entry();
                    e.archive = name;
                    e.hash = b.getInt(8 + i * 24);
                    e.offset = b.getLong(8 + i * 24 + 8);
                    e.size = b.getInt(8 + i * 24 + 16);
                    e.packed = b.getInt(8 + i * 24 + 20);
                    if (seen.contains(e.hash) || e.size < 16 || e.size > (32 << 20)) continue;
                    byte[] head = read(pk, e, 512);
                    if (head == null || head.length < 2) continue;
                    e.firstId = firstId(head);
                    if (e.firstId == null || e.firstId.indexOf('\t') >= 0 || e.firstId.indexOf('\n') >= 0) continue;
                    seen.add(e.hash);
                    out.add(e);
                }
            }
        }
        if (idx != null) {
            StringBuilder sb = new StringBuilder(sig).append('\n');
            for (Entry e : out)
                sb.append(e.archive).append('\t').append(String.format(Locale.ROOT, "%08x", e.hash)).append('\t')
                        .append(e.offset).append('\t').append(e.size).append('\t').append(e.packed).append('\t')
                        .append(e.firstId).append('\n');
            File tmp = new File(cacheDir, "text_tables.idx.tmp");
            Files.write(tmp.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(idx);
        }
        return out;
    }

    // modRomfs: the mod's romfs/ folder; packs: the game's resource/target/nx/pack/mount/retail; cacheDir: where the
    // index of the game's text tables is kept (text_tables.idx)
    static Result port(File modRomfs, File packs, File cacheDir, ModFiles.Progress progress) throws IOException {
        if (progress == null) progress = (what, p) -> { };
        Result r = new Result();
        // The mod's text tables, by language
        Map<String, Map<String, Map<String, Map<String, String>>>> mod = new HashMap<>();  // language -> file -> rows
        Map<String, File> files = new HashMap<>();
        Set<String> allIds = new HashSet<>();
        Set<String> firstIds = new HashSet<>();
        List<File> stack = new ArrayList<>();
        stack.add(new File(modRomfs, "resource"));
        while (!stack.isEmpty()) {
            File dir = stack.remove(stack.size() - 1);
            File[] kids = dir.listFiles();
            if (kids == null) continue;
            for (File k : kids) {
                if (k.isDirectory()) {
                    if (!k.getName().equalsIgnoreCase("pkhash")) stack.add(k);
                    continue;
                }
                if (!k.getName().toLowerCase(Locale.ROOT).endsWith(".u16")) continue;
                String rel = modRomfs.toPath().relativize(k.toPath()).toString().replace('\\', '/');
                String lang = languageOf(rel);
                if (lang == null) continue;
                Table t = parse(Files.readAllBytes(k.toPath()));
                if (t == null) continue;
                Map<String, Map<String, String>> rows = t.rows();
                if (t.lines.size() > 1) {
                    String first = strip(t.lines.get(1));
                    int tab = first.indexOf('\t');
                    if (tab > 0) firstIds.add(first.substring(0, tab));
                }
                mod.computeIfAbsent(lang, x -> new HashMap<>()).put(rel, rows);
                files.put(rel, k);
                allIds.addAll(rows.keySet());
            }
        }
        if (mod.isEmpty() || !packs.isDirectory()) return r;

        // The game's tables that share TextIds with the mod, newest archive first (archive_patch10's entry is the one
        // the game uses)
        File[] pkhs = packs.listFiles((d, n) -> n.endsWith(".pkh"));
        if (pkhs == null) return r;
        List<String> names = new ArrayList<>();
        for (File f : pkhs) names.add(f.getName().substring(0, f.getName().length() - 4));
        names.sort((a, b) -> {
            boolean pa = a.startsWith("archive_patch"), pb = b.startsWith("archive_patch");
            if (pa != pb) return pa ? -1 : 1;
            return pa ? b.compareTo(a) : a.compareTo(b);
        });
        List<GameTable> game = new ArrayList<>();
        Map<String, RandomAccessFile> open = new HashMap<>();
        try {
            List<Entry> index = textIndex(packs, names, cacheDir, progress);
            int candidates = 0, looked = 0;
            for (Entry e : index)
                if (firstIds.contains(e.firstId)) candidates++;
            for (Entry e : index) {
                if (!firstIds.contains(e.firstId)) continue;
                progress.at("Reading the game's text tables: " + (++looked) + " of " + candidates,
                        80 + 15 * looked / Math.max(1, candidates));
                RandomAccessFile pk = open.get(e.archive);
                if (pk == null) open.put(e.archive, pk = new RandomAccessFile(new File(packs, e.archive + ".pk"), "r"));
                byte[] data = read(pk, e, Integer.MAX_VALUE);
                Table t = data == null ? null : parse(data);
                if (t == null) continue;
                Set<String> ids = t.rows().keySet();
                boolean shares = false;
                for (String id : ids)
                    if (allIds.contains(id)) {
                        shares = true;
                        break;
                    }
                if (!shares) continue;
                String lang = language(t);
                if (!mod.containsKey(lang)) continue;
                GameTable g = new GameTable();
                g.entry = e;
                g.ids = new HashSet<>(ids);
                g.language = lang;
                game.add(g);
            }
        } finally {
            for (RandomAccessFile f : open.values()) f.close();
        }

        // Each game table -> the mod table of its language with the most TextIds in common (at least a quarter of the
        // mod table's). Every copy of a table gets the mod's lines: the game has several (archive00's
        // resource/common/database/ and archive_patch10's database_v250/, the 2.50 update's)
        Map<GameTable, String> choice = new HashMap<>();
        Map<String, String> langOf = new HashMap<>();
        Set<String> matchedMod = new HashSet<>();
        for (Map.Entry<String, Map<String, Map<String, Map<String, String>>>> byLang : mod.entrySet())
            for (String f : byLang.getValue().keySet()) langOf.put(f, byLang.getKey());
        for (GameTable g : game) {
            Map<String, Map<String, Map<String, String>>> tables = mod.get(g.language);
            if (tables == null) continue;
            String best = null;
            int bestN = 0;
            for (Map.Entry<String, Map<String, Map<String, String>>> m : tables.entrySet()) {
                int n = 0;
                for (String id : m.getValue().keySet())
                    if (g.ids.contains(id)) n++;
                if (n > bestN && n >= Math.max(1, m.getValue().size() / 4)) {
                    best = m.getKey();
                    bestN = n;
                }
            }
            if (best == null) continue;
            choice.put(g, best);
            matchedMod.add(best);
        }
        r.unmatched = langOf.size() - matchedMod.size();
        r.files = matchedMod.size();

        // The game's table with the mod's lines in it, under its hash
        File out = new File(modRomfs, "resource/pkhash");
        Set<String> langs = new HashSet<>();
        int written = 0;
        for (Map.Entry<GameTable, String> c : choice.entrySet()) {
            progress.at("Putting the mod's lines in: " + (++written) + " of " + choice.size(),
                    95 + 5 * written / Math.max(1, choice.size()));
            GameTable g = c.getKey();
            Map<String, Map<String, String>> rows = mod.get(langOf.get(c.getValue())).get(c.getValue());
            byte[] data;
            try (RandomAccessFile pk = new RandomAccessFile(new File(packs, g.entry.archive + ".pk"), "r")) {
                data = read(pk, g.entry, Integer.MAX_VALUE);
            }
            Table t = data == null ? null : parse(data);
            if (t == null) continue;
            Map<String, Integer> cols = t.columns();
            int changed = 0;
            for (int i = 1; i < t.lines.size(); i++) {
                String line = t.lines.get(i);
                String end = line.endsWith("\r") ? "\r" : "";
                String[] cells = strip(line).split("\t", -1);
                Map<String, String> m = cells.length > 0 ? rows.get(cells[0]) : null;
                if (m == null) continue;
                boolean any = false;
                for (Map.Entry<String, Integer> col : cols.entrySet()) {
                    String v = m.get(col.getKey());
                    if (v != null && !v.isEmpty() && col.getValue() < cells.length && !v.equals(cells[col.getValue()])) {
                        cells[col.getValue()] = v;
                        any = true;
                    }
                }
                if (any) {
                    t.lines.set(i, String.join("\t", cells) + end);
                    changed++;
                }
            }
            Files.createDirectories(out.toPath());
            Files.write(new File(out, String.format(Locale.ROOT, "%08x.u16", g.entry.hash)).toPath(), t.bytes());
            //noinspection ResultOfMethodCallIgnored
            files.get(c.getValue()).delete();  // the PC file: in the archive now
            r.tables++;
            r.rows += changed;
            langs.add(langOf.get(c.getValue()));
        }
        r.language = String.join(", ", langs);
        return r;
    }
}
