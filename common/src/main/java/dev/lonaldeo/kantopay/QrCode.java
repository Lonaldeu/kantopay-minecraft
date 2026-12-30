package dev.lonaldeo.kantopay;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Pure-Java QR Code encoder (ISO/IEC 18004 Byte mode, Error Correction Level L, Versions 1-12)
 * with zero external dependencies. Used for PNG QR assets (Hytale/Discord) and 128×128
 * in-hand Minecraft map buffers when the gateway does not return a QR Ph PNG data URI.
 */
final class QrCode {

    private static final int[] DATA_CW_L = {0, 19, 34, 55, 80, 108, 136, 156, 194, 232, 274, 324, 370};
    private static final int[] EC_PER_BLOCK_L = {0, 7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24};
    private static final int[] G1_BLOCKS_L = {0, 1, 1, 1, 1, 1, 2, 2, 2, 2, 2, 4, 2};
    private static final int[] G1_DATA_L = {0, 19, 34, 55, 80, 108, 68, 78, 97, 116, 68, 81, 92};
    private static final int[] G2_BLOCKS_L = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 2};
    private static final int[] G2_DATA_L = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 69, 0, 93};
    private static final int[][] ALIGN_COORDS = {
            {},
            {},
            {6, 18},
            {6, 22},
            {6, 26},
            {6, 30},
            {6, 34},
            {6, 22, 38},
            {6, 24, 42},
            {6, 26, 46},
            {6, 28, 50},
            {6, 30, 54},
            {6, 32, 58}
    };

    private static final int[] GF_EXP = new int[512];
    private static final int[] GF_LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            GF_EXP[i] = x;
            GF_LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) {
            GF_EXP[i] = GF_EXP[i - 255];
        }
    }

    private QrCode() {
    }

    /**
     * Encodes UTF-8 text into a square QR module matrix ({@code [row][col]}, {@code true} = dark),
     * or returns {@code null} if {@code text} is empty or exceeds Version 12 Level L capacity (367 bytes).
     */
    static boolean[][] encode(String text) {
        if (text == null || text.isEmpty()) return null;
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        int ver = -1;
        for (int v = 1; v <= 12; v++) {
            int lenBits = v >= 10 ? 16 : 8;
            if (4 + lenBits + (utf8.length * 8) <= DATA_CW_L[v] * 8) {
                ver = v;
                break;
            }
        }
        if (ver < 0) return null;

        byte[] dataCw = buildDataCodewords(utf8, ver, DATA_CW_L[ver]);
        byte[] allCw = interleaveWithEcc(dataCw, ver);
        int size = 17 + ver * 4;
        boolean[][] modules = new boolean[size][size];
        boolean[][] isFunc = new boolean[size][size];

        drawFunctionPatterns(modules, isFunc, ver, size);
        placeCodewords(modules, isFunc, allCw, size);

        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        boolean[][] trial = new boolean[size][size];
        for (int mask = 0; mask < 8; mask++) {
            applyMask(modules, isFunc, trial, mask, size);
            drawFormatBits(trial, mask, size);
            if (ver >= 7) drawVersionBits(trial, ver, size);
            int pen = evaluatePenalty(trial, size);
            if (pen < bestPenalty) {
                bestPenalty = pen;
                bestMask = mask;
            }
        }

        boolean[][] finalMat = new boolean[size][size];
        applyMask(modules, isFunc, finalMat, bestMask, size);
        drawFormatBits(finalMat, bestMask, size);
        if (ver >= 7) drawVersionBits(finalMat, ver, size);
        return finalMat;
    }

    /**
     * Renders {@code text} as a crisp PNG image of at least {@code targetSizePx} pixels wide/tall
     * using integer module scaling and a {@code quietZone}-module white border.
     */
    static byte[] toPngBytes(String text, int targetSizePx, int quietZone) {
        boolean[][] mat = encode(text);
        if (mat == null) return null;
        int n = mat.length;
        int q = Math.max(0, quietZone);
        int totalUnits = n + q * 2;
        int scale = Math.max(1, targetSizePx / Math.max(1, totalUnits));
        int pxSize = totalUnits * scale;
        BufferedImage img = new BufferedImage(pxSize, pxSize, BufferedImage.TYPE_INT_ARGB);
        for (int py = 0; py < pxSize; py++) {
            int my = (py / scale) - q;
            for (int px = 0; px < pxSize; px++) {
                int mx = (px / scale) - q;
                boolean dark = my >= 0 && my < n && mx >= 0 && mx < n && mat[my][mx];
                img.setRGB(px, py, dark ? 0xFF000000 : 0xFFFFFFFF);
            }
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            if (!ImageIO.write(img, "png", baos)) return null;
            return baos.toByteArray();
        } catch (IOException ignored) {
            return null;
        }
    }

    /**
     * Renders {@code text} directly into a {@code 128×128} Minecraft map buffer ({@link QrMap#SIZE}),
     * with integer module scaling centered inside a clean white quiet zone.
     */
    static byte[] toMapPixels(String text) {
        boolean[][] mat = encode(text);
        if (mat == null) return null;
        int n = mat.length;
        int usable = QrMap.SIZE - 8; // at least 4px white quiet border on all sides
        int scale = Math.max(1, usable / n);
        int core = n * scale;
        if (core > QrMap.SIZE) return null;
        int offset = (QrMap.SIZE - core) / 2;

        byte[] pixels = new byte[QrMap.SIZE * QrMap.SIZE];
        Arrays.fill(pixels, QrMap.WHITE);
        for (int my = 0; my < n; my++) {
            for (int mx = 0; mx < n; mx++) {
                if (!mat[my][mx]) continue;
                int y0 = offset + my * scale;
                int x0 = offset + mx * scale;
                for (int dy = 0; dy < scale; dy++) {
                    int row = (y0 + dy) * QrMap.SIZE;
                    for (int dx = 0; dx < scale; dx++) {
                        pixels[row + x0 + dx] = QrMap.BLACK;
                    }
                }
            }
        }
        return pixels;
    }

    private static byte[] buildDataCodewords(byte[] utf8, int ver, int totalDataCw) {
        byte[] bits = new byte[totalDataCw * 8];
        int bitLen = 0;
        bitLen = appendBits(bits, bitLen, 4, 4); // Byte mode
        bitLen = appendBits(bits, bitLen, utf8.length, ver >= 10 ? 16 : 8);
        for (byte b : utf8) {
            bitLen = appendBits(bits, bitLen, b & 0xFF, 8);
        }
        int term = Math.min(4, bits.length - bitLen);
        bitLen = appendBits(bits, bitLen, 0, term);
        while ((bitLen % 8) != 0) bitLen++;

        byte[] cw = new byte[totalDataCw];
        int idx = 0;
        for (int i = 0; i < bitLen; i += 8) {
            int val = 0;
            for (int k = 0; k < 8; k++) val = (val << 1) | bits[i + k];
            cw[idx++] = (byte) val;
        }
        int pad = 0;
        while (idx < totalDataCw) {
            cw[idx++] = (pad++ & 1) == 0 ? (byte) 0xEC : (byte) 0x11;
        }
        return cw;
    }

    private static int appendBits(byte[] bits, int pos, int val, int count) {
        for (int i = count - 1; i >= 0; i--) {
            bits[pos++] = (byte) ((val >>> i) & 1);
        }
        return pos;
    }

    private static byte[] interleaveWithEcc(byte[] dataCw, int ver) {
        int g1 = G1_BLOCKS_L[ver], d1 = G1_DATA_L[ver];
        int g2 = G2_BLOCKS_L[ver], d2 = G2_DATA_L[ver];
        int ecLen = EC_PER_BLOCK_L[ver];
        int totalBlocks = g1 + g2;
        byte[][] dataBlocks = new byte[totalBlocks][];
        byte[][] ecBlocks = new byte[totalBlocks][];
        int[] gen = rsGenerator(ecLen);

        int offset = 0;
        int maxData = Math.max(d1, d2);
        for (int b = 0; b < totalBlocks; b++) {
            int len = b < g1 ? d1 : d2;
            byte[] block = new byte[len];
            System.arraycopy(dataCw, offset, block, 0, len);
            offset += len;
            dataBlocks[b] = block;
            ecBlocks[b] = rsRemainder(block, gen);
        }

        byte[] out = new byte[dataCw.length + totalBlocks * ecLen];
        int pos = 0;
        for (int i = 0; i < maxData; i++) {
            for (int b = 0; b < totalBlocks; b++) {
                if (i < dataBlocks[b].length) out[pos++] = dataBlocks[b][i];
            }
        }
        for (int i = 0; i < ecLen; i++) {
            for (int b = 0; b < totalBlocks; b++) {
                out[pos++] = ecBlocks[b][i];
            }
        }
        return out;
    }

    private static int[] rsGenerator(int degree) {
        int[] res = new int[degree];
        res[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                res[j] = gfMul(res[j], root);
                if (j + 1 < degree) res[j] ^= res[j + 1];
            }
            root = gfMul(root, 2);
        }
        return res;
    }

    private static byte[] rsRemainder(byte[] data, int[] gen) {
        int deg = gen.length;
        int[] rem = new int[deg];
        for (byte datum : data) {
            int factor = (datum & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, deg - 1);
            rem[deg - 1] = 0;
            for (int j = 0; j < deg; j++) rem[j] ^= gfMul(gen[j], factor);
        }
        byte[] out = new byte[deg];
        for (int i = 0; i < deg; i++) out[i] = (byte) rem[i];
        return out;
    }

    private static int gfMul(int x, int y) {
        if (x == 0 || y == 0) return 0;
        return GF_EXP[GF_LOG[x] + GF_LOG[y]];
    }

    private static void drawFunctionPatterns(boolean[][] mod, boolean[][] isFunc, int ver, int size) {
        for (int i = 0; i < size; i++) {
            setFunc(mod, isFunc, 6, i, (i & 1) == 0);
            setFunc(mod, isFunc, i, 6, (i & 1) == 0);
        }
        drawFinder(mod, isFunc, 3, 3, size);
        drawFinder(mod, isFunc, size - 4, 3, size);
        drawFinder(mod, isFunc, 3, size - 4, size);

        int[] coords = ALIGN_COORDS[ver];
        for (int i = 0; i < coords.length; i++) {
            for (int j = 0; j < coords.length; j++) {
                boolean skip = (i == 0 && j == 0)
                        || (i == 0 && j == coords.length - 1)
                        || (i == coords.length - 1 && j == 0);
                if (!skip) drawAlignment(mod, isFunc, coords[i], coords[j]);
            }
        }

        for (int i = 0; i <= 8; i++) {
            if (i != 6) {
                setFunc(mod, isFunc, 8, i, false);
                setFunc(mod, isFunc, i, 8, false);
            }
        }
        for (int i = size - 8; i < size; i++) setFunc(mod, isFunc, 8, i, false);
        for (int i = size - 7; i < size; i++) setFunc(mod, isFunc, i, 8, false);
        setFunc(mod, isFunc, size - 8, 8, true);

        if (ver >= 7) {
            for (int i = 0; i < 6; i++) {
                for (int j = 0; j < 3; j++) {
                    setFunc(mod, isFunc, i, size - 11 + j, false);
                    setFunc(mod, isFunc, size - 11 + j, i, false);
                }
            }
        }
    }

    private static void setFunc(boolean[][] mod, boolean[][] isFunc, int y, int x, boolean dark) {
        mod[y][x] = dark;
        isFunc[y][x] = true;
    }

    private static void drawFinder(boolean[][] mod, boolean[][] isFunc, int cy, int cx, int size) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int yy = cy + dy, xx = cx + dx;
                if (yy < 0 || yy >= size || xx < 0 || xx >= size) continue;
                int dist = Math.max(Math.abs(dy), Math.abs(dx));
                setFunc(mod, isFunc, yy, xx, dist != 2 && dist != 4);
            }
        }
    }

    private static void drawAlignment(boolean[][] mod, boolean[][] isFunc, int cy, int cx) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                int dist = Math.max(Math.abs(dy), Math.abs(dx));
                setFunc(mod, isFunc, cy + dy, cx + dx, dist != 1);
            }
        }
    }

    private static void placeCodewords(boolean[][] mod, boolean[][] isFunc, byte[] allCw, int size) {
        int bitIdx = 0;
        int totalBits = allCw.length * 8;
        boolean upward = true;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int step = 0; step < size; step++) {
                int y = upward ? (size - 1 - step) : step;
                for (int colOffset = 0; colOffset < 2; colOffset++) {
                    int x = right - colOffset;
                    if (isFunc[y][x]) continue;
                    boolean dark = false;
                    if (bitIdx < totalBits) {
                        dark = ((allCw[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1) != 0;
                        bitIdx++;
                    }
                    mod[y][x] = dark;
                }
            }
            upward = !upward;
        }
    }

    private static void applyMask(boolean[][] src, boolean[][] isFunc, boolean[][] dst, int mask, int size) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (isFunc[y][x]) {
                    dst[y][x] = src[y][x];
                    continue;
                }
                boolean inv;
                switch (mask) {
                    case 0: inv = ((y + x) % 2) == 0; break;
                    case 1: inv = (y % 2) == 0; break;
                    case 2: inv = (x % 3) == 0; break;
                    case 3: inv = ((y + x) % 3) == 0; break;
                    case 4: inv = (((y / 2) + (x / 3)) % 2) == 0; break;
                    case 5: inv = ((y * x) % 2 + (y * x) % 3) == 0; break;
                    case 6: inv = (((y * x) % 2 + (y * x) % 3) % 2) == 0; break;
                    default: inv = ((((y + x) % 2) + ((y * x) % 3)) % 2) == 0; break;
                }
                dst[y][x] = src[y][x] ^ inv;
            }
        }
    }

    private static void drawFormatBits(boolean[][] mod, int mask, int size) {
        int data = (1 << 3) | mask; // EC Level L = 01
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ (((rem >>> 9) & 1) * 0x537);
        int bits = ((data << 10) | rem) ^ 0x5412;

        for (int i = 0; i <= 5; i++) mod[i][8] = ((bits >>> i) & 1) != 0;
        mod[7][8] = ((bits >>> 6) & 1) != 0;
        mod[8][8] = ((bits >>> 7) & 1) != 0;
        mod[8][7] = ((bits >>> 8) & 1) != 0;
        for (int i = 9; i < 15; i++) mod[8][14 - i] = ((bits >>> i) & 1) != 0;

        for (int i = 0; i < 8; i++) mod[8][size - 1 - i] = ((bits >>> i) & 1) != 0;
        for (int i = 8; i < 15; i++) mod[size - 15 + i][8] = ((bits >>> i) & 1) != 0;
        mod[size - 8][8] = true;
    }

    private static void drawVersionBits(boolean[][] mod, int ver, int size) {
        int rem = ver;
        for (int i = 0; i < 12; i++) rem = (rem << 1) ^ (((rem >>> 11) & 1) * 0x1F25);
        int bits = (ver << 12) | rem;
        for (int i = 0; i < 18; i++) {
            boolean bit = ((bits >>> i) & 1) != 0;
            int a = size - 11 + (i % 3);
            int b = i / 3;
            mod[b][a] = bit;
            mod[a][b] = bit;
        }
    }

    private static int evaluatePenalty(boolean[][] mod, int size) {
        int pen = 0;
        for (int y = 0; y < size; y++) {
            int run = 1;
            for (int x = 1; x < size; x++) {
                if (mod[y][x] == mod[y][x - 1]) {
                    run++;
                    if (run == 5) pen += 3;
                    else if (run > 5) pen += 1;
                } else {
                    run = 1;
                }
            }
        }
        for (int x = 0; x < size; x++) {
            int run = 1;
            for (int y = 1; y < size; y++) {
                if (mod[y][x] == mod[y - 1][x]) {
                    run++;
                    if (run == 5) pen += 3;
                    else if (run > 5) pen += 1;
                } else {
                    run = 1;
                }
            }
        }
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = mod[y][x];
                if (c == mod[y][x + 1] && c == mod[y + 1][x] && c == mod[y + 1][x + 1]) pen += 3;
            }
        }
        return pen;
    }
}
