package io.github.klark231.ge3port;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Settings → Saves → Import a save, with a Steam save (app 899440: <Steam>/userdata/<id>/899440/remote): its files are
// turned into the Switch's as they are imported (SaveFiles.install), and kept as they were in <data>/save_steam/.
// Settings → Saves → Export for Steam does the other way (toPc), taking what only the PC has from that copy. The PC
// version doesn't encrypt its saves. Prototype and notes: tools/ge3_steam_save.py.
//
// savedata<nn>.bin: the same version (0x233) on both, the PC's 0x1e61050 bytes and the Switch's 0xccd070. The data is the
// same structure with a few differences, measured on a Steam save against Switch saves of the same version:
//   - a 4-byte field the PC lacks before the name (0x34), padding before two 8-byte fields (0x94), 8 bytes of zeros the
//     PC has more before 0x500, two more 4-byte fields the PC lacks (0x1c8f8c, 0x1db0a4), and 6 records of 0x30 bytes
//     at 0x1d9f88 that are 0x2c on the PC;
//   - the recent rooms / players block (0x1dce2c-0x1e03c0) holds the PC's own strings and pointers: kept from the Switch
//     save that was here (empty without one);
//   - the photos (five 1920x1080 on the PC, 1280x720 on the Switch) are left empty;
//   - the rest of the file from 0x41f0d8 is the same on both.
// Header +0xc: CRC-32/BZIP2 of the whole file with that field zeroed (also systemdata.bin's). param<nn>.sfo is the
// save's text for the load screen: kept with the Switch size in it. systemdata.bin (options): the Switch one that was
// here, else the PC's without its screen size.
final class SteamSave {
    static final int SWITCH_SIZE = 0xCCD070, PC_SIZE = 0x1E61050, VERSION = 0x233;

    private SteamSave() {}

    // {switch start, switch end, source}: source a PC offset, TEMPLATE (the Switch save here) or ZERO
    private static final int TEMPLATE = -1, ZERO = -2;
    private static final int[][] MAP = {
        {0x000000, 0x000034, 0x000000},
        {0x000034, 0x000038, TEMPLATE},
        {0x000038, 0x000094, 0x000034},
        {0x000094, 0x000098, ZERO},
        {0x000098, 0x000500, 0x000090},
        {0x000500, 0x1C8F8C, 0x000500},
        {0x1C8F8C, 0x1C8F90, TEMPLATE},
        {0x1C8F90, 0x1D9F88, 0x1C8F8C},
        {0x1DA0A8, 0x1DB0A4, 0x1DA08C},
        {0x1DB0A4, 0x1DB0A8, TEMPLATE},
        {0x1DB0A8, 0x1DCE2C, 0x1DB088},
        {0x1DCE2C, 0x1E03C0, TEMPLATE},
        {0x1E03C0, 0x1EB560, 0x1E03A0},
        {0x1EB560, 0x41F0D8, ZERO},
        {0x41F0D8, SWITCH_SIZE, 0x15B30B8},
    };
    private static final int REC_SW = 0x1D9F88, REC_PC = 0x1D9F84, RECS = 6, REC_SW_SIZE = 0x30, REC_PC_SIZE = 0x2C;

    static boolean isPcSave(byte[] b) {
        return b != null && b.length == PC_SIZE && u32(b, 0) == VERSION && u32(b, 8) == PC_SIZE;
    }

    static byte[] toSwitch(byte[] pc, byte[] template) {
        if (template != null && (template.length != SWITCH_SIZE || u32(template, 0) != VERSION)) template = null;
        byte[] out = new byte[SWITCH_SIZE];
        for (int[] m : MAP) {
            int len = m[1] - m[0];
            if (m[2] == TEMPLATE) {
                if (template != null) System.arraycopy(template, m[0], out, m[0], len);
            } else if (m[2] != ZERO) {
                System.arraycopy(pc, m[2], out, m[0], len);
            }
        }
        for (int k = 0; k < RECS; k++) {  // {hash, 8 bytes, (Switch only: 4 bytes), the rest}
            int s = REC_SW + k * REC_SW_SIZE, p = REC_PC + k * REC_PC_SIZE;
            System.arraycopy(pc, p, out, s, 0xC);
            System.arraycopy(pc, p + 0xC, out, s + 0x10, REC_PC_SIZE - 0xC);
        }
        put32(out, 8, SWITCH_SIZE);
        fixChecksum(out);
        return out;
    }

