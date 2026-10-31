package com.gathin.tvhome;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.util.Arrays;
import java.util.Random;

/**
 * The built-in QR generator (QrCode). Plain JVM tests. The encoder is hand-rolled, so the tests
 * pin it against facts from the spec rather than against itself: the published data capacities
 * per version and ECC level, an independent Reed-Solomon implementation built from log/exp
 * tables and long division, and the structural invariants every decoder relies on. The visual
 * check (and a phone camera) happens on a PNG rendered outside gradle, see docs.
 */
public class QrCodeTest {

    // ---------- published capacities (ISO/IEC 18004, byte mode) ----------

    /** Data codewords per version and level, straight out of the spec's tables. */
    private static final int[] DATA_L = {19, 34, 55, 80, 108, 136, 156};
    private static final int[] DATA_M = {16, 28, 44, 64, 86, 108, 124};

    @Test
    public void dataCodewordsMatchTheSpecTables() {
        for (int v = 1; v <= 7; v++) {
            assertEquals("L v" + v, DATA_L[v - 1], QrCode.getNumDataCodewords(v, QrCode.LOW));
            assertEquals("M v" + v, DATA_M[v - 1], QrCode.getNumDataCodewords(v, QrCode.MEDIUM));
        }
    }

    /** The byte-mode capacity the encoder promises: mode + count + payload, floored to bytes. */
    @Test
    public void byteCapacityMatchesThePublishedNumbers() {
        int[] capL = {17, 32, 53, 78, 106, 134, 154};
        int[] capM = {14, 26, 42, 62, 84, 106, 122};
        for (int v = 1; v <= 7; v++) {
            assertEquals("L v" + v, capL[v - 1], (QrCode.getNumDataCodewords(v, QrCode.LOW) * 8 - 12) / 8);
            assertEquals("M v" + v, capM[v - 1], (QrCode.getNumDataCodewords(v, QrCode.MEDIUM) * 8 - 12) / 8);
        }
    }

    /** Every version interleaves into exactly the raw codeword count, at both levels. */
    @Test
    public void interleaveFillsExactlyTheRawCodewords() {
        Random r = new Random(1);
        for (int v = 1; v <= 20; v++)
            for (int ecl : new int[]{QrCode.LOW, QrCode.MEDIUM}) {
                byte[] data = new byte[QrCode.getNumDataCodewords(v, ecl)];
                r.nextBytes(data);
                assertEquals("v" + v + "/" + ecl, QrCode.getNumRawDataModules(v) / 8,
                        QrCode.interleave(data, v, ecl).length);
            }
    }

    // ---------- Reed-Solomon against an independent implementation ----------

    private static final int[] EXP = new int[512], LOG = new int[256];

