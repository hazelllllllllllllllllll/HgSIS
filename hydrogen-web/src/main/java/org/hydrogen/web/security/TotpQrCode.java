package org.hydrogen.web.security;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Self-contained, zero-dependency ISO/IEC 18004 QR code encoder (Byte mode, Error Correction Level M,
 * Versions 1–10) that renders a crisp SVG encoded as a same-origin {@code data:image/svg+xml;base64,...} URI.
 *
 * <p>Used exclusively to render TOTP enrollment QR codes on {@code auth/verify_2fa.jte} without any
 * external URLs, third-party scripts, or inline styles.
 */
final class TotpQrCode {

    private static final int QUIET_ZONE = 4;

    // ISO/IEC 18004 Error Correction Level M parameters for Versions 1..10:
    // {totalCodewords, ecCodewordsPerBlock, group1Blocks, group1Data, group2Blocks, group2Data}
    private static final int[][] VERSION_M = {
        null, // 1-indexed
        {26, 10, 1, 16, 0, 0},
        {44, 16, 1, 28, 0, 0},
        {70, 26, 1, 44, 0, 0},
        {100, 18, 2, 32, 0, 0},
        {134, 24, 2, 43, 0, 0},
        {172, 16, 4, 27, 0, 0},
        {196, 18, 4, 31, 0, 0},
        {242, 22, 2, 38, 2, 39},
        {292, 22, 3, 36, 2, 37},
        {346, 26, 4, 43, 1, 44}
    };

    private static final int[][] ALIGNMENT_POSITIONS = {
        null,
        {},
        {6, 18},
        {6, 22},
        {6, 26},
        {6, 30},
        {6, 34},
        {6, 22, 38},
        {6, 24, 42},
        {6, 26, 46},
        {6, 28, 50}
    };

