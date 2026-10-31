package com.gathin.tvhome;

import java.util.Arrays;

/**
 * A compact QR code generator, byte mode only, ISO/IEC 18004. Enough for a maintenance URL
 * (a couple of dozen bytes): versions 1-40 at ECC level L or M, the best of the 8 masks by the
 * standard penalty rules. No dependencies — the launcher carries no imaging library, and a
 * text-mode URL QR is well inside what a hand-rolled encoder must get right; the unit tests pin
 * the published data capacities and check every drawn matrix for structural invariants.
 *
 * Pure Java on purpose (no android.*): the tests run on the JVM.
 */
final class QrCode {
    /** ECC level: 0 = Low, 1 = Medium. */
    static final int LOW = 0, MEDIUM = 1;

    private final int version;
    private final int size;
    private final boolean[][] modules;

    private QrCode(int version, boolean[][] modules) {
        this.version = version;
        this.size = modules.length;
        this.modules = modules;
    }

    /** Encodes `text` as UTF-8 at the given ECC level; throws when it does not fit any version. */
    static QrCode encode(String text, int ecl) {
        byte[] data = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int ccBits = data.length < 256 ? 8 : 16;   // byte-mode character count width
        int version = 1;
        while (version <= 40 && (4 + ccBits + 8L * data.length) > (long) getNumDataCodewords(version, ecl) * 8)
            version++;
        if (version > 40) throw new IllegalArgumentException("text too long: " + data.length + " bytes");
        return new QrCode(version, build(data, version, ecl));
    }

    /** The module matrix, [y][x], true for dark. */
    boolean[][] modules() {
        boolean[][] out = new boolean[size][];
        for (int y = 0; y < size; y++) out[y] = modules[y].clone();
        return out;
    }

    int version() {
        return version;
    }

    int size() {
        return size;
    }

    // ---------- encoding pipeline ----------

