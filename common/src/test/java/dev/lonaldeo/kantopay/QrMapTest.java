package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

public class QrMapTest {

    @Test
    void decodesBlackAndWhiteDataUriIntoContrastMapColors() throws Exception {
        BufferedImage img = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 128; y++) {
            for (int x = 0; x < 128; x++) {
                boolean topLeft = (x >= 10 && x < 64 && y >= 10 && y < 64);
                boolean bottomRightAnchor = (x >= 110 && x < 118 && y >= 110 && y < 118);
                img.setRGB(x, y, (topLeft || bottomRightAnchor) ? Color.BLACK.getRGB() : Color.WHITE.getRGB());
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, "png", baos));
        String dataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(baos.toByteArray());

        byte[] map = QrMap.decodeDataUri(dataUri);
        assertNotNull(map);
        assertEquals(128 * 128, map.length);
        // Quiet-zone padding (6px white margin), top-left dark block, and lower-left white area.
        assertEquals(QrMap.WHITE, map[2 * 128 + 2]);
        assertEquals(QrMap.BLACK, map[20 * 128 + 20]);
        assertEquals(QrMap.WHITE, map[95 * 128 + 20]);
    }

    @Test
    void rejectsNonDataUriOrGarbage() {
        assertNull(QrMap.decodeDataUri(null));
        assertNull(QrMap.decodeDataUri("https://example.com/qr.png"));
        assertNull(QrMap.decodeDataUri("data:image/png;base64,!!!not-base64!!!"));
    }

    @Test
    void boxFilterDownsamplesLargeQrCrisply() throws Exception {
        BufferedImage big = new BufferedImage(360, 360, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 360; y++) {
            for (int x = 0; x < 360; x++) {
                boolean dark = x >= 30 && x < 180 && y >= 30 && y < 180;
                big.setRGB(x, y, dark ? Color.BLACK.getRGB() : Color.WHITE.getRGB());
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(big, "png", baos));
        String dataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(baos.toByteArray());
        byte[] map = QrMap.decodeDataUri(dataUri);
        assertNotNull(map);
        assertEquals(QrMap.WHITE, map[2 * 128 + 2]);
        assertEquals(QrMap.BLACK, map[25 * 128 + 25]);
    }
}