    private static final int[] GF_EXP = new int[512];
    private static final int[] GF_LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            GF_EXP[i] = x;
            GF_LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) {
                x ^= 0x11D;
            }
        }
        for (int i = 255; i < 512; i++) {
            GF_EXP[i] = GF_EXP[i - 255];
        }
    }

    private TotpQrCode() {}

    /**
     * Encodes {@code payload} into a same-origin {@code data:image/svg+xml;base64,...} QR code URI,
     * or returns {@code null} if {@code payload} is blank or exceeds Version 10 capacity (213 bytes).
     */
    static String toSvgDataUri(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        boolean[][] matrix = encode(payload.getBytes(StandardCharsets.UTF_8));
        if (matrix == null) {
            return null;
        }
        int n = matrix.length;
        int dim = n + 2 * QUIET_ZONE;
        StringBuilder path = new StringBuilder(n * n * 4);
        for (int r = 0; r < n; r++) {
            int c = 0;
            while (c < n) {
                if (matrix[r][c]) {
                    int start = c;
                    while (c < n && matrix[r][c]) {
                        c++;
                    }
                    int run = c - start;
                    path.append('M').append(start + QUIET_ZONE).append(' ').append(r + QUIET_ZONE)
                            .append('h').append(run).append("v1h-").append(run).append('z');
                } else {
                    c++;
                }
            }
        }
        String svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " + dim + " " + dim
                + "\" shape-rendering=\"crispEdges\">"
                + "<rect width=\"" + dim + "\" height=\"" + dim + "\" fill=\"#ffffff\"/>"
                + "<path fill=\"#111111\" d=\"" + path + "\"/></svg>";
        return "data:image/svg+xml;base64," + Base64.getEncoder().encodeToString(svg.getBytes(StandardCharsets.UTF_8));
    }

    static boolean[][] encode(byte[] data) {
        int version = chooseVersion(data.length);
        if (version < 0) {
            return null;
        }
        int[] spec = VERSION_M[version];
        int dataCodewordsTotal = spec[2] * spec[3] + spec[4] * spec[5];
        byte[] dataCodewords = buildDataCodewords(data, version, dataCodewordsTotal);
        byte[] finalCodewords = interleaveWithEcc(dataCodewords, spec);

        int size = 17 + 4 * version;
        boolean[][] modules = new boolean[size][size];
        boolean[][] isFunction = new boolean[size][size];

        drawFunctionPatterns(modules, isFunction, version);
        drawCodewords(modules, isFunction, finalCodewords);

        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        boolean[][] bestMatrix = null;
        for (int mask = 0; mask < 8; mask++) {
            boolean[][] candidate = copy(modules);
            applyMask(candidate, isFunction, mask);
            drawFormatBits(candidate, mask);
            int penalty = computePenalty(candidate);
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                bestMask = mask;
                bestMatrix = candidate;
            }
        }
        // bestMask already applied to bestMatrix
        return bestMatrix;
    }

    private static int chooseVersion(int byteLength) {
        for (int v = 1; v < VERSION_M.length; v++) {
            int[] spec = VERSION_M[v];
            int dataBytes = spec[2] * spec[3] + spec[4] * spec[5];
            int countBits = v <= 9 ? 8 : 16;
            int overheadBits = 4 + countBits;
            int capacityBytes = (dataBytes * 8 - overheadBits) / 8;
            if (byteLength <= capacityBytes) {
                return v;
            }
        }
        return -1;
    }

    private static byte[] buildDataCodewords(byte[] data, int version, int totalDataCodewords) {
        int totalBits = totalDataCodewords * 8;
        int[] bits = new int[totalBits];
        int bitPos = 0;

        // Mode indicator: Byte mode = 0100
        bitPos = appendBits(bits, bitPos, 0b0100, 4);
        // Character count indicator
        int countBits = version <= 9 ? 8 : 16;
        bitPos = appendBits(bits, bitPos, data.length, countBits);
        // Payload bytes
        for (byte b : data) {
            bitPos = appendBits(bits, bitPos, b & 0xFF, 8);
        }
        // Terminator (up to 4 zero bits)
        int termLen = Math.min(4, totalBits - bitPos);
        bitPos += termLen;
        // Pad to byte boundary
        while ((bitPos & 7) != 0) {
            bitPos++;
        }
        // Pad codewords 0xEC, 0x11 alternating
        byte[] codewords = new byte[totalDataCodewords];
        int byteCount = bitPos / 8;
        for (int i = 0; i < byteCount; i++) {
            int val = 0;
            for (int j = 0; j < 8; j++) {
                val = (val << 1) | bits[i * 8 + j];
            }
            codewords[i] = (byte) val;
        }
        int padIdx = 0;
        for (int i = byteCount; i < totalDataCodewords; i++) {
            codewords[i] = (byte) ((padIdx++ & 1) == 0 ? 0xEC : 0x11);
        }
        return codewords;
    }

    private static int appendBits(int[] bits, int pos, int value, int count) {
        for (int i = count - 1; i >= 0; i--) {
            bits[pos++] = (value >>> i) & 1;
        }
        return pos;
    }

    private static byte[] interleaveWithEcc(byte[] data, int[] spec) {
        int totalCodewords = spec[0];
        int ecLen = spec[1];
        int g1Blocks = spec[2];
        int g1Data = spec[3];
        int g2Blocks = spec[4];
        int g2Data = spec[5];
        int numBlocks = g1Blocks + g2Blocks;

        byte[][] dataBlocks = new byte[numBlocks][];
        byte[][] ecBlocks = new byte[numBlocks][];
        byte[] gen = reedSolomonGenerator(ecLen);

        int offset = 0;
        int maxDataLen = 0;
        for (int i = 0; i < numBlocks; i++) {
            int len = i < g1Blocks ? g1Data : g2Data;
            maxDataLen = Math.max(maxDataLen, len);
            dataBlocks[i] = new byte[len];
            System.arraycopy(data, offset, dataBlocks[i], 0, len);
            offset += len;
            ecBlocks[i] = reedSolomonRemainder(dataBlocks[i], gen, ecLen);
        }

        byte[] result = new byte[totalCodewords];
        int out = 0;
        for (int i = 0; i < maxDataLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                if (i < dataBlocks[b].length) {
                    result[out++] = dataBlocks[b][i];
                }
            }
        }
        for (int i = 0; i < ecLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                result[out++] = ecBlocks[b][i];
            }
        }
        return result;
    }

    private static byte[] reedSolomonGenerator(int degree) {
        int[] poly = new int[degree + 1];
        poly[0] = 1;
        for (int i = 0; i < degree; i++) {
            int factor = GF_EXP[i];
            for (int j = i + 1; j >= 1; j--) {
                poly[j] = poly[j] ^ gfMul(poly[j - 1], factor);
            }
        }
        byte[] out = new byte[degree];
        for (int i = 0; i < degree; i++) {
            out[i] = (byte) poly[i + 1];
        }
        return out;
    }

    private static byte[] reedSolomonRemainder(byte[] data, byte[] gen, int ecLen) {
        int[] rem = new int[ecLen];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ecLen - 1);
            rem[ecLen - 1] = 0;
            for (int j = 0; j < ecLen; j++) {
                rem[j] ^= gfMul(gen[j] & 0xFF, factor);
            }
        }
        byte[] out = new byte[ecLen];
        for (int i = 0; i < ecLen; i++) {
            out[i] = (byte) rem[i];
        }
        return out;
    }

    private static int gfMul(int a, int b) {
        if (a == 0 || b == 0) {
            return 0;
        }
        return GF_EXP[GF_LOG[a] + GF_LOG[b]];
    }

    private static void drawFunctionPatterns(boolean[][] m, boolean[][] fn, int version) {
        int size = m.length;

        // Timing patterns
        for (int i = 0; i < size; i++) {
            setFn(m, fn, 6, i, (i & 1) == 0);
            setFn(m, fn, i, 6, (i & 1) == 0);
        }

        // Finder patterns + separators
        drawFinder(m, fn, 3, 3);
        drawFinder(m, fn, 3, size - 4);
        drawFinder(m, fn, size - 4, 3);

        // Alignment patterns
        int[] pos = ALIGNMENT_POSITIONS[version];
        for (int i = 0; i < pos.length; i++) {
            for (int j = 0; j < pos.length; j++) {
                if ((i == 0 && j == 0) || (i == 0 && j == pos.length - 1) || (i == pos.length - 1 && j == 0)) {
                    continue;
                }
                drawAlignment(m, fn, pos[i], pos[j]);
            }
        }

        // Reserve format info areas and fixed dark module
        for (int i = 0; i <= 8; i++) {
            if (i != 6) {
                setFn(m, fn, 8, i, false);
                setFn(m, fn, i, 8, false);
            }
        }
        for (int i = size - 8; i < size; i++) {
            setFn(m, fn, 8, i, false);
            setFn(m, fn, i, 8, false);
        }
        setFn(m, fn, size - 8, 8, true); // Dark module

        // Version info for versions 7..10
        if (version >= 7) {
            int bits = versionInfoBits(version);
            for (int i = 0; i < 18; i++) {
                boolean bit = ((bits >>> i) & 1) != 0;
                int a = size - 11 + (i % 3);
                int b = i / 3;
                setFn(m, fn, a, b, bit);
                setFn(m, fn, b, a, bit);
            }
        }
    }

    private static void drawFinder(boolean[][] m, boolean[][] fn, int cr, int cc) {
        int size = m.length;
        for (int dr = -4; dr <= 4; dr++) {
            for (int dc = -4; dc <= 4; dc++) {
                int r = cr + dr;
                int c = cc + dc;
                if (r >= 0 && r < size && c >= 0 && c < size) {
                    int dist = Math.max(Math.abs(dr), Math.abs(dc));
                    boolean dark = dist != 2 && dist != 4;
                    setFn(m, fn, r, c, dark);
                }
            }
        }
    }

    private static void drawAlignment(boolean[][] m, boolean[][] fn, int cr, int cc) {
        for (int dr = -2; dr <= 2; dr++) {
            for (int dc = -2; dc <= 2; dc++) {
                int dist = Math.max(Math.abs(dr), Math.abs(dc));
                setFn(m, fn, cr + dr, cc + dc, dist != 1);
            }
        }
    }

    private static void setFn(boolean[][] m, boolean[][] fn, int r, int c, boolean dark) {
        m[r][c] = dark;
        fn[r][c] = true;
    }

    private static void drawCodewords(boolean[][] m, boolean[][] fn, byte[] codewords) {
        int size = m.length;
        int bitIdx = 0;
        int totalBits = codewords.length * 8;
        boolean upward = true;

        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) {
                right = 5;
            }
            for (int step = 0; step < size; step++) {
                int r = upward ? (size - 1 - step) : step;
                for (int dx = 0; dx < 2; dx++) {
                    int c = right - dx;
                    if (!fn[r][c]) {
                        boolean dark = false;
                        if (bitIdx < totalBits) {
                            dark = ((codewords[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1) != 0;
                            bitIdx++;
                        }
                        m[r][c] = dark;
                    }
                }
            }
            upward = !upward;
        }
    }

    private static void applyMask(boolean[][] m, boolean[][] fn, int mask) {
        int size = m.length;
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                if (!fn[r][c] && maskBit(mask, r, c)) {
                    m[r][c] = !m[r][c];
                }
            }
        }
    }

    private static boolean maskBit(int mask, int r, int c) {
        return switch (mask) {
            case 0 -> ((r + c) & 1) == 0;
            case 1 -> (r & 1) == 0;
            case 2 -> (c % 3) == 0;
            case 3 -> ((r + c) % 3) == 0;
            case 4 -> (((r / 2) + (c / 3)) & 1) == 0;
            case 5 -> ((r * c) % 2) + ((r * c) % 3) == 0;
            case 6 -> ((((r * c) % 2) + ((r * c) % 3)) & 1) == 0;
            case 7 -> ((((r + c) % 2) + ((r * c) % 3)) & 1) == 0;
            default -> false;
        };
    }

    private static void drawFormatBits(boolean[][] m, int mask) {
        // EC Level M = 0b00
        int data = mask & 0x7;
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ (((rem >>> 9) & 1) * 0x537);
        }
        int bits = ((data << 10) | rem) ^ 0x5412;

        int size = m.length;
        // Around top-left finder
        for (int i = 0; i <= 5; i++) {
            m[8][i] = ((bits >>> (14 - i)) & 1) != 0;
        }
        m[8][7] = ((bits >>> 8) & 1) != 0;
        m[8][8] = ((bits >>> 7) & 1) != 0;
        m[7][8] = ((bits >>> 6) & 1) != 0;
        for (int i = 9; i < 15; i++) {
            m[14 - i][8] = ((bits >>> (14 - i)) & 1) != 0;
        }
        // Bottom-left and top-right
        for (int i = 0; i < 7; i++) {
            m[size - 1 - i][8] = ((bits >>> (14 - i)) & 1) != 0;
        }
        for (int i = 7; i < 15; i++) {
            m[8][size - 15 + i] = ((bits >>> (14 - i)) & 1) != 0;
        }
    }

    private static int versionInfoBits(int version) {
        int rem = version;
        for (int i = 0; i < 12; i++) {
            rem = (rem << 1) ^ (((rem >>> 11) & 1) * 0x1F25);
        }
        return (version << 12) | rem;
    }

    private static int computePenalty(boolean[][] m) {
        int size = m.length;
        int penalty = 0;

        // Rule 1: adjacent modules in row/col of same color
        for (int r = 0; r < size; r++) {
            int runRow = 1;
            int runCol = 1;
            for (int c = 1; c < size; c++) {
                if (m[r][c] == m[r][c - 1]) {
                    runRow++;
                } else {
                    if (runRow >= 5) penalty += 3 + (runRow - 5);
                    runRow = 1;
                }
                if (m[c][r] == m[c - 1][r]) {
                    runCol++;
                } else {
                    if (runCol >= 5) penalty += 3 + (runCol - 5);
                    runCol = 1;
                }
            }
            if (runRow >= 5) penalty += 3 + (runRow - 5);
            if (runCol >= 5) penalty += 3 + (runCol - 5);
        }

        // Rule 2: 2x2 blocks of same color
        for (int r = 0; r < size - 1; r++) {
            for (int c = 0; c < size - 1; c++) {
                boolean v = m[r][c];
                if (v == m[r][c + 1] && v == m[r + 1][c] && v == m[r + 1][c + 1]) {
                    penalty += 3;
                }
            }
        }

        // Rule 3: finder-like patterns in rows/cols
        for (int r = 0; r < size; r++) {
            for (int c = 0; c <= size - 11; c++) {
                if (isFinderPatternRow(m, r, c)) penalty += 40;
                if (isFinderPatternCol(m, c, r)) penalty += 40;
            }
        }

        // Rule 4: balance of dark modules
        int dark = 0;
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                if (m[r][c]) dark++;
            }
        }
        int total = size * size;
        int k = Math.abs(dark * 20 - total * 10) / total;
        penalty += k * 10;
        return penalty;
    }

    private static boolean isFinderPatternRow(boolean[][] m, int r, int c) {
        return (m[r][c] && !m[r][c + 1] && m[r][c + 2] && m[r][c + 3] && m[r][c + 4] && !m[r][c + 5] && m[r][c + 6]
                        && !m[r][c + 7] && !m[r][c + 8] && !m[r][c + 9] && !m[r][c + 10])
                || (!m[r][c] && !m[r][c + 1] && !m[r][c + 2] && !m[r][c + 3] && m[r][c + 4] && !m[r][c + 5] && m[r][c + 6]
                        && m[r][c + 7] && m[r][c + 8] && !m[r][c + 9] && m[r][c + 10]);
    }

    private static boolean isFinderPatternCol(boolean[][] m, int r, int c) {
        return (m[r][c] && !m[r + 1][c] && m[r + 2][c] && m[r + 3][c] && m[r + 4][c] && !m[r + 5][c] && m[r + 6][c]
                        && !m[r + 7][c] && !m[r + 8][c] && !m[r + 9][c] && !m[r + 10][c])
                || (!m[r][c] && !m[r + 1][c] && !m[r + 2][c] && !m[r + 3][c] && m[r + 4][c] && !m[r + 5][c] && m[r + 6][c]
                        && m[r + 7][c] && m[r + 8][c] && !m[r + 9][c] && m[r + 10][c]);
    }

    private static boolean[][] copy(boolean[][] src) {
        boolean[][] out = new boolean[src.length][];
        for (int i = 0; i < src.length; i++) {
            out[i] = src[i].clone();
        }
        return out;
    }
}