    private static boolean[][] build(byte[] data, int version, int ecl) {
        // Bit stream: mode, count, bytes, terminator, pad to a byte, pad codewords.
        int capacity = getNumDataCodewords(version, ecl);
        java.io.ByteArrayOutputStream bits = new java.io.ByteArrayOutputStream();
        BitWriter w = new BitWriter(bits);
        w.write(0b0100, 4);                        // byte mode
        w.write(data.length, data.length < 256 ? 8 : 16);
        for (byte b : data) w.write(b & 0xFF, 8);
        // Terminator: up to 4 zero bits, then pad to a byte, then alternating pad codewords.
        int used = 4 + (data.length < 256 ? 8 : 16) + 8 * data.length;
        int capBits = capacity * 8;
        w.write(0, Math.min(4, capBits - used));
        for (int pad = (used + Math.min(4, capBits - used)) % 8; pad != 0; pad = (pad + 1) % 8) w.write(0, 1);
        for (int i = 0; bits.size() < capacity; i++) w.write(i % 2 == 0 ? 0xEC : 0x11, 8);

        byte[] codewords = interleave(bits.toByteArray(), version, ecl);

        boolean[][] best = null;
        int bestScore = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            boolean[][] m = drawModules(codewords, version, mask, ecl);
            int score = penalty(m);
            if (score < bestScore) {
                bestScore = score;
                best = m;
            }
        }
        return best;
    }

    private static final class BitWriter {
        private final java.io.ByteArrayOutputStream out;
        private int acc;
        private int n;

        BitWriter(java.io.ByteArrayOutputStream out) {
            this.out = out;
        }

        void write(int value, int bits) {
            for (int i = bits - 1; i >= 0; i--) {
                acc = (acc << 1) | ((value >>> i) & 1);
                if (++n == 8) {
                    out.write(acc);
                    acc = 0;
                    n = 0;
                }
            }
        }
    }

    // ---------- Reed-Solomon and block interleaving ----------

    static byte[] interleave(byte[] data, int version, int ecl) {
        int numBlocks = NUM_ECC_BLOCKS[ecl][version];
        int blockEccLen = ECC_CODEWORDS[ecl][version];
        int rawCodewords = getNumRawDataModules(version) / 8;
        int numShortBlocks = numBlocks - rawCodewords % numBlocks;
        int shortBlockLen = rawCodewords / numBlocks;

        byte[][] blocks = new byte[numBlocks][];
        byte[] divisor = rsDivisor(blockEccLen);
        for (int i = 0, k = 0; i < numBlocks; i++) {
            int dataLen = shortBlockLen - blockEccLen + (i < numShortBlocks ? 0 : 1);
            byte[] dat = Arrays.copyOfRange(data, k, k + dataLen);
            k += dataLen;
            byte[] ecc = rsRemainder(dat, divisor);
            if (i < numShortBlocks) dat = Arrays.copyOf(dat, dat.length + 1);   // pad slot, skipped below
            byte[] block = new byte[dat.length + blockEccLen];
            System.arraycopy(dat, 0, block, 0, dat.length);
            System.arraycopy(ecc, 0, block, dat.length, blockEccLen);
            blocks[i] = block;
        }
        // Column-wise interleave; short blocks sit out the column where their pad slot is.
        byte[] result = new byte[rawCodewords];
        int j = 0;
        for (int i = 0; i < blocks[0].length; i++)
            for (int b = 0; b < numBlocks; b++)
                if (i != shortBlockLen - blockEccLen || b >= numShortBlocks)
                    result[j++] = blocks[b][i];
        return result;
    }

    private static byte[] rsDivisor(int degree) {
        byte[] result = new byte[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                result[j] = (byte) rsMultiply(result[j] & 0xFF, root);
                if (j + 1 < degree) result[j] ^= result[j + 1];
            }
            root = rsMultiply(root, 0x02);
        }
        return result;
    }

    private static byte[] rsRemainder(byte[] data, byte[] divisor) {
        byte[] result = new byte[divisor.length];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ (result[0] & 0xFF);
            System.arraycopy(result, 1, result, 0, result.length - 1);
            result[result.length - 1] = 0;
            for (int i = 0; i < divisor.length; i++)
                result[i] ^= (byte) rsMultiply(divisor[i] & 0xFF, factor);
        }
        return result;
    }

    private static int rsMultiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z & 0xFF;
    }

    // ---------- module drawing ----------

    private static boolean[][] drawModules(byte[] codewords, int version, int mask, int ecl) {
        int size = version * 4 + 17;
        boolean[][] modules = new boolean[size][size];
        boolean[][] isFunction = new boolean[size][size];

        // Finder patterns and their separators.
        drawFinder(modules, isFunction, 3, 3);
        drawFinder(modules, isFunction, size - 4, 3);
        drawFinder(modules, isFunction, 3, size - 4);

        // Alignment patterns, avoiding the finder corners.
        int[] align = alignmentPositions(version);
        for (int y = 0; y < align.length; y++)
            for (int x = 0; x < align.length; x++)
                if (!(x == 0 && y == 0 || x == 0 && y == align.length - 1 || x == align.length - 1 && y == 0))
                    drawAlignment(modules, isFunction, align[x], align[y]);

        // Timing patterns.
        for (int i = 8; i < size - 8; i++) {
            boolean dark = i % 2 == 0;
            set(modules, isFunction, i, 6, dark);
            set(modules, isFunction, 6, i, dark);
        }

        // Reserve + draw format and version information.
        drawFormat(modules, isFunction, ecl, mask, size);
        if (version >= 7) drawVersion(modules, isFunction, version, size);

        // Data: zigzag from the bottom-right, in two-module columns, skipping function modules.
        drawCodewords(modules, isFunction, codewords);

        // The mask applies to data modules only.
        for (int y = 0; y < size; y++)
            for (int x = 0; x < size; x++)
                if (!isFunction[y][x] && maskBit(mask, x, y)) modules[y][x] = !modules[y][x];
        return modules;
    }

    private static void drawFinder(boolean[][] modules, boolean[][] isFunction, int cx, int cy) {
        int size = modules.length;
        for (int dy = -4; dy <= 4; dy++)
            for (int dx = -4; dx <= 4; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                int x = cx + dx, y = cy + dy;
                if (x >= 0 && x < size && y >= 0 && y < size)
                    set(modules, isFunction, x, y, dist != 2 && dist != 4);
            }
    }

    private static void drawAlignment(boolean[][] modules, boolean[][] isFunction, int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++)
            for (int dx = -2; dx <= 2; dx++)
                set(modules, isFunction, cx + dx, cy + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
    }

    private static void drawFormat(boolean[][] modules, boolean[][] isFunction, int ecl, int mask, int size) {
        int data = ECL_FORMAT_BITS[ecl] << 3 | mask;
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        int bits = (data << 10 | rem) ^ 0x5412;

        for (int i = 0; i <= 5; i++) set(modules, isFunction, 8, i, getBit(bits, i));
        set(modules, isFunction, 8, 7, getBit(bits, 6));
        set(modules, isFunction, 8, 8, getBit(bits, 7));
        set(modules, isFunction, 7, 8, getBit(bits, 8));
        for (int i = 9; i < 15; i++) set(modules, isFunction, 14 - i, 8, getBit(bits, i));
        // Second copy, mirrored around the top-right corner.
        for (int i = 0; i < 8; i++) set(modules, isFunction, size - 1 - i, 8, getBit(bits, i));
        for (int i = 8; i < 15; i++) set(modules, isFunction, 8, size - 15 + i, getBit(bits, i));
        set(modules, isFunction, 8, size - 8, true);   // the always-dark module
    }

    private static void drawVersion(boolean[][] modules, boolean[][] isFunction, int version, int size) {
        int rem = version;
        for (int i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
        int bits = version << 12 | rem;
        for (int i = 0; i < 18; i++) {
            boolean bit = getBit(bits, i);
            int a = size - 11 + i % 3, b = i / 3;
            set(modules, isFunction, a, b, bit);
            set(modules, isFunction, b, a, bit);
        }
    }

    private static void drawCodewords(boolean[][] modules, boolean[][] isFunction, byte[] codewords) {
        int size = modules.length;
        int i = 0;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? size - 1 - vert : vert;
                    if (!isFunction[y][x] && i < codewords.length * 8) {
                        modules[y][x] = getBit(codewords[i >>> 3] & 0xFF, 7 - (i & 7));
                        i++;
                    }
                }
            }
        }
    }

    private static boolean maskBit(int mask, int x, int y) {
        switch (mask) {
            case 0: return (x + y) % 2 == 0;
            case 1: return y % 2 == 0;
            case 2: return x % 3 == 0;
            case 3: return (x + y) % 3 == 0;
            case 4: return (x / 3 + y / 2) % 2 == 0;
            case 5: return x * y % 2 + x * y % 3 == 0;
            case 6: return (x * y % 2 + x * y % 3) % 2 == 0;
            default: return ((x + y) % 2 + x * y % 3) % 2 == 0;
        }
    }

    private static void set(boolean[][] modules, boolean[][] isFunction, int x, int y, boolean dark) {
        modules[y][x] = dark;
        isFunction[y][x] = true;
    }

    private static boolean getBit(int x, int i) {
        return ((x >>> i) & 1) != 0;
    }

    /** Alignment pattern centre coordinates; empty for version 1. */
    static int[] alignmentPositions(int version) {
        if (version == 1) return new int[0];
        int numAlign = version / 7 + 2;
        int step = version == 32 ? 26 : (version * 4 + numAlign * 2 + 1) / (numAlign * 2 - 2) * 2;
        int[] result = new int[numAlign];
        result[0] = 6;
        for (int i = result.length - 1, pos = version * 4 + 17 - 7; i >= 1; i--, pos -= step)
            result[i] = pos;
        return result;
    }

    // ---------- mask penalty (the four rules of the spec, in the usual approximation) ----------

    private static int penalty(boolean[][] modules) {
        int size = modules.length;
        int score = 0;
        for (boolean[] row : modules) {
            score += linePenalty(row);
            score += finderLinePenalty(row);
        }
        boolean[] line = new boolean[size];
        for (int x = 0; x < size; x++) {
            for (int y = 0; y < size; y++) line[y] = modules[y][x];
            score += linePenalty(line);
            score += finderLinePenalty(line);
        }
        // 2x2 blocks of one colour: 3 each.
        for (int y = 0; y < size - 1; y++)
            for (int x = 0; x < size - 1; x++) {
                boolean c = modules[y][x];
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1])
                    score += 3;
            }
        // Dark/light balance.
        int dark = 0;
        for (boolean[] row : modules) for (boolean m : row) if (m) dark++;
        int total = size * size;
        score += ((Math.abs(dark * 20 - total * 10) + total - 1) / total - 1) * 10;
        return score;
    }

    private static int linePenalty(boolean[] line) {
        int score = 0;
        int run = 1;
        for (int i = 1; i <= line.length; i++) {
            if (i < line.length && line[i] == line[i - 1]) {
                run++;
                continue;
            }
            if (run >= 5) score += 3 + (run - 5);
            run = 1;
        }
        return score;
    }

    /** Rule 3: the 1:1:3:1:1 finder pattern with four light modules on either side, per line. */
    private static int finderLinePenalty(boolean[] line) {
        int score = 0;
        for (int i = 0; i + 11 <= line.length; i++) {
            if (match(line, i, new boolean[]{true, false, true, true, true, false, true, false, false, false, false})
                    || match(line, i, new boolean[]{false, false, false, false, true, false, true, true, true, false, true}))
                score += 40;
        }
        return score;
    }

    private static boolean match(boolean[] line, int at, boolean[] pattern) {
        for (int i = 0; i < pattern.length; i++) if (line[at + i] != pattern[i]) return false;
        return true;
    }

    // ---------- spec tables ----------

    /** Codewords available for data, per version and ECC level (0 = L, 1 = M). */
    static int getNumDataCodewords(int version, int ecl) {
        return getNumRawDataModules(version) / 8 - ECC_CODEWORDS[ecl][version] * NUM_ECC_BLOCKS[ecl][version];
    }

    static int getNumRawDataModules(int version) {
        int result = (16 * version + 128) * version + 64;
        if (version >= 2) {
            int numAlign = version / 7 + 2;
            result -= (25 * numAlign - 10) * numAlign - 55;
            if (version >= 7) result -= 36;
        }
        return result;
    }

    private static final int[] ECL_FORMAT_BITS = {1, 0};   // L = 01, M = 00

    static final int[][] ECC_CODEWORDS = {
            {-1, 7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28, 28, 28, 30, 30, 26, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30},
            {-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26, 26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28},
    };

    static final int[][] NUM_ECC_BLOCKS = {
            {-1, 1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8, 8, 9, 9, 10, 12, 12, 12, 13, 14, 15, 16, 17, 18, 19, 19, 20, 21, 22, 24, 25},
            {-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16, 17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49},
    };
}
