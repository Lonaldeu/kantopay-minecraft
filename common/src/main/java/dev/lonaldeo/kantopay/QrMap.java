package dev.lonaldeo.kantopay;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.Base64;

/**
 * Pure-Java decoder that turns a PayMongo QR Ph {@code data:image/png;base64,...} URI into a
 * 128x128 Minecraft map pixel buffer ({@code byte[16384]}), using standard Minecraft map palette
 * indices compatible with every version from 1.8 through 26.2.
 */
final class QrMap {

    static final int SIZE = 128;
    static final byte WHITE = (byte) 34; // SNOW base color (id 8) * 4 + shade 2 = #FFFFFF
    static final byte BLACK = (byte) 119; // COLOR_BLACK base color (id 29) * 4 + shade 3 = #191919

    // Representative base MapColors present across 1.8 -> latest, expanded with the 4 standard
    // brightness multipliers (180, 220, 255, 135) / 255 for accurate matching of QRPh center badges.
    private static final int[] BASE_ID = {
            8,   // SNOW (white)
            29,  // COLOR_BLACK
            28,  // COLOR_RED
            27,  // COLOR_GREEN
            25,  // COLOR_BLUE
            18,  // COLOR_YELLOW
            15,  // COLOR_ORANGE
            24,  // COLOR_PURPLE
            23,  // COLOR_CYAN
            22,  // COLOR_GRAY
            21,  // COLOR_LIGHT_GRAY
            17   // COLOR_LIGHT_BLUE
    };
    private static final int[] BASE_RGB = {
            0xFFFFFF,
            0x191919,
            0x993333,
            0x667F33,
            0x334CB2,
            0xE5E533,
            0xD87F33,
            0x7F3FB2,
            0x4C7F99,
            0x4C4C4C,
            0x999999,
            0x6699D8
    };
    private static final int[] SHADE_MUL = {180, 220, 255, 135};
    private static final byte[] PALETTE_BYTES;
    private static final int[] PALETTE_RGB;

    static {
        int n = BASE_ID.length * 4;
        PALETTE_BYTES = new byte[n];
        PALETTE_RGB = new int[n];
        int k = 0;
        for (int i = 0; i < BASE_ID.length; i++) {
            int base = BASE_RGB[i];
            int br = (base >> 16) & 0xFF;
            int bg = (base >> 8) & 0xFF;
            int bb = base & 0xFF;
            for (int shade = 0; shade < 4; shade++) {
                int mul = SHADE_MUL[shade];
                int r = (br * mul) / 255;
                int g = (bg * mul) / 255;
                int b = (bb * mul) / 255;
                PALETTE_BYTES[k] = (byte) (BASE_ID[i] * 4 + shade);
                PALETTE_RGB[k] = (r << 16) | (g << 8) | b;
                k++;
            }
        }
    }

    private QrMap() {
    }

