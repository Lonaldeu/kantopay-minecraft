package dev.lonaldeo.kantopay;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two lines a buyer reads about their delivery: the "delivered" message, and the notice
 * that a purchase waits for inventory space. Both decide what a player believes about their
 * payment, so their wording and their conditions are pinned here.
 */
class DeliveryNoticeTest {

    // Reward-message

    @Test
    void oldDefaultBecomesTheNewOneAndNamesTheProduct() {
        assertEquals("&aYour VIP Rank has been delivered! &7Thank you.",
                DeliveryPoller.rewardMessage(DeliveryPoller.OLD_REWARD_MESSAGE,
                        Collections.singleton("VIP Rank"), 3));
    }

    @Test
    void severalProductsAreJoinedAndNoneReadsPurchase() {
        String t = DeliveryPoller.REWARD_MESSAGE;
        assertEquals("&aYour VIP, Key has been delivered! &7Thank you.",
                DeliveryPoller.rewardMessage(t, new LinkedHashSet<>(Arrays.asList("VIP", "Key")), 2));
        assertEquals("&aYour purchase has been delivered! &7Thank you.",
                DeliveryPoller.rewardMessage(t, Collections.<String>emptySet(), 1));
    }

    @Test
    void customMessagePreservedWithCount() {
        assertEquals("&bThanks! 2 rewards for VIP",
                DeliveryPoller.rewardMessage("&bThanks! {count} rewards for {product}",
                        Collections.singleton("VIP"), 2));
    }

    @Test
    void productNameEscapedForTags() {
        assertEquals("<green>Your \\<red>VIP arrived",
                DeliveryPoller.rewardMessage("<green>Your {product} arrived",
                        Collections.singleton("<red>VIP"), 1));
    }

    // WaitingForSpace

    private static Delivery delivery(int slots, int delay, String createdAt) {
        JsonObject o = new JsonObject();
        o.addProperty("id", "d1");
        o.addProperty("command", "give Steve diamond 64");
        o.addProperty("player", "Steve");
        o.addProperty("slots", slots);
        o.addProperty("delay", delay);
        if (createdAt != null) o.addProperty("created_at", createdAt);
        return Delivery.parse(o);
    }

    // Only presence and the free-slot count matter here; every other call answers null.
    private static Platform platform(boolean online, int free) {
        return (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[]{Platform.class},
                (proxy, m, args) -> "isOnline".equals(m.getName()) ? online
                        : "freeSlots".equals(m.getName()) ? free : null);
    }

    @Test
    void waitsForSpaceOnlyWhenOnlineDueAndShortOfRoom() {
        Delivery d = delivery(2, 0, null);
        assertTrue(d.waitingForSpace(platform(true, 1)));
        assertFalse(d.waitingForSpace(platform(true, 2)), "enough room: it runs");
        assertFalse(d.waitingForSpace(platform(false, 0)), "offline: they cannot fix it now");
        assertFalse(d.waitingForSpace(platform(true, -1)), "a proxy cannot see inventories");
        assertFalse(delivery(0, 0, null).waitingForSpace(platform(true, 0)), "not an item delivery");
    }

    // Removals (/rewards/revocations)

    // A row as /rewards/revocations sends it: no requires_online, no slots, no delay.
    private static JsonObject removalRow() {
        JsonObject o = new JsonObject();
        o.addProperty("id", "r1");
        o.addProperty("command", "lp user Steve parent remove vip");
        o.addProperty("player", "Steve");
        o.addProperty("product_name", "VIP");
        o.addProperty("reason", "refunded");
        return o;
    }

    @Test
    void removalRunsOfflineWhileGrantWaits() {
        Delivery removal = Delivery.parse(removalRow(), true);
        assertTrue(removal.revoke);
        assertEquals("refunded", removal.reason);
        assertEquals(null, removal.heldReason(platform(false, -1)), "the feed sends no holds");

        Delivery grant = Delivery.parse(removalRow());
        assertFalse(grant.revoke);
        assertEquals(null, grant.reason);
        assertEquals("player 'Steve' is offline", grant.heldReason(platform(false, -1)),
                "a grant missing requires_online still holds, as before");
    }

    @Test
    void removalHonorsApiHold() {
        JsonObject o = removalRow();
        o.addProperty("requires_online", true);
        assertEquals("player 'Steve' is offline", Delivery.parse(o, true).heldReason(platform(false, -1)));
        o.remove("reason");
        assertEquals("removed", Delivery.parse(o, true).reason, "no reason still says what it is");
    }

    @Test
    void nextCheckIsClampedAndAbsentMeansDefault() {
        JsonObject o = new JsonObject();
        assertEquals(0L, DeliveryPoller.nextCheckMs(o));
        assertEquals(0L, DeliveryPoller.nextCheckMs(null));
        o.addProperty("next_check", 30);
        assertEquals(30_000L, DeliveryPoller.nextCheckMs(o));
        o.addProperty("next_check", 1);
        assertEquals(5_000L, DeliveryPoller.nextCheckMs(o));
        o.addProperty("next_check", 99_999);
        assertEquals(3_600_000L, DeliveryPoller.nextCheckMs(o));
    }

    @Test
    void delayedDeliveryNotMarkedWaitingForSpace() {
        String anHourAgo = java.time.Instant.now().minusSeconds(3600).toString();
        assertFalse(delivery(1, 7200, anHourAgo).waitingForSpace(platform(true, 0)), "due in an hour");
        assertTrue(delivery(1, 60, anHourAgo).waitingForSpace(platform(true, 0)), "already due");
    }
}