    // ---- the import -----------------------------------------------------------------------------------------------------

    private static final Pattern SAVEDATA = Pattern.compile("(?i)SAVEDATA(\\d+)/savedata\\d+\\.bin");
    private static final Pattern PARAM = Pattern.compile("(?i)SAVEDATA(\\d+)/param\\d+\\.sfo");
    private static final Pattern SYSTEMDATA = Pattern.compile("(?i)SYSTEMDATA/systemdata\\.bin");

    // A Steam save among the picked files: turned into the Switch's in place (and Steam's own files, like remotecache.vdf,
    // dropped). null if it isn't one, else what to tell the player.
    static String convert(File data, SaveFiles.Incoming in) throws IOException {
        List<String> slots = new ArrayList<>();
        for (Map.Entry<String, byte[]> f : in.files.entrySet())
            if (SAVEDATA.matcher(f.getKey()).matches() && isPcSave(f.getValue())) slots.add(f.getKey());
        if (slots.isEmpty()) return null;
        keepSteam(data, in);
        File here = SaveFiles.saveDir(data);
        byte[] anyTemplate = null;
        for (Map.Entry<String, File> f : SaveFiles.tree(here).entrySet())
            if (SAVEDATA.matcher(f.getKey()).matches() && f.getValue().length() == SWITCH_SIZE) {
                anyTemplate = Files.readAllBytes(f.getValue().toPath());
                break;
            }
        for (String slot : slots) {
            File same = new File(here, slot);
            byte[] template = same.length() == SWITCH_SIZE ? Files.readAllBytes(same.toPath()) : anyTemplate;
            in.files.put(slot, toSwitch(in.files.get(slot), template));
        }
        List<String> drop = new ArrayList<>();
        for (Map.Entry<String, byte[]> f : in.files.entrySet()) {
            String k = f.getKey();
            if (PARAM.matcher(k).matches()) f.setValue(param(f.getValue()));
            else if (SYSTEMDATA.matcher(k).matches()) {
                File mine = new File(here, "SYSTEMDATA/systemdata.bin");
                f.setValue(mine.isFile() && mine.length() == f.getValue().length ? Files.readAllBytes(mine.toPath())
                                                                                    : systemdata(f.getValue()));
            } else if (!SAVEDATA.matcher(k).matches()) drop.add(k);
        }
        for (String k : drop) in.files.remove(k);
        return slots.size() + " Steam save slot(s) converted for the Switch (photos are left out"
                + (anyTemplate == null ? "; the recent rooms list starts empty" : "") + ").";
    }

    // The load screen's text: the PC's, with the Switch save's size where it says the PC's
    private static byte[] param(byte[] b) {
        return paramFor(b, PC_SIZE - 41, SWITCH_SIZE - 73);
    }

