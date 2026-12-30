package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class JavaInputFlowTest {

    @Test
    void sequentialCheckoutInputsValidateAndComplete() {
        JavaInputFlow flow = new JavaInputFlow();
        ShopData.CatalogProduct prod = new ShopData.CatalogProduct();
        prod.id = "custom_rank";
        prod.name = "Custom Rank";

        ShopData.CheckoutInput realm = new ShopData.CheckoutInput();
        realm.key = "realm";
        realm.label = "Realm";
        realm.type = "select";
        realm.required = true;
        realm.options.addAll(Arrays.asList("Survival", "Skyblock"));

        ShopData.CheckoutInput email = new ShopData.CheckoutInput();
        email.key = "email";
        email.label = "Email";
        email.type = "email";
        email.required = true;

        ShopData.CheckoutInput agree = new ShopData.CheckoutInput();
        agree.key = "agree";
        agree.label = "Accept Terms";
        agree.type = "boolean";
        agree.required = true;

        prod.checkoutInputs.addAll(Arrays.asList(realm, email, agree));

        AtomicReference<Map<String, String>> completed = new AtomicReference<>();
        assertNotNull(flow.startCheckoutInputs("Steve", prod, completed::set));
        assertTrue(flow.hasActive("steve"));

        JavaInputFlow.StepResult badOpt = flow.submit("Steve", "Factions");
        assertTrue(badOpt.handled);
        assertFalse(badOpt.completed);
        assertNotNull(badOpt.error);

        JavaInputFlow.StepResult r1 = flow.submit("Steve", "skyblock");
        assertTrue(r1.handled);
        assertNull(r1.error);
        assertEquals("email", r1.nextSession.currentInput().key);

        JavaInputFlow.StepResult badEmail = flow.submit("Steve", "not-an-email");
        assertNotNull(badEmail.error);

        JavaInputFlow.StepResult r2 = flow.submit("Steve", "steve@example.com");
        assertNull(r2.error);
        assertEquals("agree", r2.nextSession.currentInput().key);

        JavaInputFlow.StepResult r3 = flow.submit("Steve", "yes");
        assertTrue(r3.completed);
        assertFalse(flow.hasActive("Steve"));
        assertNotNull(completed.get());
        assertEquals("Skyblock", completed.get().get("realm"));
        assertEquals("steve@example.com", completed.get().get("email"));
        assertEquals("true", completed.get().get("agree"));
    }

    @Test
    void cancelAbortsAndCodePromptFiresCallback() {
        JavaInputFlow flow = new JavaInputFlow();
        AtomicReference<String> code = new AtomicReference<>();
        flow.startCodePrompt("Alex", "promo", code::set);
        JavaInputFlow.StepResult cancelled = flow.submit("Alex", "cancel");
        assertTrue(cancelled.handled);
        assertTrue(cancelled.cancelled);
        assertNull(code.get());
        assertFalse(flow.hasActive("Alex"));

        flow.startCodePrompt("Alex", "promo", code::set);
        JavaInputFlow.StepResult done = flow.submit("Alex", "VIP10");
        assertTrue(done.completed);
        assertEquals("VIP10", code.get());
    }
}
