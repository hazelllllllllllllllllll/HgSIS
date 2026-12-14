package org.hydrogen.domain.substitute;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A small, dependency-free QR Code encoder (byte mode, error correction level M, versions 1 to 10) that renders a pure
 * inline SVG, so a printed Day Pass slip needs no image service and sends nothing off the server. The algorithm is the
 * standard one: data and padding codewords, Reed-Solomon error correction over GF(256) with interleaved blocks, the
 * function patterns, zig-zag placement, and the best of the eight masks.
 */
public final class QrSvg {

    private static final int[] ECC_PER_BLOCK = {-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26};
    private static final int[] NUM_BLOCKS = {-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5};
    private static final int MAX_VERSION = 10;
    private static final int BORDER = 4;

    private final int version;
    private final int size;
    private final boolean[][] modules;
    private final boolean[][] isFunction;

    private QrSvg(int version, byte[] dataCodewords) {
        this.version = version;
        this.size = version * 4 + 17;
        this.modules = new boolean[size][size];
        this.isFunction = new boolean[size][size];
        drawFunctionPatterns();
        byte[] all = addEccAndInterleave(dataCodewords);
        drawCodewords(all);
        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            applyMask(mask);
            drawFormatBits(mask);
            int penalty = penalty();
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                bestMask = mask;
            }
            applyMask(mask);
        }
        applyMask(bestMask);
        drawFormatBits(bestMask);
    }

    /** The text as an inline SVG QR code (dark modules in black, a 4-module quiet zone). */
    public static String svg(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        int version = 0;
        for (int v = 1; v <= MAX_VERSION; v++) {
            int countBits = v <= 9 ? 8 : 16;
            if (4 + countBits + 8 * data.length <= dataCodewordCount(v) * 8) {
                version = v;
                break;
            }
        }
        if (version == 0) {
            throw new IllegalArgumentException("Text is too long for a Day Pass QR code");
        }
        QrSvg qr = new QrSvg(version, encode(data, version));
        int dim = qr.size + BORDER * 2;
        StringBuilder path = new StringBuilder();
        for (int y = 0; y < qr.size; y++) {
            for (int x = 0; x < qr.size; x++) {
                if (qr.modules[y][x]) {
                    path.append('M').append(x + BORDER).append(',').append(y + BORDER).append("h1v1h-1z");
                }
            }
        }
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " + dim + " " + dim
                + "\" role=\"img\" aria-label=\"QR code for this Day Pass\" shape-rendering=\"crispEdges\">"
                + "<rect width=\"" + dim + "\" height=\"" + dim + "\" fill=\"#ffffff\"/>"
                + "<path d=\"" + path + "\" fill=\"#000000\"/></svg>";
    }

    // ---- Data -----------------------------------------------------------------------------------------------------

    private static int rawCodewords(int version) {
        int result = (16 * version + 128) * version + 64;
        if (version >= 2) {
            int numAlign = version / 7 + 2;
            result -= (25 * numAlign - 10) * numAlign - 55;
            if (version >= 7) {
                result -= 36;
            }
        }
        return result / 8;
    }

    private static int dataCodewordCount(int version) {
        return rawCodewords(version) - ECC_PER_BLOCK[version] * NUM_BLOCKS[version];
    }

    private static byte[] encode(byte[] data, int version) {
        List<Boolean> bits = new ArrayList<>();
        appendBits(bits, 0x4, 4);
        appendBits(bits, data.length, version <= 9 ? 8 : 16);
        for (byte b : data) {
            appendBits(bits, b & 0xFF, 8);
        }
        int capacityBits = dataCodewordCount(version) * 8;
        appendBits(bits, 0, Math.min(4, capacityBits - bits.size()));
        appendBits(bits, 0, (8 - bits.size() % 8) % 8);
        for (int pad = 0xEC; bits.size() < capacityBits; pad ^= 0xEC ^ 0x11) {
            appendBits(bits, pad, 8);
        }
        byte[] result = new byte[bits.size() / 8];
        for (int i = 0; i < bits.size(); i++) {
            if (bits.get(i)) {
                result[i >>> 3] |= (byte) (1 << (7 - (i & 7)));
            }
        }
        return result;
    }

    private static void appendBits(List<Boolean> bits, int value, int length) {
        for (int i = length - 1; i >= 0; i--) {
            bits.add(((value >>> i) & 1) != 0);
        }
    }

    private byte[] addEccAndInterleave(byte[] data) {
        int numBlocks = NUM_BLOCKS[version];
        int blockEccLen = ECC_PER_BLOCK[version];
        int raw = rawCodewords(version);
        int numShortBlocks = numBlocks - raw % numBlocks;
        int shortBlockLen = raw / numBlocks;
        List<byte[]> blocks = new ArrayList<>();
        byte[] divisor = reedSolomonDivisor(blockEccLen);
        for (int i = 0, k = 0; i < numBlocks; i++) {
            int datLen = shortBlockLen - blockEccLen + (i < numShortBlocks ? 0 : 1);
            byte[] dat = Arrays.copyOfRange(data, k, k + datLen);
            k += datLen;
            byte[] ecc = reedSolomonRemainder(dat, divisor);
            if (i < numShortBlocks) {
                dat = Arrays.copyOf(dat, dat.length + 1);
            }
            byte[] block = Arrays.copyOf(dat, shortBlockLen + 1);
            System.arraycopy(ecc, 0, block, block.length - blockEccLen, ecc.length);
            blocks.add(block);
        }
        byte[] result = new byte[raw];
        int k = 0;
        for (int i = 0; i < blocks.get(0).length; i++) {
            for (int j = 0; j < blocks.size(); j++) {
                if (i != shortBlockLen - blockEccLen || j >= numShortBlocks) {
                    result[k++] = blocks.get(j)[i];
                }
            }
        }
        return result;
    }

    private static byte[] reedSolomonDivisor(int degree) {
        byte[] result = new byte[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                result[j] = (byte) multiply(result[j] & 0xFF, root);
                if (j + 1 < degree) {
                    result[j] ^= result[j + 1];
                }
            }
            root = multiply(root, 0x02);
        }
        return result;
    }

    private static byte[] reedSolomonRemainder(byte[] data, byte[] divisor) {
        byte[] result = new byte[divisor.length];
        for (byte b : data) {
            int factor = (b ^ result[0]) & 0xFF;
            System.arraycopy(result, 1, result, 0, result.length - 1);
            result[result.length - 1] = 0;
            for (int i = 0; i < result.length; i++) {
                result[i] ^= (byte) multiply(divisor[i] & 0xFF, factor);
            }
        }
        return result;
    }

    private static int multiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z;
    }

    // ---- Drawing ----------------------------------------------------------------------------------------------------

    private void setFunction(int x, int y, boolean dark) {
        modules[y][x] = dark;
        isFunction[y][x] = true;
    }

    private static boolean bit(int value, int i) {
        return ((value >>> i) & 1) != 0;
    }

    private void drawFunctionPatterns() {
        for (int i = 0; i < size; i++) {
            setFunction(6, i, i % 2 == 0);
            setFunction(i, 6, i % 2 == 0);
        }
        drawFinder(3, 3);
        drawFinder(size - 4, 3);
        drawFinder(3, size - 4);
        int[] positions = alignmentPositions();
        int numAlign = positions.length;
        for (int i = 0; i < numAlign; i++) {
            for (int j = 0; j < numAlign; j++) {
                if (!((i == 0 && j == 0) || (i == 0 && j == numAlign - 1) || (i == numAlign - 1 && j == 0))) {
                    drawAlignment(positions[i], positions[j]);
                }
            }
        }
        drawFormatBits(0);
        drawVersion();
    }

    private int[] alignmentPositions() {
        if (version == 1) {
            return new int[0];
        }
        int numAlign = version / 7 + 2;
        int step = (version * 4 + numAlign * 2 + 1) / (numAlign * 2 - 2) * 2;
        int[] result = new int[numAlign];
        result[0] = 6;
        for (int i = result.length - 1, pos = size - 7; i >= 1; i--, pos -= step) {
            result[i] = pos;
        }
        return result;
    }

    private void drawFinder(int x, int y) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                int xx = x + dx;
                int yy = y + dy;
                if (xx >= 0 && xx < size && yy >= 0 && yy < size) {
                    setFunction(xx, yy, dist != 2 && dist != 4);
                }
            }
        }
    }

    private void drawAlignment(int x, int y) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                setFunction(x + dx, y + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
            }
        }
    }

    /** Error correction level M is format bits 0. */
    private void drawFormatBits(int mask) {
        int data = (0 << 3) | mask;
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        }
        int bits = ((data << 10) | rem) ^ 0x5412;
        for (int i = 0; i <= 5; i++) {
            setFunction(8, i, bit(bits, i));
        }
        setFunction(8, 7, bit(bits, 6));
        setFunction(8, 8, bit(bits, 7));
        setFunction(7, 8, bit(bits, 8));
        for (int i = 9; i < 15; i++) {
            setFunction(14 - i, 8, bit(bits, i));
        }
        for (int i = 0; i < 8; i++) {
            setFunction(size - 1 - i, 8, bit(bits, i));
        }
        for (int i = 8; i < 15; i++) {
            setFunction(8, size - 15 + i, bit(bits, i));
        }
        setFunction(8, size - 8, true);
    }

    private void drawVersion() {
        if (version < 7) {
            return;
        }
        int rem = version;
        for (int i = 0; i < 12; i++) {
            rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
        }
        int bits = (version << 12) | rem;
        for (int i = 0; i < 18; i++) {
            boolean dark = bit(bits, i);
            int a = size - 11 + i % 3;
            int b = i / 3;
            setFunction(a, b, dark);
            setFunction(b, a, dark);
        }
    }

    private void drawCodewords(byte[] data) {
        int i = 0;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) {
                right = 5;
            }
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? size - 1 - vert : vert;
                    if (!isFunction[y][x] && i < data.length * 8) {
                        modules[y][x] = bit(data[i >>> 3], 7 - (i & 7));
                        i++;
                    }
                }
            }
        }
    }

    private void applyMask(int mask) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                boolean invert = switch (mask) {
                    case 0 -> (x + y) % 2 == 0;
                    case 1 -> y % 2 == 0;
                    case 2 -> x % 3 == 0;
                    case 3 -> (x + y) % 3 == 0;
                    case 4 -> (x / 3 + y / 2) % 2 == 0;
                    case 5 -> x * y % 2 + x * y % 3 == 0;
                    case 6 -> (x * y % 2 + x * y % 3) % 2 == 0;
                    default -> ((x + y) % 2 + x * y % 3) % 2 == 0;
                };
                modules[y][x] ^= invert && !isFunction[y][x];
            }
        }
    }

    /** Runs of five or more, 2x2 blocks, and balance of dark modules: enough to pick a readable mask. */
    private int penalty() {
        int result = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int a = 0; a < size; a++) {
                int run = 1;
                for (int b = 1; b < size; b++) {
                    boolean same = pass == 0 ? modules[a][b] == modules[a][b - 1] : modules[b][a] == modules[b - 1][a];
                    if (same) {
                        run++;
                        if (run == 5) {
                            result += 3;
                        } else if (run > 5) {
                            result++;
                        }
                    } else {
                        run = 1;
                    }
                }
            }
        }
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = modules[y][x];
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) {
                    result += 3;
                }
            }
        }
        int dark = 0;
        for (boolean[] row : modules) {
            for (boolean m : row) {
                if (m) {
                    dark++;
                }
            }
        }
        int total = size * size;
        result += Math.abs(dark * 20 - total * 10) / total * 10;
        return result;
    }
}
