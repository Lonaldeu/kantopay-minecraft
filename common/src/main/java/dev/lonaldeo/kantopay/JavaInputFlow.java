package dev.lonaldeo.kantopay;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Pure-Java in-game chat/click input state machine for Java Edition checkout inputs
 * (when Bedrock Geyser Forms are not available) and promo/gift-card code prompts.
 */
final class JavaInputFlow {

    private static final long SESSION_TTL_MS = 90_000L;
    private static final Pattern EMAIL_RE = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    interface Outcome {
        void onComplete(Map<String, String> values);
        void onError(String message);
    }

    static final class Session {
        final String productName;
        final List<ShopData.CheckoutInput> inputs;
        final Consumer<Map<String, String>> onComplete;
        final Consumer<String> singleCodeCallback;
        final String singleCodeKind;
        final Map<String, String> collected = new LinkedHashMap<>();
        int index;
        volatile long updatedAt;

        Session(String productName, List<ShopData.CheckoutInput> inputs, Consumer<Map<String, String>> onComplete) {
            this.productName = productName;
            this.inputs = inputs;
            this.onComplete = onComplete;
            this.singleCodeCallback = null;
            this.singleCodeKind = null;
            this.updatedAt = System.currentTimeMillis();
        }

        Session(String singleCodeKind, Consumer<String> singleCodeCallback) {
            this.productName = null;
            this.inputs = Collections.emptyList();
            this.onComplete = null;
            this.singleCodeCallback = singleCodeCallback;
            this.singleCodeKind = singleCodeKind;
            this.updatedAt = System.currentTimeMillis();
        }

        boolean isExpired() {
            return System.currentTimeMillis() - updatedAt > SESSION_TTL_MS;
        }

        boolean isCodePrompt() {
            return singleCodeCallback != null;
        }

        ShopData.CheckoutInput currentInput() {
            return index >= 0 && index < inputs.size() ? inputs.get(index) : null;
        }
    }

    static final class StepResult {
        final boolean handled;
        final boolean cancelled;
        final boolean completed;
        final String error;
        final Session nextSession;

        StepResult(boolean handled, boolean cancelled, boolean completed, String error, Session nextSession) {
            this.handled = handled;
            this.cancelled = cancelled;
            this.completed = completed;
            this.error = error;
            this.nextSession = nextSession;
        }
    }

    private final Map<String, Session> active = new ConcurrentHashMap<>();

    private void pruneExpiredIfLarge() {
        if (active.size() <= 64) return;
        active.entrySet().removeIf(e -> e.getValue().isExpired());
    }

    void clear() {
        active.clear();
    }

    Session startCheckoutInputs(String playerName, ShopData.CatalogProduct product,
                                Consumer<Map<String, String>> onComplete) {
        if (playerName == null || playerName.isEmpty() || product == null || product.checkoutInputs.isEmpty()) {
            return null;
        }
        pruneExpiredIfLarge();
        Session s = new Session(product.name == null ? product.id : product.name,
                product.checkoutInputs, onComplete);
        active.put(playerName.toLowerCase(Locale.ROOT), s);
        return s;
    }

    Session startCodePrompt(String playerName, String kind, Consumer<String> onCode) {
        if (playerName == null || playerName.isEmpty() || onCode == null) return null;
        pruneExpiredIfLarge();
        Session s = new Session(kind == null ? "code" : kind, onCode);
        active.put(playerName.toLowerCase(Locale.ROOT), s);
        return s;
    }

    boolean hasActive(String playerName) {
        if (active.isEmpty() || playerName == null || playerName.isEmpty()) return false;
        String key = playerName.toLowerCase(Locale.ROOT);
        Session s = active.get(key);
        if (s == null) return false;
        if (s.isExpired()) {
            active.remove(key, s);
            return false;
        }
        return true;
    }

    Session getActive(String playerName) {
        if (playerName == null || playerName.isEmpty()) return null;
        String key = playerName.toLowerCase(Locale.ROOT);
        Session s = active.get(key);
        if (s != null && s.isExpired()) {
            active.remove(key, s);
            return null;
        }
        return s;
    }

    void forget(String playerName) {
        if (playerName != null && !playerName.isEmpty()) {
            active.remove(playerName.toLowerCase(Locale.ROOT));
        }
    }

