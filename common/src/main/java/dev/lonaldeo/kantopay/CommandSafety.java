package dev.lonaldeo.kantopay;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * The guard rails around anything this plugin hands to the console: the denylist, the admin
 * permission guard, the command allowlist, the player-name allowlist, and the order-metadata
 * variable expansion.
 *
 * Pure functions - no Bukkit state, no I/O.
 */
final class CommandSafety {

    private CommandSafety() {
    }

    // Builds the denylist from config. Entries are normalized the SAME way as incoming
    // commands (strip slashes + namespace, lowercase) so "op", "/op" and "minecraft:op"
    // all block the op command.
    static Set<String> denyRoots(Platform.Config config) {
        Set<String> roots = new HashSet<>();
        for (String r : listed(config.getStringList("command-denylist"), config, "command-denylist")) {
            String root = normalizeRoot(r);
            if (!root.isEmpty()) {
                roots.add(root);
            }
        }
        return roots;
    }

    // A bare yes/no word where a list belongs is not a command root: it means the list is off.
    private static final Set<String> NOT_ROOTS = new HashSet<>(Arrays.asList(
            "false", "off", "no", "none", "true", "on", "yes", "null", "~"));

    // What command-denylist or command-allowlist holds: a YAML list, or the same roots on one
    // line ("lp, give"), which is how an owner who leaves the brackets out writes it. That
    // line is text, not a list, and reading it as no list at all turned the allowlist off
    // (and, on a proxy or a mod loader, the denylist) without a word.
    //
    // The list is read by the caller with the key spelled out, which is how ConfigUpgradeTest
    // finds what the code reads for each shipped key.
    static List<String> listed(List<String> list, Platform.Config config, String key) {
        if (list != null && !list.isEmpty()) return list;
        String text = config.getString(key, "");
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String word : text.replaceAll("[\\[\\]'\"]", " ").split("[,\\s]+")) {
            if (!word.isEmpty() && !NOT_ROOTS.contains(word.toLowerCase(Locale.ROOT))) out.add(word);
        }
        return out;
    }

    // A tab, a line break, any control character or Unicode line separator.
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}\\u2028\\u2029\\u0085]+");

    // Strips leading slashes/whitespace and normalizes control chars to spaces so the guard
    // and server parse the command root identically.
    static String stripSlashes(String cmd) {
        String run = cmd == null ? "" : CONTROL.matcher(cmd).replaceAll(" ").trim();
        while (run.startsWith("/")) {
            run = run.substring(1).trim();
        }
        return run;
    }

    // Normalizes a command/root token to its bare root: trims, lowercases, strips all
    // leading slashes, and strips a namespace prefix ("minecraft:op" -> "op"). Used for
    // BOTH denylist config entries and incoming commands so the two compare symmetrically.
    static String normalizeRoot(String token) {
        if (token == null) return "";
        // Locale.ROOT, as Bukkit's command map does: on a Turkish JVM the default locale turns
        // "I" into a dotless "ı", so "OP" or "PERMISSION" would no longer match anything here
        // while the server still runs them.
        String t = token.trim().toLowerCase(Locale.ROOT);
        int i = 0;
        while (i < t.length() && t.charAt(i) == '/') {
            i++;
        }
        t = t.substring(i).trim();
        int colon = t.lastIndexOf(':');
        if (colon >= 0 && colon < t.length() - 1) {
            t = t.substring(colon + 1);
            // Essentials' "c:/lp" (say this in chat as them, which runs it) is still lp.
            while (t.startsWith("/")) {
                t = t.substring(1);
            }
        }
        return t;
    }

    // Returns the denylisted root if the command's first word matches the denylist, or the
    // first word of what a wrapper runs does ("sudo Notch op X" starts with sudo, and op is
    // on the owner's list). A safety net by command root: it cannot see a plugin alias that
    // maps to a denied command, nor a wrapper other than the ones adminGrant follows.
    static String matchDeniedRoot(String run, Set<String> denyRoots) {
        if (denyRoots.isEmpty()) return null;
        return deniedFrom(run.trim().split("\\s+"), 0, denyRoots, 0);
    }

    private static int unwrapSingleStep(String root, String[] w, int at) {
        if (root.equals("sudo") || root.equals("esudo") || root.equals("runas")) {
            int next = at + 1;
            if (next < w.length && unquote(w[next]).equalsIgnoreCase("-s")) next++;
            next++;
            while (next < w.length && unquote(w[next]).equalsIgnoreCase("-s")) next++;
            return next;
        }
        if (root.equals("asconsole")) {
            int next = at + 1;
            while (next < w.length && unquote(w[next]).equalsIgnoreCase("-s")) next++;
            return next;
        }
        if (root.equals("cmi") && at + 1 < w.length) {
            int next = at + 1;
            while (next < w.length && unquote(w[next]).equalsIgnoreCase("-s")) next++;
            if (next < w.length) {
                String sub = unquote(w[next]);
                if (sub.equalsIgnoreCase("sudo")) {
                    int target = next + 1;
                    while (target < w.length && unquote(w[target]).equalsIgnoreCase("-s")) target++;
                    target++;
                    while (target < w.length && unquote(w[target]).equalsIgnoreCase("-s")) target++;
                    return target;
                }
                if (sub.equalsIgnoreCase("asconsole")) {
                    int cmdAt = next + 1;
                    while (cmdAt < w.length && unquote(w[cmdAt]).equalsIgnoreCase("-s")) cmdAt++;
                    return cmdAt;
                }
            }
        }
        return -1;
    }

    private static String deniedFrom(String[] w, int at, Set<String> deny, int depth) {
        if (at >= w.length) return null;
        if (depth > 16) return "nesting-limit";
        String root = normalizeRoot(unquote(w[at]));
        if (deny.contains(root)) return root;
        int next = unwrapSingleStep(root, w, at);
        if (next >= 0) return deniedFrom(w, next, deny, depth + 1);
        if (root.equals("execute")) {
            int firstRun = -1;
            for (int i = at + 1; i < w.length; i++) {
                if (w[i].equalsIgnoreCase("run")) {
                    if (firstRun < 0) firstRun = i;
                    String denied = deniedFrom(w, i + 1, deny, depth + 1);
                    if (denied != null) return denied;
                }
            }
            int old = at + 5 < w.length && w[at + 5].equalsIgnoreCase("detect") ? at + 11 : at + 5;
            boolean coordsAtLegacy = at + 4 < w.length
                    && looksLikeCoord(w[at + 2]) && looksLikeCoord(w[at + 3]) && looksLikeCoord(w[at + 4]);
            if (firstRun < 0 || coordsAtLegacy) {
                String oldDenied = deniedFrom(w, old, deny, depth + 1);
                if (oldDenied != null) return oldDenied;
            }
        }
        return null;
    }

    private static boolean looksLikeCoord(String s) {
        if (s == null || s.isEmpty()) return false;
        if (s.charAt(0) == '~' || s.charAt(0) == '^') return true;
        try {
            Double.parseDouble(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // blocked-groups: permission groups that paid rewards must never grant. Empty means off.
    static Set<String> blockedGroups(Platform.Config config) {
        Set<String> groups = new HashSet<>();
        for (String g : listed(config.getStringList("blocked-groups"), config, "blocked-groups")) {
            String clean = g.trim().toLowerCase(Locale.ROOT);
            if (!clean.isEmpty()) {
                groups.add(clean);
            }
        }
        return groups;
    }

    // command-allowlist, read with allowRoot. Empty means the allowlist is off.
    static Set<String> allowRoots(Platform.Config config) {
        Set<String> roots = new HashSet<>();
        for (String r : listed(config.getStringList("command-allowlist"), config, "command-allowlist")) {
            String root = allowRoot(r);
            if (!root.isEmpty()) {
                roots.add(root);
            }
        }
        return roots;
    }

    // The namespaces that only the game and the server itself register under.
    private static final Set<String> VANILLA_NAMESPACES = new HashSet<>(Arrays.asList("minecraft", "bukkit"));

    // A root as the allowlist compares it. Unlike the denylist it keeps a plugin's namespace:
    // "give" names the game's give, and must not also let "someplugin:give" through, which is
    // another plugin's command the owner never named. Only minecraft: and bukkit: are dropped,
    // because those are the same command as the bare name.
    static String allowRoot(String token) {
        String t = stripSlashes(token).toLowerCase(Locale.ROOT);
        int colon = t.indexOf(':');
        if (colon > 0 && colon < t.length() - 1 && VANILLA_NAMESPACES.contains(t.substring(0, colon))) {
            t = t.substring(colon + 1);
        }
        return t;
    }

    // The one gate

    /** Why a command was not run: which check said no, on what, and how the owner fixes it. */
    static final class Refusal {
        final String kind;   // "denylist", "admin-perm", "blocked-group" or "allowlist"
        final String token;  // the root, group or permission node that tripped it
        final String reason; // the exact text the dashboard, the console and the staff line show
        final String fix;    // console only: what the owner changes if this was intended

        Refusal(String kind, String token, String reason, String fix) {
            this.kind = kind;
            this.token = token;
            this.reason = reason;
            this.fix = fix;
        }
    }

    /**
     * The config the gate reads, taken once per poll (or per click) so a whole batch is judged
     * by the same lists, and a /kantopay reload mid-batch cannot judge half of it differently.
     */
    static final class Guard {
        final Set<String> deny;
        final Set<String> allow;
        final Set<String> blockedGroups;

        Guard(Set<String> deny, Set<String> allow) {
            this(deny, allow, java.util.Collections.<String>emptySet());
        }

        Guard(Set<String> deny, Set<String> allow, Set<String> blockedGroups) {
            this.deny = deny;
            this.allow = allow;
            this.blockedGroups = blockedGroups;
        }

        static Guard of(Platform.Config config) {
            return new Guard(denyRoots(config), allowRoots(config), blockedGroups(config));
        }

        /**
         * Every console command KantoPay runs (deliveries, removals, menu buttons, staff tests)
         * goes through here, after variables are expanded, so it sees the final string. Null
         * means run it. The order is the contract: the owner's denylist, the admin
         * permission guard (always on), blocked-groups, then the allowlist.
         */
        Refusal check(String run) {
            try {
                return judge(run);
            } catch (Throwable t) {
                // A command the gate cannot judge is not run. No real command gets here; a
                // chain of wrappers thousands deep does. Thrown into the delivery loop it
                // stopped that batch before it was recorded, so the same command came back and
                // threw again on every poll, and every delivery queued behind it never ran.
                return new Refusal("unreadable", "", "blocked: KantoPay could not check this command",
                        "Shorten or simplify the product's command in the dashboard.");
            }
        }

        private Refusal judge(String run) {
            // A leading space would make the root "" and slip past the denylist, while the
            // server trims it and runs the command anyway.
            run = run.trim();
            String denied = matchDeniedRoot(run, deny);
            if (denied != null) {
                return new Refusal("denylist", denied, "blocked by command-denylist (" + denied + ")",
                        "If this is intended, remove '" + denied + "' from command-denylist in config.yml.");
            }
            String node = adminGrant(run);
            if (node != null) {
                return new Refusal("admin-perm", node, "blocked: hands out admin permissions (" + node + ")",
                        "KantoPay never runs a command that grants a permission with control of the server;"
                                + " grant it by hand if you really mean to.");
            }
            String group = matchBlockedGroup(run, blockedGroups);
            if (group != null) {
                return new Refusal("blocked-group", group,
                        "blocked: assigns blocked permission group (" + group + ")",
                        "If this is intended, remove '" + group + "' from blocked-groups in config.yml.");
            }
            // The plugin's own item delivery is how the catalog works at all, so an allowlist
            // never has to name it. Nested wrappers (cmi asconsole ..., sudo ..., execute ...)
            // must also have their wrapped target command on the allowlist.
            if (!allow.isEmpty() && !isItemGive(run)) {
                String rejected = notAllowedFrom(run.split("\\s+"), 0, allow, 0);
                if (rejected != null) {
                    return new Refusal("allowlist", rejected, "not in command-allowlist (" + rejected + ")",
                            "If this is intended, add '" + rejected + "' to command-allowlist in config.yml.");
                }
            }
            return null;
        }

        private static String notAllowedFrom(String[] w, int at, Set<String> allow, int depth) {
            if (at >= w.length) return null;
            if (depth > 16) return "nesting-limit";
            String root = allowRoot(unquote(w[at]));
            if (!allow.contains(root)) return root;
            int next = unwrapSingleStep(normalizeRoot(unquote(w[at])), w, at);
            if (next >= 0) {
                if (next < w.length && isItemGive(join(w, next))) return null;
                return notAllowedFrom(w, next, allow, depth + 1);
            }
            if (normalizeRoot(unquote(w[at])).equals("execute")) {
                int firstRun = -1;
                for (int i = at + 1; i < w.length; i++) {
                    if (w[i].equalsIgnoreCase("run")) {
                        if (firstRun < 0) firstRun = i;
                        String bad = notAllowedFrom(w, i + 1, allow, depth + 1);
                        if (bad != null) return bad;
                    }
                }
                int old = at + 5 < w.length && w[at + 5].equalsIgnoreCase("detect") ? at + 11 : at + 5;
                boolean coordsAtLegacy = at + 4 < w.length
                        && looksLikeCoord(w[at + 2]) && looksLikeCoord(w[at + 3]) && looksLikeCoord(w[at + 4]);
                if (firstRun < 0 || coordsAtLegacy) {
                    return notAllowedFrom(w, old, allow, depth + 1);
                }
            }
            return null;
        }
    }

    // The admin permission guard

    // The commands permission plugins answer to, after normalizeRoot. LuckPerms: lp,
    // luckperms, and the perm/perms/permission/permissions aliases on Bukkit; lpb/lpv on
    // BungeeCord/Velocity. PermissionsEx: pex, permissionsex. GroupManager: the user/group
    // add-permission commands (manuadd puts a player in a group, which names no node).
    // UltraPermissions: upc.
    private static final Set<String> LUCKPERMS_ROOTS = new HashSet<>(Arrays.asList(
            "lp", "luckperms", "lpb", "luckpermsbungee", "lpv", "luckpermsvelocity",
            "perm", "perms", "permission", "permissions"));
    private static final Set<String> GROUPMANAGER_ROOTS = new HashSet<>(Arrays.asList(
            "manuaddp", "mangaddp", "manuadd"));
    private static final Set<String> ULTRAPERMISSIONS_ROOTS = new HashSet<>(Arrays.asList(
            "upc", "ultrapermissions"));
    private static final Set<String> PERMISSION_ROOTS = new HashSet<>(Arrays.asList(
            "pex", "permissionsex"));

    static {
        PERMISSION_ROOTS.addAll(LUCKPERMS_ROOTS);
        PERMISSION_ROOTS.addAll(GROUPMANAGER_ROOTS);
        PERMISSION_ROOTS.addAll(ULTRAPERMISSIONS_ROOTS);
    }

    // Nodes that hand over the server itself: everything, the vanilla op/deop/stop commands
    // or all of vanilla, all of Bukkit, the proxy's own commands, sudo (which runs any
    // command as anyone), and all of KantoPay (whose test-delivery runs any command as the
    // console).
    //
    // "minecraft", "minecraft.command", "bukkit" and "bukkit.command" carry no star and are the
    // same grant: Bukkit registers them as parents of every command node under them, op and
    // stop included, and a permission plugin hands a parent's children out with it.
    private static final Set<String> ADMIN_NODES = new HashSet<>(Arrays.asList(
            "*", "minecraft", "minecraft.command", "bukkit", "bukkit.command",
            "minecraft.*", "minecraft.command.*", "minecraft.command.op", "minecraft.command.deop",
            "minecraft.command.stop", "bukkit.*", "bukkit.command.*", "bukkit.command.stop",
            "bukkit.command.reload", "essentials.*", "cmi.*", "cmi.command.*",
            "velocity.*", "velocity.command.*", "bungeecord.*", "bungeecord.command.*",
            "hytale", "hytale.*", "hytale.command", "hytale.command.*",
            "hytale.command.op", "hytale.command.stop", "hytale.command.perm", "hytale.command.auth",
            "kantopay.*", "kantopay.item", "localhostkantopay.*", "localhostkantopay.item",
            "cmi.command.asconsole"));

    // Any node under these hands over the next one: managing permissions (the permission
    // plugins' own nodes), giving op (Bukkit's op.give/op.take), sudo, shutting the proxy, or
    // KantoPay's own staff commands (test-delivery is a console prompt that outlives a key).
    private static final String[] ADMIN_PREFIXES = {
            "luckperms.", "permissions.", "permissionsex.", "groupmanager.", "ultrapermissions.",
            "bukkit.command.op", "essentials.sudo", "cmi.command.sudo",
            "hytale.command.op", "hytale.command.perm", "hytale.command.auth",
            "velocity.command.shutdown", "bungeecord.command.end", "kantopay.admin"};

    // LuckPerms subcommands that load nodes from somewhere else (a web-editor session anyone
    // can upload to the public bytebin, a file, a rewrite of every stored node), so the nodes
    // never appear in the command text. And "verbose", whose "verbose command <who> <command>"
    // runs any command as them, the console when <who> is "me": a sudo under the one root
    // every rank store has on its allowlist. A store never sells these.
    private static final Set<String> OPAQUE_SUBCOMMANDS = new HashSet<>(Arrays.asList(
            "applyedits", "import", "bulkupdate", "verbose", "editor", "export", "clone", "trusteditor", "sync"));

    // Words that, right after "<root> user|group <name>", make the rest display text (a LuckPerms
    // meta value, a PermissionsEx prefix or suffix), not nodes: "meta setprefix 100 "* VIP *"".
    private static final Set<String> TEXT_SUBCOMMANDS = new HashSet<>(Arrays.asList(
            "meta", "prefix", "suffix"));

    // Verbs that take a node or group away. A take-back of a node sold before 3.7.2 has to
    // run, and taking something away can never hand anything out.
    private static final Set<String> REMOVAL_VERBS = new HashSet<>(Arrays.asList(
            "unset", "unsettemp", "remove", "removetemp", "clear"));

    // Returns the admin permission node granted by `run`, or null. Checks command roots
    // and known wrappers (execute ... run, sudo/esudo, cmi sudo).
    static String adminGrant(String run) {
        String[] words = run.trim().split("\\s+");
        return grantFrom(words, 0, false);
    }

    private static String grantFrom(String[] w, int at, boolean inExecute) {
        if (at >= w.length) return null;
        String root = normalizeRoot(unquote(w[at]));
        if (root.equals("execute")) {
            // 1.8 to 1.12 have no "run": "execute <who> <x> <y> <z> [detect <x> <y> <z> <block>
            // <data>] <command>", so the command sits at a fixed place. Only one place is tried
            // per execute, so a chain of them stays one path long.
            int old = at + 5 < w.length && w[at + 5].equalsIgnoreCase("detect") ? at + 11 : at + 5;
            String found = grantFrom(w, old, true);
            // Any "run" may be the real one ("execute as run run lp ..." targets a player named
            // run), so every one is tried. A nested execute's "run"s are among these already.
            if (found != null || inExecute) return found;
            for (int i = at + 1; i < w.length; i++) {
                if (w[i].equalsIgnoreCase("run")) {
                    String node = grantFrom(w, i + 1, true);
                    if (node != null) return node;
                }
            }
            return null;
        }
        int next = unwrapSingleStep(root, w, at);
        if (next >= 0) return grantFrom(w, next, inExecute);
        if (!PERMISSION_ROOTS.contains(root)) return null;

        // LuckPerms reads a double-quoted argument as one word, so a prefix node such as
        // "prefix.100.&8 [VIP] " is judged whole. The others' nodes are judged word by word,
        // which only refuses more, so a quote cannot hide a node from the guard. PermissionsEx
        // also reads quotes, so its fixed places below are read the way it reads them, or a
        // group named "x remove" would look like a removal.
        boolean pex = root.equals("pex") || root.equals("permissionsex");
        String rest = join(w, at + 1);
        List<String> quoted = quotedWords(rest);
        List<String> args = LUCKPERMS_ROOTS.contains(root) ? quoted : plainWords(rest);
        List<String> places = LUCKPERMS_ROOTS.contains(root) || pex ? quoted : args;
        String sub = lower(places, 0);
        // Not GroupManager: its first word is the player's name, and a buyer called Import
        // had their rank refused.
        if (!GROUPMANAGER_ROOTS.contains(root) && OPAQUE_SUBCOMMANDS.contains(sub)) return sub;
        if (ULTRAPERMISSIONS_ROOTS.contains(root)) {
            // RemovePlayerPermission and friends take away; Set...Prefix/Suffix is display text.
            if (sub.startsWith("remove") || sub.contains("prefix") || sub.contains("suffix")) return null;
        } else if (!GROUPMANAGER_ROOTS.contains(root) && (sub.equals("user") || sub.equals("group"))) {
            // Hytale native perm syntax puts "add" at index 1 ("perm user add <target> <node>")
            // before the target name, so an adversary naming a target "meta"/"remove"/"clear"
            // must not trigger LuckPerms's word-at-2 exemption.
            String second = lower(places, 1);
            boolean hytalePermAdd = "add".equals(second)
                    && ("perm".equals(root) || "perms".equals(root) || "permission".equals(root) || "permissions".equals(root));
            if (!hytalePermAdd) {
                // "<root> user|group <name> <word> [<verb>]": the name can be anything, so only
                // these fixed places are read. GroupManager's commands only add, and their second
                // word is a player name, so none of this applies to them.
                String word = lower(places, 2);
                String verb = lower(places, 3);
                if (LUCKPERMS_ROOTS.contains(root) && ("clone".equals(word) || "editor".equals(word))) {
                    return word;
                }
                if (TEXT_SUBCOMMANDS.contains(word)) return null;
                if (REMOVAL_VERBS.contains(word) || REMOVAL_VERBS.contains(verb)) return null;
                // "permission set <node> false" is a negation: it takes the node away.
                if (word.equals("permission") && (verb.equals("set") || verb.equals("settemp"))
                        && lower(places, 5).equals("false")) return null;
            }
        }
        for (String a : args) {
            String node = a.toLowerCase(Locale.ROOT);
            if (isAdminNode(node) || (pex && pexMatchesAdmin(node))) return node;
        }
        return null;
    }

    static String matchBlockedGroup(String run, Set<String> blocked) {
        if (blocked == null || blocked.isEmpty() || run == null || run.isEmpty()) return null;
        return blockedGroupFrom(run.trim().split("\\s+"), 0, blocked, false);
    }

    private static String blockedGroupFrom(String[] w, int at, Set<String> blocked, boolean inExecute) {
        if (at >= w.length) return null;
        String root = normalizeRoot(unquote(w[at]));
        if (root.equals("execute")) {
            int old = at + 5 < w.length && w[at + 5].equalsIgnoreCase("detect") ? at + 11 : at + 5;
            String found = blockedGroupFrom(w, old, blocked, true);
            if (found != null || inExecute) return found;
            for (int i = at + 1; i < w.length; i++) {
                if (w[i].equalsIgnoreCase("run")) {
                    String g = blockedGroupFrom(w, i + 1, blocked, true);
                    if (g != null) return g;
                }
            }
            return null;
        }
        int next = unwrapSingleStep(root, w, at);
        if (next >= 0) return blockedGroupFrom(w, next, blocked, inExecute);

        String rest = join(w, at + 1);
        List<String> args = quotedWords(rest);
        if (root.equals("manuadd") || root.equals("ul_adduser")) {
            return matchGroupToken(lower(args, 1), blocked);
        }
        if (root.equals("setgroup")) {
            if (args.size() >= 2) {
                return matchGroupToken(lower(args, 1), blocked);
            }
            return matchGroupToken(lower(args, 0), blocked);
        }
        if (LUCKPERMS_ROOTS.contains(root)) {
            String kind = lower(args, 0);
            String word = lower(args, 2);
            String verb = lower(args, 3);
            if ("user".equals(kind) && "group".equals(lower(args, 1)) && "add".equals(word)) {
                return matchGroupToken(lower(args, 4), blocked);
            }
            if (("user".equals(kind) || "group".equals(kind)) && "parent".equals(word)
                    && ("add".equals(verb) || "set".equals(verb)
                        || "addtemp".equals(verb) || "settemp".equals(verb))) {
                return matchGroupToken(lower(args, 4), blocked);
            }
            if (("user".equals(kind) || "group".equals(kind)) && "permission".equals(word)
                    && ("set".equals(verb) || "settemp".equals(verb))
                    && !"false".equals(lower(args, 5))) {
                String node = lower(args, 4);
                String gm = matchBlockedGroupNode(node, blocked);
                if (gm != null) return gm;
            }
        }
        if (root.equals("pex") || root.equals("permissionsex")) {
            String kind = lower(args, 0);
            String word = lower(args, 2);
            String verb = lower(args, 3);
            if ("user".equals(kind) && "group".equals(word) && ("add".equals(verb) || "set".equals(verb))) {
                return matchGroupToken(lower(args, 4), blocked);
            }
            if ("user".equals(kind) && "add".equals(word)) {
                String gm = matchBlockedGroupNode(lower(args, 3), blocked);
                if (gm != null) return gm;
            }
            if ("group".equals(kind) && "user".equals(word) && ("add".equals(verb) || "set".equals(verb))) {
                return matchGroupToken(lower(args, 1), blocked);
            }
            if ("group".equals(kind) && "add".equals(word)) {
                String gm = matchBlockedGroupNode(lower(args, 3), blocked);
                if (gm != null) return gm;
            }
            if ("group".equals(kind) && "parents".equals(word) && ("add".equals(verb) || "set".equals(verb))) {
                return matchGroupToken(lower(args, 4), blocked);
            }
        }
        if (ULTRAPERMISSIONS_ROOTS.contains(root)) {
            String sub = lower(args, 0);
            if (sub.contains("add") && sub.contains("group")) {
                for (int i = 2; i < args.size(); i++) {
                    String match = matchGroupToken(args.get(i).toLowerCase(Locale.ROOT), blocked);
                    if (match != null) return match;
                }
            }
        }
        return null;
    }

    private static String matchBlockedGroupNode(String node, Set<String> blocked) {
        if (node == null || node.isEmpty()) return null;
        String clean = node.replace("\\", "");
        if ("*".equals(clean) || clean.startsWith("r=")) return clean;
        if (clean.startsWith("group.")) {
            return matchGroupToken(clean.substring(6), blocked);
        }
        int open = clean.indexOf('(');
        int close = open < 0 ? -1 : clean.indexOf(')', open);
        if (close > 0 && clean.substring(open, close).indexOf('-') < 0
                && count(clean, '(') <= 3 && count(clean, '|') <= 32) {
            String before = clean.substring(0, open);
            String after = clean.substring(close + 1);
            for (String alt : clean.substring(open + 1, close).split("\\|", -1)) {
                String m = matchBlockedGroupNode(before + alt + after, blocked);
                if (m != null) return m;
            }
            return null;
        }
        int cut = indexOfAny(clean, "([*?");
        if (cut >= 0) {
            String head = clean.substring(0, cut);
            if (head.isEmpty()) return clean;
            if (head.startsWith("group.")) {
                String gHead = head.substring(6);
                if (gHead.isEmpty()) return clean;
                for (String bg : blocked) {
                    if (bg.startsWith(gHead)) return clean;
                }
            } else if ("group.".startsWith(head)) {
                return clean;
            }
        }
        return null;
    }

    private static String matchGroupToken(String rawGroup, Set<String> blocked) {
        if (rawGroup == null || rawGroup.isEmpty()) return null;
        String clean = rawGroup.replace("\\", "");
        int open = clean.indexOf('(');
        int close = open < 0 ? -1 : clean.indexOf(')', open);
        if (close > 0 && clean.substring(open, close).indexOf('-') < 0
                && count(clean, '(') <= 3 && count(clean, '|') <= 32) {
            String before = clean.substring(0, open);
            String after = clean.substring(close + 1);
            for (String alt : clean.substring(open + 1, close).split("\\|", -1)) {
                String m = matchGroupToken(before + alt + after, blocked);
                if (m != null) return m;
            }
            return null;
        }
        if (blocked.contains(clean)) return rawGroup;
        int colon = clean.indexOf(':');
        if (colon > 0 && colon + 1 < clean.length()) {
            String bare = clean.substring(colon + 1);
            if (blocked.contains(bare)) return rawGroup;
            clean = bare;
        }
        int cut = indexOfAny(clean, "([*?");
        if (cut >= 0) {
            String head = clean.substring(0, cut);
            if (head.isEmpty()) return rawGroup;
            for (String bg : blocked) {
                if (bg.startsWith(head)) return rawGroup;
            }
        }
        return null;
    }

    // One concrete node under each admin node and prefix, for testing a pattern against.
    private static final List<String> ADMIN_PROBES = new ArrayList<>();

    static {
        for (String n : ADMIN_NODES) {
            if (n.indexOf('*') < 0) ADMIN_PROBES.add(n);
        }
        for (String p : ADMIN_PREFIXES) {
            ADMIN_PROBES.add(p.endsWith(".") ? p + "x" : p);
        }
    }

    /*
     * PermissionsEx reads every node as a regular expression (its RegExpMatcher): a leading "-"
     * and "#" are dropped, "$" starts a raw regex, and otherwise "." is literal and "*" is
     * "(.*)". So "[m]inecraft.command.op", "x|minecraft.command.op" or "minecraft.command.o+p"
     * grant op. The node is refused when that pattern matches a concrete admin node. A rank
     * such as "vip+" matches none and still runs.
     */
    private static boolean pexMatchesAdmin(String node) {
        String e = node.startsWith("-") ? node.substring(1) : node;
        if (e.startsWith("#")) e = e.substring(1);
        String regex = e.startsWith("$") ? e.substring(1) : e.replace(".", "\\.").replace("*", "(.*)");
        Pattern p;
        try {
            p = Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
        } catch (PatternSyntaxException notARegex) {
            // PermissionsEx then reads it as plain text, which isAdminNode has judged already.
            return false;
        }
        for (String probe : ADMIN_PROBES) {
            try {
                if (p.matcher(new Budget(probe)).matches()) return true;
            } catch (IllegalStateException tooSlow) {
                // A pattern built to backtrack for ever would stall the server thread.
                return true;
            }
        }
        return false;
    }

    // A string that stops a regex after a fixed amount of reading.
    private static final class Budget implements CharSequence {
        private final String s;
        private int left = 100_000;

        Budget(String s) {
            this.s = s;
        }

        @Override
        public char charAt(int i) {
            if (--left < 0) throw new IllegalStateException("regex too slow");
            return s.charAt(i);
        }

        @Override
        public int length() {
            return s.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return s.subSequence(start, end);
        }

        @Override
        public String toString() {
            return s;
        }
    }

    static boolean isAdminNode(String node) {
        // PermissionsEx reads a node as a regex, so "minecraft\.command\.op" is the same node.
        node = node.replace("\\", "");
        if (ADMIN_NODES.contains(node)) return true;
        // LuckPerms regex nodes ("r=.*") match whatever the pattern says, including everything.
        if (node.startsWith("r=")) return true;
        for (String p : ADMIN_PREFIXES) {
            if (node.startsWith(p)) return true;
        }
        // LuckPerms shorthand ("essentials.(fly|heal)") is a short list of whole nodes, so each
        // one is judged. A range ("(1-3)") or more groups than is cheap to expand falls through
        // to the literal-start rule below, where a "(" with nothing before it is refused.
        int open = node.indexOf('(');
        int close = open < 0 ? -1 : node.indexOf(')', open);
        if (close > 0 && node.substring(open, close).indexOf('-') < 0 && count(node, '(') <= 3
                && count(node, '|') <= 32) {
            String before = node.substring(0, open);
            String after = node.substring(close + 1);
            for (String alt : node.substring(open + 1, close).split("\\|", -1)) {
                if (isAdminNode(before + alt + after)) return true;
            }
            return false;
        }
        // PermissionsEx patterns ("minecraft.command.o*", "[o]p") can match more than they
        // spell. Only the text before the first such character is literal, so refuse when an
        // admin node could start with it. "essentials.kits.*" stays allowed: no admin node
        // starts with "essentials.kits.".
        int cut = indexOfAny(node, "([*?");
        if (cut < 0) return false;
        // A pattern with no letter or digit at all ("**", ".*", "(.*)") matches every node.
        boolean named = false;
        for (int i = 0; i < node.length() && !named; i++) {
            named = Character.isLetterOrDigit(node.charAt(i));
        }
        if (!named) return true;
        // An empty head starts every admin node, so "(l-l)uckperms.*" is refused. Display text
        // such as "[VIP]" never gets here: it is quoted, or follows meta/prefix/suffix.
        String head = node.substring(0, cut);
        for (String n : ADMIN_NODES) {
            if (n.startsWith(head)) return true;
        }
        for (String p : ADMIN_PREFIXES) {
            if (p.startsWith(head)) return true;
        }
        return false;
    }

    private static int indexOfAny(String s, String chars) {
        for (int i = 0; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) return i;
        }
        return -1;
    }

    private static int count(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == c) n++;
        }
        return n;
    }

    private static String lower(List<String> args, int i) {
        return i < args.size() ? args.get(i).toLowerCase(Locale.ROOT) : "";
    }

    private static String join(String[] w, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < w.length; i++) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(w[i]);
        }
        return sb.toString();
    }

    private static List<String> plainWords(String s) {
        List<String> out = new ArrayList<>();
        for (String w : s.split("\\s+")) {
            if (!w.isEmpty()) out.add(unquote(w));
        }
        return out;
    }

    // Words as LuckPerms reads them: one that opens with a double quote runs to the closing
    // quote, spaces and all. A quote that never closes is kept as text, split on spaces, so it
    // cannot swallow the words after it.
    private static List<String> quotedWords(String s) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            if (Character.isWhitespace(s.charAt(i))) {
                i++;
                continue;
            }
            char ch = s.charAt(i);
            int close = (ch == '"' || ch == '\'') ? s.indexOf(ch, i + 1) : -1;
            if (close > 0) {
                out.add(s.substring(i + 1, close));
                i = close + 1;
                continue;
            }
            int end = i;
            while (end < s.length() && !Character.isWhitespace(s.charAt(end))) end++;
            out.add(unquote(s.substring(i, end)));
            i = end;
        }
        return out;
    }

    private static String unquote(String w) {
        String t = w;
        while (t.length() >= 1 && (t.charAt(0) == '"' || t.charAt(0) == '\'')) t = t.substring(1);
        while (t.length() >= 1 && (t.endsWith("\"") || t.endsWith("'"))) t = t.substring(0, t.length() - 1);
        return t;
    }

    /*
     * Expands the order-metadata command variables before dispatch. Values come from
     * the API; we still strip newlines so one can't smuggle a second command line.
     *
     * {player} and {uuid} are DELIBERATELY absent. The backend substitutes {player}
     * itself, through cleanPlayerName's allowlist, before the delivery reaches us -
     * that is what stops an in-game name like "@a[limit=100]" turning
     * "give {player} diamond 64" into a server-wide giveaway. Re-substituting the
     * target from our own player data would re-open exactly that hole, so the
     * delivered command's target runs verbatim.
     */
    static String applyVariables(String cmd, Delivery d, String serverName) {
        if (cmd.indexOf('{') < 0) return cmd; // fast path: no placeholders
        String out = cmd;
        out = out.replace("{product}", cleanVar(d.productName));
        out = out.replace("{price}", cleanVar(d.price));
        out = out.replace("{transaction}", cleanVar(d.transaction));
        out = out.replace("{server}", cleanVar(serverName));
        return out;
    }

    // The backend's {player} allowlist, mirrored: whitespace -> '_', then keep only
    // Unicode alphanumerics and "_ . -", capped at 40 characters. This is what stops a
    // name like "@a[limit=100]" reaching the console as a target selector. Used on the
    // ONE name the plugin still substitutes itself (menu-button commands).
    static String cleanPlayerName(String name) {
        if (name == null) return "";
        StringBuilder sb = new StringBuilder();
        for (char c : name.trim().toCharArray()) {
            if (sb.length() >= 40) break;
            if (Character.isWhitespace(c)) {
                sb.append('_');
            } else if (Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '-') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * True for this plugin's own item delivery, {@code kantopay item give <id> <player>}, however
     * it is spelled: "/kp", any case, or under KantoPay's own namespace. Another plugin's "kp"
     * ("someplugin:kp item give ...") is that plugin's command, so it gets no exemption. The
     * backend reports the same command as a delivery's item_id.
     */
    static boolean isItemGive(String command) {
        String[] w = stripSlashes(command).split("\\s+");
        if (w.length < 3) return false;
        String root = w[0].toLowerCase(Locale.ROOT);
        int colon = root.indexOf(':');
        if (colon >= 0) {
            String namespace = root.substring(0, colon);
            if (!namespace.equals("kantopay") && !namespace.equals("localhostkantopay")) return false;
            root = root.substring(colon + 1);
        }
        return (root.equals("kantopay") || root.equals("kp"))
                && w[1].equalsIgnoreCase("item") && w[2].equalsIgnoreCase("give");
    }

    // The reason an item delivery reports on a platform without the item catalog's commands.
    static final String NO_ITEMS_HERE = "this server cannot hand out catalog items"
            + " (kantopay item give needs the KantoPay plugin on a Paper, Spigot or Folia server)";

    // The reason a delivery reports when nothing on this server provides its command.
    static String noSuchCommand(String root) {
        return "no \"" + root + "\" command on this server (install the plugin or mod that provides it, "
                + "target this product to the right server in your dashboard, or if it is a Skript/custom "
                + "alias add \"" + root + "\" to command-allowlist or set verify-commands: false)";
    }

    static String cleanVar(String s) {
        if (s == null) return "";
        return s.replace("\n", " ").replace("\r", " ").trim();
    }
}
