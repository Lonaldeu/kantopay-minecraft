package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class QrCodeTest {

    @Test
    void encodesMatrixWithFinderAndFormatSymmetry() {
        boolean[][] mat = QrCode.encode("https://kantopay.com/c/test-123");
        assertNotNull(mat);
        int n = mat.length;
        assertTrue(n >= 25);
        assertTrue(mat[n - 8][8], "dark module missing");
        assertTrue(mat[3][3] && mat[n - 4][3] && mat[3][n - 4], "finder centers missing");
        assertFalse(mat[1][1] || mat[1][n - 2] || mat[n - 2][1], "finder white ring broken");

        for (int i = 0; i <= 5; i++) {
            assertEquals(mat[i][8], mat[8][n - 1 - i], "format bit mismatch at " + i);
        }
        assertEquals(mat[7][8], mat[8][n - 7]);
        assertEquals(mat[8][8], mat[8][n - 8]);
        assertEquals(mat[8][7], mat[n - 7][8]);
        for (int i = 9; i < 15; i++) {
            assertEquals(mat[8][14 - i], mat[n - 15 + i][8], "format bit mismatch at " + i);
        }
    }

    @Test
    void rendersValidPngAndMapPixelsForShortAndLongUrls() throws Exception {
        byte[] png = QrCode.toPngBytes("https://kantopay.com/pay/xyz", 256, 4);
        assertNotNull(png);
        assertEquals((byte) 0x89, png[0]);
        assertEquals((byte) 'P', png[1]);
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
        assertNotNull(img);
        assertEquals(img.getWidth(), img.getHeight());
        assertTrue(img.getWidth() >= 120);

        String dataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(png);
        byte[] rawPng = QrMap.decodeDataUriPngBytes(dataUri);
        assertNotNull(rawPng);
        assertEquals(png.length, rawPng.length);
        assertNull(QrMap.decodeDataUriPngBytes("data:image/jpeg;base64,AAAA"));

        byte[] map = QrMap.encodeUrl("https://checkout.stripe.com/c/pay/cs_test_" + new String(new char[140]).replace('\0', 'a'));
        assertNotNull(map);
        assertEquals(QrMap.SIZE * QrMap.SIZE, map.length);
        assertEquals(QrMap.WHITE, map[0]);
    }

    @Test
    void shopEngineCartAddAdjustRemoveAndClear(@TempDir Path dir) {
        Platform.Config cfg = new Platform.Config() {
            @Override public String getString(String path, String def) { return def; }
            @Override public boolean getBoolean(String path, boolean def) { return def; }
            @Override public int getInt(String path, int def) { return def; }
            @Override public double getDouble(String path, double def) { return def; }
            @Override public List<String> getStringList(String path) { return Collections.emptyList(); }
        };
        Platform plat = new Platform() {
            private final Log log = new Log() {
                @Override public void info(String m) {}
                @Override public void warning(String m) {}
                @Override public void warning(String m, Throwable t) {}
                @Override public void severe(String m) {}
                @Override public void fine(String m) {}
            };
            @Override public Config config() { return cfg; }
            @Override public Config messages() { return cfg; }
            @Override public Config celebrations() { return cfg; }
            @Override public void reloadConfigs() {}
            @Override public File dataFolder() { return dir.toFile(); }
            @Override public boolean isEnabled() { return true; }
            @Override public String version() { return "test"; }
            @Override public String serverType() { return "Test"; }
            @Override public Log log() { return log; }
            @Override public boolean isOnline(String p) { return false; }
            @Override public int freeSlots(String p) { return 36; }
            @Override public String playerUuid(String p) { return null; }
            @Override public List<String> onlinePlayerNames() { return Collections.emptyList(); }
            @Override public String cannotRun(String cmd) { return null; }
            @Override public boolean dispatchConsole(String cmd) { return true; }
            @Override public void sendMessage(String p, String l) {}
            @Override public void broadcast(String l) {}
            @Override public void playSoundAll(String s) {}
            @Override public void celebrate(String p, Celebrations.Effects fx) {}
            @Override public void notifyStaff(String l) {}
            @Override public boolean isStaff(String p) { return false; }
            @Override public void async(Runnable r) {}
            @Override public Task asyncLater(Runnable r, long t) { return () -> {}; }
            @Override public void sync(Runnable r) { r.run(); }
            @Override public void syncLater(Runnable r, long t) {}
        };
        KantoPayCore core = new KantoPayCore(plat);
        try {
            assertTrue(core.shop.addToCart("Steve", "vip", null));
            assertTrue(core.shop.addToCart("Steve", "vip", null));
            assertTrue(core.shop.addToCart("Steve", "crate", "gold"));
            assertEquals(3, core.shop.cartCount("steve"));

            List<ShopEngine.CartItem> items = core.shop.cartItems("Steve");
            assertEquals(2, items.size());
            assertEquals(2, items.get(0).quantity);
            assertEquals("gold", items.get(1).variantId);

            assertTrue(core.shop.adjustCartQty("Steve", 0, -1));
            assertEquals(2, core.shop.cartCount("Steve"));
            assertTrue(core.shop.removeFromCart("Steve", 1));
            assertEquals(1, core.shop.cartItems("Steve").size());

            core.shop.clearCart("Steve");
            assertEquals(0, core.shop.cartCount("Steve"));
        } finally {
            core.audit.close();
        }
    }
}