    static {
        for (int i = 0, x = 1; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
    }

    private static int gfMul(int a, int b) {
        return a == 0 || b == 0 ? 0 : EXP[LOG[a] + LOG[b]];
    }

    /**
     * The generator polynomial ∏(x − α^i) as coefficients low-order first, built here purely from
     * log tables. The encoder builds the same thing by iterative multiplication and stores it
     * without the leading term; comparing remainders cross-checks both.
     */
    private static int[] independentDivisor(int degree) {
        int[] g = {1};
        for (int i = 0; i < degree; i++) {
            int[] next = new int[g.length + 1];
            for (int j = 0; j < g.length; j++) {
                next[j] ^= gfMul(g[j], EXP[i]);
                next[j + 1] ^= g[j];
            }
            g = next;
        }
        return g;
    }

    /** Long division of the data polynomial by `divisor` (low-order first, leading term included). */
    private static int[] independentRemainder(int[] data, int[] divisor) {
        int deg = divisor.length - 1;
        int[] work = Arrays.copyOf(data, data.length + deg);
        for (int i = 0; i < data.length; i++) {
            int f = work[i];
            if (f == 0) continue;
            for (int j = 0; j <= deg; j++) work[i + j] ^= gfMul(divisor[deg - j], f);
        }
        return Arrays.copyOfRange(work, data.length, work.length);
    }

    @Test
    public void reedSolomonMatchesAnIndependentImplementation() {
        Random r = new Random(2);
        for (int v = 1; v <= 15; v++)
            for (int ecl : new int[]{QrCode.LOW, QrCode.MEDIUM}) {
                int eccLen = QrCode.ECC_CODEWORDS[ecl][v];
                int blocks = QrCode.NUM_ECC_BLOCKS[ecl][v];
                int raw = QrCode.getNumRawDataModules(v) / 8;
                int shortLen = raw / blocks;
                int numShort = blocks - raw % blocks;
                int[] divisor = independentDivisor(eccLen);

                byte[] data = new byte[QrCode.getNumDataCodewords(v, ecl)];
                r.nextBytes(data);
                byte[] codewords = QrCode.interleave(data, v, ecl);

                // Un-interleave with the test's own inverse: data columns for every block, one
                // data column only the longer blocks have, then the ECC columns.
                byte[][] blockData = new byte[blocks][];
                byte[][] blockEcc = new byte[blocks][eccLen];
                int dataCol = shortLen - eccLen;
                for (int b = 0; b < blocks; b++)
                    blockData[b] = new byte[dataCol + (b < numShort ? 0 : 1)];
                int k = 0;
                for (int i = 0; i < dataCol; i++)
                    for (int b = 0; b < blocks; b++) blockData[b][i] = codewords[k++];
                for (int b = numShort; b < blocks; b++) blockData[b][dataCol] = codewords[k++];
                for (int i = dataCol + 1; i <= shortLen; i++)
                    for (int b = 0; b < blocks; b++) blockEcc[b][i - dataCol - 1] = codewords[k++];
                assertEquals(raw, k);

                for (int b = 0; b < blocks; b++)
                    assertArrayEquals("v" + v + "/" + ecl + " block " + b,
                            independentRemainder(toInts(blockData[b]), divisor),
                            toInts(blockEcc[b]));
            }
    }

    private static int[] toInts(byte[] b) {
        int[] out = new int[b.length];
        for (int i = 0; i < b.length; i++) out[i] = b[i] & 0xFF;
        return out;
    }

    // ---------- structural invariants of the drawn matrix ----------

    private final boolean[][] m = QrCode.encode("http://192.168.1.50:8355/?t=abcdef123456", QrCode.MEDIUM).modules();

    @Test
    public void sizeIsTheSpecFormula() {
        int size = m.length;
        assertTrue("size " + size, size >= 21 && size <= 177 && size % 4 == 1);
        assertEquals(size, 4 * ((size - 17) / 4) + 17);
    }

    /** Inside each 7x7 finder: dark ring, light ring, dark centre (distance from centre != 2). */
    @Test
    public void finderPatternsSitInThreeCorners() {
        int size = m.length;
        for (int[] c : new int[][]{{0, 0}, {size - 7, 0}, {0, size - 7}})
            for (int dy = 0; dy < 7; dy++)
                for (int dx = 0; dx < 7; dx++) {
                    int dist = Math.max(Math.abs(dx - 3), Math.abs(dy - 3));
                    assertEquals("finder " + c[0] + "," + c[1] + " at " + dx + "," + dy,
                            dist != 2, dark(c[0] + dx, c[1] + dy));
                }
        // The one-module separator each finder carries towards the inside of the matrix.
        assertTrue(!dark(7, 3) && !dark(3, 7));
        assertTrue(!dark(size - 8, 3));
        assertTrue(!dark(3, size - 8));
    }

    @Test
    public void timingPatternsAlternate() {
        int size = m.length;
        for (int i = 8; i < size - 8; i++) {
            assertEquals("timing row at " + i, i % 2 == 0, dark(i, 6));
            assertEquals("timing col at " + i, i % 2 == 0, dark(6, i));
        }
    }

    @Test
    public void theAlwaysDarkModuleIsDark() {
        assertTrue(dark(8, m.length - 8));
    }

    // ---------- the encoder's own contract ----------

    @Test
    public void shortAndLongTextsPickDifferentVersions() {
        assertEquals(1, QrCode.encode("a", QrCode.MEDIUM).version());
        // 45 bytes: above v3-M (42), inside v4-M (62).
        assertEquals(4, QrCode.encode(repeat("x", 45), QrCode.MEDIUM).version());
    }

    @Test
    public void overlongTextIsRejectedNotCorrupted() {
        try {
            QrCode.encode(repeat("x", 3000), QrCode.LOW);
            fail("should not fit");
        } catch (IllegalArgumentException expected) {
        }
    }

    private static String repeat(String s, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(s);
        return b.toString();
    }

    private boolean dark(int x, int y) {
        return m[y][x];
    }
}