    /**
     * Decodes a {@code data:image/...;base64,...} image URI into raw PNG bytes if valid, or null.
     */
    static byte[] decodeDataUriPngBytes(String dataUri) {
        if (dataUri == null) return null;
        String s = dataUri.trim();
        if (!s.startsWith("data:image/png")) return null;
        int comma = s.indexOf(',');
        if (comma <= 0 || !s.substring(0, comma).toLowerCase().contains(";base64")) return null;
        String b64 = s.substring(comma + 1).replaceAll("\\s+", "");
        if (b64.isEmpty()) return null;
        try {
            byte[] raw = Base64.getDecoder().decode(b64);
            if (raw.length < 8 || (raw[0] & 0xFF) != 0x89 || raw[1] != 0x50 || raw[2] != 0x4E || raw[3] != 0x47) {
                return null;
            }
            return raw;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Encodes an arbitrary checkout URL into a 128x128 Minecraft map pixel buffer using
     * {@link QrCode}, or returns {@code null} if the URL is empty or too long.
     */
    static byte[] encodeUrl(String url) {
        return QrCode.toMapPixels(url);
    }

    /**
     * Decodes a {@code data:image/...;base64,...} image URI into 128x128 Minecraft map bytes, or
     * returns null if the input is not a valid base64 image.
     */
    static byte[] decodeDataUri(String dataUri) {
        if (dataUri == null) return null;
        String s = dataUri.trim();
        if (!s.startsWith("data:image/")) return null;
        int comma = s.indexOf(',');
        if (comma <= 0 || !s.substring(0, comma).toLowerCase().contains(";base64")) return null;
        String b64 = s.substring(comma + 1).replaceAll("\\s+", "");
        if (b64.isEmpty()) return null;
        try {
            byte[] raw = Base64.getDecoder().decode(b64);
            try (javax.imageio.stream.ImageInputStream iis =
                    new javax.imageio.stream.MemoryCacheImageInputStream(new ByteArrayInputStream(raw))) {
                java.util.Iterator<javax.imageio.ImageReader> readers = ImageIO.getImageReaders(iis);
                if (!readers.hasNext()) return null;
                javax.imageio.ImageReader reader = readers.next();
                try {
                    reader.setInput(iis, true, true);
                    int w = reader.getWidth(0);
                    int h = reader.getHeight(0);
                    if (w <= 0 || h <= 0 || w > 2048 || h > 2048) return null;
                    BufferedImage img = reader.read(0);
                    if (img == null) return null;
                    return toMapPixels(img);
                } finally {
                    reader.dispose();
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    static byte[] toMapPixels(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();

        // PayMongo QRPh PNGs include generous white quiet-zone padding. Trim outer white margin
        // first so the scannable QR code fills 116x116 inside a clean 6px white border.
        int minX = w, minY = h, maxX = -1, maxY = -1;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int argb = img.getRGB(x, y);
                int a = (argb >>> 24) & 0xFF;
                if (a < 64) continue;
                int r = (argb >> 16) & 0xFF;
                int g = (argb >> 8) & 0xFF;
                int b = argb & 0xFF;
                if (r < 245 || g < 245 || b < 245) {
                    if (x < minX) minX = x;
                    if (y < minY) minY = y;
                    if (x > maxX) maxX = x;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX < minX || maxY < minY) {
            minX = 0;
            minY = 0;
            maxX = w - 1;
            maxY = h - 1;
        }

        int srcW = maxX - minX + 1;
        int srcH = maxY - minY + 1;
        int pad = 6;
        int inner = SIZE - pad * 2; // 116x116 scannable core

        byte[] pixels = new byte[SIZE * SIZE];
        for (int i = 0; i < pixels.length; i++) pixels[i] = WHITE;

        boolean downsample = srcW > inner || srcH > inner;
        for (int py = 0; py < inner; py++) {
            int dstRow = (py + pad) * SIZE + pad;
            if (!downsample) {
                int sy = Math.min(h - 1, minY + (py * srcH) / inner);
                for (int px = 0; px < inner; px++) {
                    int sx = Math.min(w - 1, minX + (px * srcW) / inner);
                    pixels[dstRow + px] = nearestColor(img.getRGB(sx, sy));
                }
            } else {
                int y0 = minY + (py * srcH) / inner;
                int y1 = Math.min(maxY + 1, Math.max(y0 + 1, minY + ((py + 1) * srcH + inner - 1) / inner));
                for (int px = 0; px < inner; px++) {
                    int x0 = minX + (px * srcW) / inner;
                    int x1 = Math.min(maxX + 1, Math.max(x0 + 1, minX + ((px + 1) * srcW + inner - 1) / inner));
                    pixels[dstRow + px] = areaSampleColor(img, x0, y0, x1, y1);
                }
            }
        }
        return pixels;
    }

    // Averages all source pixels falling inside the target map cell so high-version QR modules
    // don't shimmer or drop out under scaling, then snaps to crisp black/white or center badge color.
    private static byte areaSampleColor(BufferedImage img, int x0, int y0, int x1, int y1) {
        long rSum = 0, gSum = 0, bSum = 0, count = 0;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                int argb = img.getRGB(x, y);
                int a = (argb >>> 24) & 0xFF;
                int r = (argb >> 16) & 0xFF;
                int g = (argb >> 8) & 0xFF;
                int b = argb & 0xFF;
                if (a < 255) {
                    r = (r * a + 255 * (255 - a)) / 255;
                    g = (g * a + 255 * (255 - a)) / 255;
                    b = (b * a + 255 * (255 - a)) / 255;
                }
                rSum += r;
                gSum += g;
                bSum += b;
                count++;
            }
        }
        if (count == 0) return WHITE;
        int avgR = (int) (rSum / count);
        int avgG = (int) (gSum / count);
        int avgB = (int) (bSum / count);
        return nearestRgb(avgR, avgG, avgB);
    }

    private static byte nearestColor(int argb) {
        int a = (argb >>> 24) & 0xFF;
        if (a < 64) return WHITE;
        int r = (argb >> 16) & 0xFF;
        int g = (argb >> 8) & 0xFF;
        int b = argb & 0xFF;
        // Blend partial alpha against white background.
        if (a < 255) {
            r = (r * a + 255 * (255 - a)) / 255;
            g = (g * a + 255 * (255 - a)) / 255;
            b = (b * a + 255 * (255 - a)) / 255;
        }
        return nearestRgb(r, g, b);
    }

    private static byte nearestRgb(int r, int g, int b) {
        // Crisp monochrome threshold for QR modules so anti-aliased edges don't turn fuzzy grey.
        if (r > 230 && g > 230 && b > 230) return WHITE;
        if (r < 45 && g < 45 && b < 45) return BLACK;
        // Neutral grey pixels from downsampling snap toward crisp black/white for scanner contrast.
        int maxC = Math.max(r, Math.max(g, b));
        int minC = Math.min(r, Math.min(g, b));
        if (maxC - minC < 18) {
            int luma = (r * 299 + g * 587 + b * 114) / 1000;
            return luma < 140 ? BLACK : WHITE;
        }

        int bestIdx = 0;
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < PALETTE_RGB.length; i++) {
            int pr = (PALETTE_RGB[i] >> 16) & 0xFF;
            int pg = (PALETTE_RGB[i] >> 8) & 0xFF;
            int pb = PALETTE_RGB[i] & 0xFF;
            int dr = r - pr, dg = g - pg, db = b - pb;
            int d = dr * dr + dg * dg + db * db;
            if (d < bestDist) {
                bestDist = d;
                bestIdx = i;
            }
        }
        return PALETTE_BYTES[bestIdx];
    }
}