    StepResult submit(String playerName, String rawAnswer) {
        if (playerName == null || playerName.isEmpty()) {
            return new StepResult(false, false, false, null, null);
        }
        String key = playerName.toLowerCase(Locale.ROOT);
        Session s = active.get(key);
        if (s == null) {
            return new StepResult(false, false, false, null, null);
        }
        if (s.isExpired()) {
            active.remove(key, s);
            return new StepResult(false, false, false, null, null);
        }
        String answer = rawAnswer == null ? "" : rawAnswer.trim();
        if ("cancel".equalsIgnoreCase(answer) || "abort".equalsIgnoreCase(answer) || "quit".equalsIgnoreCase(answer)) {
            active.remove(key, s);
            return new StepResult(true, true, false, null, null);
        }

        if (s.isCodePrompt()) {
            if (answer.isEmpty()) {
                return new StepResult(true, false, false, "&cPlease enter a code or type &fcancel&c.", s);
            }
            active.remove(key, s);
            Consumer<String> cb = s.singleCodeCallback;
            if (cb != null) cb.accept(answer);
            return new StepResult(true, false, true, null, null);
        }

        ShopData.CheckoutInput ci = s.currentInput();
        if (ci == null) {
            active.remove(key, s);
            return new StepResult(false, false, false, null, null);
        }

        String normalized = normalizeAnswer(ci, answer);
        String err = validateAnswer(ci, normalized);
        if (err != null) {
            s.updatedAt = System.currentTimeMillis();
            return new StepResult(true, false, false, err, s);
        }

        if (!normalized.isEmpty()) {
            s.collected.put(ci.key, normalized);
        } else if (ci.defaultValue != null && !ci.defaultValue.isEmpty()) {
            s.collected.put(ci.key, ci.defaultValue);
        }

        s.index++;
        s.updatedAt = System.currentTimeMillis();
        if (s.index >= s.inputs.size()) {
            active.remove(key, s);
            Map<String, String> done = new LinkedHashMap<>(s.collected);
            if (s.onComplete != null) s.onComplete.accept(done);
            return new StepResult(true, false, true, null, null);
        }
        return new StepResult(true, false, false, null, s);
    }

    private static String normalizeAnswer(ShopData.CheckoutInput ci, String raw) {
        if ("skip".equalsIgnoreCase(raw) || "-".equals(raw)) return "";
        String t = ci.type == null ? "text" : ci.type.trim().toLowerCase(Locale.ROOT);
        if ("checkbox".equals(t) || "boolean".equals(t) || "bool".equals(t) || "toggle".equals(t)) {
            if ("yes".equalsIgnoreCase(raw) || "y".equalsIgnoreCase(raw) || "1".equals(raw) || "on".equalsIgnoreCase(raw) || "true".equalsIgnoreCase(raw)) {
                return "true";
            }
            if ("no".equalsIgnoreCase(raw) || "n".equalsIgnoreCase(raw) || "0".equals(raw) || "off".equalsIgnoreCase(raw) || "false".equalsIgnoreCase(raw)) {
                return "false";
            }
        }
        if (("select".equals(t) || "dropdown".equals(t)) && !ci.options.isEmpty()) {
            for (String opt : ci.options) {
                if (opt != null && opt.equalsIgnoreCase(raw)) return opt;
            }
        }
        return raw;
    }

    private static String validateAnswer(ShopData.CheckoutInput ci, String val) {
        String label = (ci.label != null && !ci.label.isEmpty()) ? ci.label : ci.key;
        String t = ci.type == null ? "text" : ci.type.trim().toLowerCase(Locale.ROOT);
        String effective = !val.isEmpty() ? val : (ci.defaultValue == null ? "" : ci.defaultValue);
        if (ci.required && effective.isEmpty()) {
            return "&c" + Chat.sanitize(label) + " is required.";
        }
        if (effective.isEmpty()) return null;
        if ("checkbox".equals(t) || "boolean".equals(t) || "bool".equals(t) || "toggle".equals(t)) {
            if (!"true".equals(effective) && !"false".equals(effective)) {
                return "&cEnter true/false or yes/no for &f" + Chat.sanitize(label) + "&c.";
            }
        } else if ("number".equals(t)) {
            try {
                Double.parseDouble(effective);
            } catch (NumberFormatException ignored) {
                return "&cPlease enter a valid number for &f" + Chat.sanitize(label) + "&c.";
            }
        } else if ("email".equals(t)) {
            if (!EMAIL_RE.matcher(effective).matches()) {
                return "&cPlease enter a valid email address for &f" + Chat.sanitize(label) + "&c.";
            }
        } else if (("select".equals(t) || "dropdown".equals(t)) && !ci.options.isEmpty()) {
            boolean found = false;
            for (String opt : ci.options) {
                if (opt != null && opt.equalsIgnoreCase(effective)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return "&cChoose one of the listed options for &f" + Chat.sanitize(label) + "&c.";
            }
        }
        return null;
    }
}