    private static byte[] paramFor(byte[] b, int from, int to) {
        int end = b.length;
        while (end > 0 && b[end - 1] == 0) end--;
        String t = new String(b, 0, end, StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("/(\\d+)$").matcher(t);
        if (!m.find() || !m.group(1).equals(String.valueOf(from))) return b;
        byte[] text = (t.substring(0, m.start()) + "/" + to).getBytes(StandardCharsets.UTF_8);
        if (text.length > b.length) return b;
        byte[] out = new byte[b.length];
        System.arraycopy(text, 0, out, 0, text.length);
        return out;
    }

    // Options: the Switch has no screen size (0x14-0x23, all 0xff there) and its own flags at 0x10
    private static byte[] systemdata(byte[] b) {
        if (b.length < 0x24 || u32(b, 0) != VERSION) return b;
        byte[] out = b.clone();
        put32(out, 0x10, 0x00010000);
        for (int i = 0x14; i < 0x24; i++) out[i] = (byte) 0xFF;
        fixChecksum(out);
        return out;
    }

    // ---- back to Steam --------------------------------------------------------------------------------------------------

    // The last Steam save brought in, as it was (<data>/save_steam/SAVEDATA00/savedata00.bin...): what only the PC has
    // (the recent rooms block, the photos, its options) is taken from it when the save goes back to Steam
    static File steamDir(File data) {
        return new File(data, "save_steam");
    }

    private static void keepSteam(File data, SaveFiles.Incoming in) throws IOException {
        File dir = steamDir(data);
        Drivers.deleteTree(dir);
        for (Map.Entry<String, byte[]> f : in.files.entrySet()) {
            String k = f.getKey();
            if (!SAVEDATA.matcher(k).matches() && !PARAM.matcher(k).matches() && !SYSTEMDATA.matcher(k).matches()) continue;
            File to = new File(dir, k);
            Files.createDirectories(to.getParentFile().toPath());
            Files.write(to.toPath(), f.getValue());
        }
    }

    // The Switch save as Steam's: what both have from it, the rest from the Steam save brought in (zeros without one)
    static byte[] toPc(byte[] sw, byte[] template) {
        if (template != null && !isPcSave(template)) template = null;
        byte[] out = template != null ? template.clone() : new byte[PC_SIZE];
        if (template == null) {  // (what a PC save has where it has nothing: the photo slots are empty, as on the Switch)
            put32(out, 0, VERSION);
            System.arraycopy(sw, 4, out, 4, 4);
        }
        for (int[] m : MAP)
            if (m[2] >= 0) System.arraycopy(sw, m[0], out, m[2], m[1] - m[0]);
        for (int k = 0; k < RECS; k++) {
            int s = REC_SW + k * REC_SW_SIZE, p = REC_PC + k * REC_PC_SIZE;
            System.arraycopy(sw, s, out, p, 0xC);
            System.arraycopy(sw, s + 0x10, out, p + 0xC, REC_PC_SIZE - 0xC);
        }
        put32(out, 8, PC_SIZE);
        fixChecksum(out);
        return out;
    }

    // The port's save as Steam's, by the path it has under ...\899440\remote\ (null if there's no save here)
    static Map<String, byte[]> exportFiles(File data, StringBuilder notes) throws IOException {
        Map<String, byte[]> out = new java.util.LinkedHashMap<>();
        File steam = steamDir(data);
        boolean filled = true;
        for (Map.Entry<String, File> f : SaveFiles.tree(SaveFiles.saveDir(data)).entrySet()) {
            String k = f.getKey();
            byte[] b = Files.readAllBytes(f.getValue().toPath());
            File old = new File(steam, k);
            byte[] template = old.isFile() ? Files.readAllBytes(old.toPath()) : null;
            if (SAVEDATA.matcher(k).matches()) {
                if (b.length != SWITCH_SIZE || u32(b, 0) != VERSION) throw new IOException(k + " isn't a save of this version");
                filled &= template != null && isPcSave(template);
                out.put(k, toPc(b, template));
            } else if (PARAM.matcher(k).matches()) {
                out.put(k, paramFor(b, SWITCH_SIZE - 73, PC_SIZE - 41));
            } else if (SYSTEMDATA.matcher(k).matches()) {
                out.put(k, template != null && template.length == b.length ? template : pcSystemdata(b));
            }
        }
        if (out.isEmpty()) return null;
        notes.append(filled ? "The recent rooms list and the photos come from the Steam save last imported."
                            : "No Steam save was imported here to take them from, so the PC version's recent rooms list and photos "
                                    + "start empty.");
        return out;
    }

    // Options for the PC: the Switch's, with a 1920x1080 window (what the PC version writes; the game's own options
    // change it)
    private static byte[] pcSystemdata(byte[] b) {
        if (b.length < 0x24 || u32(b, 0) != VERSION) return b;
        byte[] out = b.clone();
        put32(out, 0x10, 0x000E0000);
        put32(out, 0x14, 1920);
        put32(out, 0x18, 1080);
        put32(out, 0x1C, 0x90);
        put32(out, 0x20, 2);
        fixChecksum(out);
        return out;
    }

    // ---- checksum -------------------------------------------------------------------------------------------------------

    private static final int[] CRC = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c = i << 24;
            for (int k = 0; k < 8; k++) c = (c & 0x80000000) != 0 ? (c << 1) ^ 0x04C11DB7 : c << 1;
            CRC[i] = c;
        }
    }

    static void fixChecksum(byte[] b) {
        put32(b, 12, 0);
        int crc = 0xFFFFFFFF;
        for (byte x : b) crc = (crc << 8) ^ CRC[((crc >>> 24) ^ x) & 0xFF];
        put32(b, 12, ~crc);
    }

    private static int u32(byte[] b, int at) {
        return (b[at] & 0xFF) | (b[at + 1] & 0xFF) << 8 | (b[at + 2] & 0xFF) << 16 | (b[at + 3] & 0xFF) << 24;
    }

    private static void put32(byte[] b, int at, int v) {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >>> 8);
        b[at + 2] = (byte) (v >>> 16);
        b[at + 3] = (byte) (v >>> 24);
    }
}
