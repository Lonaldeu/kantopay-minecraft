package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gate in front of every console command KantoPay runs. The reasons are what the seller
 * reads in the dashboard, so their wording is pinned here along with the order the checks run.
 */
class CommandSafetyTest {

    // A config.yml holding just these two lists (null: the key is absent).
    private static CommandSafety.Guard guard(List<String> deny, List<String> allow) {
        Platform.Config config = (Platform.Config) Proxy.newProxyInstance(Platform.class.getClassLoader(),
                new Class<?>[]{Platform.Config.class}, (p, m, a) -> {
                    if ("getStringList".equals(m.getName())) {
                        List<String> v = "command-denylist".equals(a[0]) ? deny
                                : "command-allowlist".equals(a[0]) ? allow : null;
                        return v == null ? Collections.emptyList() : v;
                    }
                    return a != null && a.length > 1 ? a[1] : null;
                });
        return CommandSafety.Guard.of(config);
    }

    private static final List<String> SHIPPED_DENY = Arrays.asList(
            "op", "deop", "stop", "restart", "reload", "execute", "sudo", "esudo");

    private static String reason(CommandSafety.Guard g, String run) {
        CommandSafety.Refusal r = g.check(run);
        return r == null ? null : r.reason;
    }

    @Test
    void denylistMatchesNormalizedRoot() {
        CommandSafety.Guard g = guard(Arrays.asList("/OP", "stop"), null);
        assertEquals("blocked by command-denylist (op)", reason(g, "op Steve"));
        assertEquals("blocked by command-denylist (op)", reason(g, "minecraft:op Steve"));
        assertEquals("blocked by command-denylist (op)", reason(g, "OP Steve"));
        assertNull(reason(g, "give Steve diamond 1"));
    }

    @Test
    void emptyAllowlistDisabled() {
        assertNull(reason(guard(SHIPPED_DENY, null), "eco give Steve 100"));
        assertNull(reason(guard(SHIPPED_DENY, Collections.<String>emptyList()), "eco give Steve 100"));
        assertNull(reason(guard(SHIPPED_DENY, Arrays.asList("", "  ")), "eco give Steve 100"));
    }

    @Test
    void allowlistRejectsUnlisted() {
        CommandSafety.Guard g = guard(SHIPPED_DENY, Arrays.asList("lp", "give"));
        assertEquals("not in command-allowlist (eco)", reason(g, "eco give Steve 100"));
        assertNull(reason(g, "give Steve diamond 1"));
        assertNull(reason(g, "lp user Steve parent add vip"));
    }

    @Test
    void allowlistNormalizesBothSides() {
        CommandSafety.Guard g = guard(null, Arrays.asList("/LP", "minecraft:give"));
        assertNull(reason(g, "LP user Steve parent add vip"));
        assertNull(reason(g, "minecraft:give Steve diamond 1"));
        assertNull(reason(g, "give Steve diamond 1"));
        assertEquals("not in command-allowlist (op)", reason(g, "minecraft:op Steve"));
        assertNull(reason(g, "bukkit:give Steve diamond 1"));
    }

    @Test
    void itemGiveIsAllowedUnderAnyAllowlist() {
        CommandSafety.Guard g = guard(SHIPPED_DENY, Collections.singletonList("lp"));
        assertNull(reason(g, "kantopay item give sword_1 Steve"));
        assertNull(reason(g, "KP Item Give sword_1 Steve"));
        assertNull(reason(g, "kantopay:kp item give sword_1 Steve"));
        assertEquals("not in command-allowlist (kantopay)", reason(g, "kantopay reload"));
    }

    @Test
    void adminPermissionsAreRefusedEvenWhenAllowlisted() {
        CommandSafety.Guard g = guard(SHIPPED_DENY, Arrays.asList("lp", "pex", "manuaddp", "mangaddp", "upc", "perm"));
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "lp user Steve permission set * true"));
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "lp user Steve permission set \"*\" true"));
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "/LP user Steve permission set '*' true"));
        assertEquals("blocked: hands out admin permissions (luckperms.*)",
                reason(g, "lp user Steve permission set luckperms.* true"));
        assertEquals("blocked: hands out admin permissions (luckperms.user.permission.set)",
                reason(g, "lp user Steve permission set luckperms.user.permission.set true"));
        assertEquals("blocked: hands out admin permissions (minecraft.command.op)",
                reason(g, "luckperms:lp group default permission set minecraft.command.op true"));
        assertEquals("blocked: hands out admin permissions (bukkit.command.op.give)",
                reason(g, "lp group vip permission settemp bukkit.command.op.give true 30d"));
        assertEquals("blocked: hands out admin permissions (essentials.sudo)",
                reason(g, "pex user Steve add essentials.sudo"));
        assertEquals("blocked: hands out admin permissions (essentials.*)", reason(g, "manuaddp Steve essentials.*"));
        assertEquals("blocked: hands out admin permissions (minecraft.*)", reason(g, "mangaddp vip minecraft.*"));
        assertEquals("blocked: hands out admin permissions (bukkit.*)", reason(g, "upc AddPlayerPermission Steve bukkit.*"));
        assertEquals("blocked: hands out admin permissions (minecraft.command.*)",
                reason(g, "perm user Steve permission set minecraft.command.* true"));
        assertEquals("blocked: hands out admin permissions (r=.*)", reason(g, "lp user Steve permission set r=.* true"));
        assertEquals("blocked: hands out admin permissions (velocity.command.shutdown)",
                reason(g, "lpv user Steve permission set velocity.command.shutdown true"));
        assertEquals("blocked: hands out admin permissions (cmi.command.*)",
                reason(g, "lp user Steve permission set cmi.command.* true"));
    }

    @Test
    void shorthandAndPatternNodesAreReadByTheirLiteralStart() {
        CommandSafety.Guard g = guard(SHIPPED_DENY, null);
        assertEquals("blocked: hands out admin permissions (minecraft.command.(op|give))",
                reason(g, "lp user Steve permission set minecraft.command.(op|give) true"));
        assertEquals("blocked: hands out admin permissions ((minecraft).command.op)",
                reason(g, "lp user Steve permission set (minecraft).command.op true"));
        assertEquals("blocked: hands out admin permissions (essentials.(sudo))",
                reason(g, "lp user Steve permission set essentials.(sudo) true"));
        assertEquals("blocked: hands out admin permissions (minecraft.command.o*)",
                reason(g, "pex user Steve add minecraft.command.o*"));
        assertEquals("blocked: hands out admin permissions (minecraft\\.command\\.op)",
                reason(g, "pex user Steve add minecraft\\.command\\.op"));
        assertNull(reason(g, "lp user Steve permission set essentials.kits.(a|b) true"));
    }

    @Test
    void subcommandsThatLoadNodesFromElsewhereAreRefused() {
        CommandSafety.Guard g = guard(SHIPPED_DENY, Collections.singletonList("lp"));
        assertEquals("blocked: hands out admin permissions (applyedits)", reason(g, "lp applyedits abc123"));
        assertEquals("blocked: hands out admin permissions (import)", reason(g, "lp import backup"));
        assertEquals("blocked: hands out admin permissions (bulkupdate)", reason(g, "LP BulkUpdate all update"));
    }

    @Test
    void leadingSpaceNormalized() {
        assertEquals("blocked by command-denylist (op)", reason(guard(SHIPPED_DENY, null), " op Steve"));
    }

    @Test
    void wrapperCheckedForPermissions() {
        // execute is denylisted by default; an owner who takes it off still gets the guard.
        CommandSafety.Guard g = guard(null, null);
        assertEquals("blocked: hands out admin permissions (*)",
                reason(g, "execute as @a run lp user Steve permission set * true"));
    }

    @Test
    void denylistTakesPrecedence() {
        CommandSafety.Guard g = guard(SHIPPED_DENY, Collections.singletonList("lp"));
        assertEquals("blocked by command-denylist (sudo)", reason(g, "sudo Steve lp user Steve permission set * true"));
    }

    @Test
    void wildcardsAStoreSellsAreNotRefused() {
        CommandSafety.Guard g = guard(SHIPPED_DENY, null);
        assertNull(reason(g, "lp user Steve permission set essentials.kits.* true"));
        assertNull(reason(g, "lp user Steve permission set cosmetics.* true"));
        assertNull(reason(g, "lp user Steve permission set essentials.fly true"));
        assertNull(reason(g, "lp user Steve parent add vip"));
        assertNull(reason(g, "pex user Steve add essentials.kits.vip"));
        // A prefix is display text, not a node, even when it has stars in it.
        assertNull(reason(g, "lp user Steve meta setprefix 100 \"* VIP * \""));
        assertNull(reason(g, "pex user Steve prefix \"* VIP *\""));
        // A "*" outside a permission command is Essentials' "every player", not a node.
        assertNull(reason(g, "eco give * 100"));
    }

    @Test
    void refusalIncludesReason() {
        CommandSafety.Refusal r = guard(null, Collections.singletonList("give")).check("eco give Steve 1");
        assertEquals("allowlist", r.kind);
        assertEquals("eco", r.token);
        r = guard(null, null).check("lp user Steve permission set * true");
        assertEquals("admin-perm", r.kind);
        assertEquals("*", r.token);
    }

    @Test
    void textCommandsThatMentionPermissionsRunAsBefore() {
        // Review #1 and #22: only a permission plugin's own command is judged, never chat.
        CommandSafety.Guard g = guard(SHIPPED_DENY, null);
        assertNull(reason(g, "broadcast &6Steve &ebought VIP with extra perms (30 days)"));
        assertNull(reason(g, "bc Steve bought the Permissions pack [VIP]"));
        assertNull(reason(g, "say Steve unlocked bonus perms *"));
        assertNull(reason(g, "msg Steve You now have the fly permission (use /fly)"));
        assertNull(reason(g, "say Steve bought the Fly perm (30 days)!"));
        assertNull(reason(g, "tellraw Steve [\"\",{\"text\":\"Your perms are ready\"}]"));
        assertNull(reason(g, "broadcast * Steve unlocked a new permission *"));
        assertNull(reason(g, "title Steve title [\"Your perms (VIP)\"]"));
        // A buyer whose name is a permission plugin's alias.
        assertNull(reason(g, "msg perm Thanks for buying (VIP)"));
        assertNull(reason(g, "give pex diamond 1"));
        assertNull(reason(guard(null, null), "execute as @a run say new perms (VIP) *"));
    }

    @Test
    void wrappersInspectInnerPermissionCommand() {
        // The owner took execute and sudo off the denylist; the guard still reads through them.
        CommandSafety.Guard g = guard(null, null);
        String refused = "blocked: hands out admin permissions (*)";
        assertEquals(refused, reason(g, "execute as run run lp user Steve permission set * true"));
        assertEquals(refused, reason(g, "minecraft:execute as @a at @s run luckperms:lp user Steve permission set * true"));
        assertEquals(refused, reason(g, "execute run execute as @a run lp user Steve permission set * true"));
        assertEquals(refused, reason(g, "sudo Owner lp user Steve permission set * true"));
        assertEquals(refused, reason(g, "esudo Owner /lp user Steve permission set * true"));
        assertEquals(refused, reason(g, "essentials:sudo Owner lp user Steve permission set * true"));
        assertEquals(refused, reason(g, "cmi sudo Owner lp user Steve permission set * true"));
        assertEquals(refused, reason(g, "sudo Owner execute run pex user Steve add *"));
        // 1.8 to 1.12 put the command after the coordinates, with no "run".
        assertEquals(refused, reason(g, "execute @a ~ ~ ~ lp user Steve permission set * true"));
        assertEquals(refused, reason(g, "execute run ~ ~ ~ lp user Steve permission set * true"));
        assertEquals(refused, reason(g, "execute @a ~ ~ ~ detect ~ ~-1 ~ stone 0 lp user Steve permission set * true"));
        assertEquals(refused, reason(g, "execute @a ~ ~ ~ execute @p ~ ~ ~ pex user Steve add *"));
        assertNull(reason(g, "execute @a ~ ~ ~ say new perms (VIP) *"));
    }

    @Test
    void prefixAndSuffixNodesRun() {
        // Review #23: a quoted prefix is one node, judged whole.
        CommandSafety.Guard g = guard(SHIPPED_DENY, null);
        assertNull(reason(g, "lp user Steve permission set \"prefix.100.&8 [&6VIP&8] \" true"));
        assertNull(reason(g, "lp user Steve permission set prefix.100.&8[&6VIP&8] true"));
        assertNull(reason(g, "upc setplayerprefix Steve \"&6 [VIP] \""));
        assertNull(reason(g, "upc SetPlayerSuffix Steve \" * \""));
        assertNull(reason(g, "pex user Steve prefix \"&6 [VIP] \""));
        assertNull(reason(g, "lp user Steve meta setsuffix 100 \" [*]\""));
    }

    @Test
    void quotedNodeStillBlocked() {
        CommandSafety.Guard g = guard(SHIPPED_DENY, null);
        // GroupManager takes several nodes and does not read quotes, so the words are judged.
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "manuaddp Steve \"x * \""));
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "lp user Steve permission set \"x\"* true"));
        assertEquals("blocked: hands out admin permissions (* )", reason(g, "lp user Steve permission set \"* \" true"));
        // An unclosed quote does not swallow the words after it.
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "lp user Steve permission set \"a * true"));
    }

    @Test
    void shorthandIsExpandedIntoItsNodes() {
        // Review #4 and #25.
        CommandSafety.Guard g = guard(SHIPPED_DENY, null);
        assertNull(reason(g, "lp user Steve permission set essentials.(fly|heal) true"));
        assertNull(reason(g, "lp user Steve permission set minecraft.command.(give|tp) true"));
        assertNull(reason(g, "lp user Steve permission set cmi.command.(fly|heal) true"));
        assertNull(reason(g, "lp user Steve permission set cmi.command.(fly|feed) true"));
        assertNull(reason(g, "lp user Steve permission set essentials.(fly|heal).(a|b) true"));
        assertEquals("blocked: hands out admin permissions (minecraft.command.(give|op))",
                reason(g, "lp user Steve permission set minecraft.command.(give|op) true"));
        assertEquals("blocked: hands out admin permissions (kantopay.(buy|admin))",
                reason(g, "lp user Steve permission set kantopay.(buy|admin) true"));
        assertEquals("blocked: hands out admin permissions ((essentials|cmi).*)",
                reason(g, "lp user Steve permission set (essentials|cmi).* true"));
        // A range is not expanded; its literal start is judged instead, which refuses more.
        assertEquals("blocked: hands out admin permissions (minecraft.command.(n-p)p)",
                reason(g, "lp user Steve permission set minecraft.command.(n-p)p true"));
        // Patterns with nothing literal in them match everything.
        assertEquals("blocked: hands out admin permissions (**)", reason(g, "pex user Steve add **"));
        assertEquals("blocked: hands out admin permissions (.*)", reason(g, "pex user Steve add .*"));
        assertEquals("blocked: hands out admin permissions (minecraft.command.[o]p)",
                reason(g, "pex user Steve add minecraft.command.[o]p"));
        // Shorthand that is not expanded and starts with "(" is still refused: LuckPerms
        // expands each of these into an admin node.
        for (String node : new String[]{"(l-l)uckperms.*", "(m-m)inecraft.command.op",
                "(m)(i)(n)(e)craft.command.op", "(k)(a)(n)(t)opay.admin", "(a-z)*",
                "(" + String.join("", Collections.nCopies(33, "x|")) + "m)inecraft.command.op"}) {
            assertEquals("blocked: hands out admin permissions (" + node + ")",
                    reason(g, "lp user Steve permission set " + node + " true"));
        }
    }

    @Test
    void permissionsExNodesAreReadAsTheRegexTheyAre() {
        // PermissionsEx matches a node as a regular expression.
        CommandSafety.Guard g = guard(null, null);
        for (String node : new String[]{"[m]inecraft.command.op", "[b]ukkit.command.op.give", "[a-z]*",
                "x|minecraft.command.op", "x?minecraft.command.op", "minecraft.command.o+p",
                "$minecraft.command.op", "-#minecraft.command.o+p",
                // Built to backtrack for millions of steps, so it is refused rather than run.
                "$(.{1,20}){1,20}z"}) {
            assertEquals("blocked: hands out admin permissions (" + node + ")",
                    reason(g, "pex user Steve add " + node));
        }
        assertNull(reason(g, "pex user Steve group add vip+"));
        assertNull(reason(g, "pex user Steve add essentials.kits.(a|b)"));
        assertNull(reason(g, "pex group mvp++ add essentials.fly"));
    }

    @Test
    void quotedPexNameHandled() {
        // PermissionsEx reads "x remove" as one group name, then adds "*" to it.
        CommandSafety.Guard g = guard(null, null);
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "pex group \"x remove\" add *"));
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "pex group \"x prefix\" add *"));
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "pex user \"a b\" timed add * 60"));
    }

    @Test
    void removalsAreNeverRefused() {
        // Review #24: a take-back of a node sold under 3.7.1 must run.
        CommandSafety.Guard g = guard(SHIPPED_DENY, Arrays.asList("lp", "pex", "upc"));
        assertNull(reason(g, "lp user Steve permission unset essentials.*"));
        assertNull(reason(g, "lp user Steve permission unsettemp * "));
        assertNull(reason(g, "LP USER Steve PERMISSION UNSET minecraft.command.op"));
        assertNull(reason(g, "lp user Steve parent remove admin"));
        assertNull(reason(g, "lp user Steve parent removetemp admin"));
        assertNull(reason(g, "lp user Steve clear"));
        assertNull(reason(g, "lp user Steve permission clear"));
        assertNull(reason(g, "lp group vip permission unset luckperms.*"));
        assertNull(reason(g, "pex user Steve remove essentials.*"));
        assertNull(reason(g, "pex user Steve timed remove *"));
        assertNull(reason(g, "upc RemovePlayerPermission Steve *"));
        // Setting a node to false takes it away too.
        assertNull(reason(g, "lp user Steve permission set essentials.* false"));
        assertNull(reason(g, "lp group vip permission settemp * false 1d"));
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "lp user Steve permission set * true false"));
        // The verb is read at its place, so a buyer named "remove" or a trailing word does not count.
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "lp user remove permission set * true"));
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "lp user Steve permission set * true remove"));
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "pex user Steve add * remove"));
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "manuaddp user * clear"));
        assertEquals("blocked: hands out admin permissions (*)", reason(g, "upc AddPlayerPermission remove *"));
    }

    @Test
    void kantoPaysOwnStaffPermissionsAreAdmin() {
        // Review #3: kantopay.admin is /kantopay test-delivery, a console prompt.
        CommandSafety.Guard g = guard(SHIPPED_DENY, null);
        assertEquals("blocked: hands out admin permissions (kantopay.admin)",
                reason(g, "lp user Steve permission set kantopay.admin true"));
        assertEquals("blocked: hands out admin permissions (kantopay.*)",
                reason(g, "lp user Steve permission set kantopay.* true"));
        assertEquals("blocked: hands out admin permissions (localhostkantopay.*)",
                reason(g, "lp user Steve permission set localhostkantopay.* true"));
        assertEquals("blocked: hands out admin permissions (kantopay.a*)", reason(g, "pex user Steve add kantopay.a*"));
        assertNull(reason(g, "lp user Steve permission set kantopay.buy true"));
    }

    @Test
    void turkishLocaleSafe() {
        // Review #2 and #11: "I".toLowerCase() is a dotless "ı" in Turkish.
        Locale before = Locale.getDefault();
        Locale.setDefault(new Locale("tr", "TR"));
        try {
            assertNull(reason(guard(SHIPPED_DENY, Collections.singletonList("give")), "GIVE Steve diamond 1"));
            assertNull(reason(guard(SHIPPED_DENY, Collections.singletonList("GIVE")), "give Steve diamond 1"));
            assertEquals("blocked: hands out admin permissions (*)",
                    reason(guard(null, null), "PERMISSION USER Steve PERMISSION SET * TRUE"));
            assertEquals("blocked: hands out admin permissions (minecraft.command.op)",
                    reason(guard(null, null), "LP USER Steve PERMISSION SET MINECRAFT.COMMAND.OP TRUE"));
            assertEquals("blocked by command-denylist (kill)", reason(guard(Collections.singletonList("KILL"), null), "kill @e"));
            assertEquals("blocked by command-denylist (kill)", reason(guard(Collections.singletonList("kill"), null), "KILL @e"));
            assertNull(reason(guard(SHIPPED_DENY, Collections.singletonList("lp")), "KANTOPAY ITEM GIVE sword_1 Steve"));
        } finally {
            Locale.setDefault(before);
        }
    }

    @Test
    void anotherPluginsNamespaceIsNotTheBareRoot() {
        // Review #5: "give" names the game's give, not every plugin's.
        CommandSafety.Guard g = guard(SHIPPED_DENY, Arrays.asList("give", "lp"));
        assertEquals("not in command-allowlist (essentials:give)", reason(g, "essentials:give Steve diamond 1"));
        assertEquals("not in command-allowlist (luckperms:lp)", reason(g, "luckperms:lp user Steve parent add vip"));
        assertEquals("not in command-allowlist (kitpvp:kp)", reason(g, "kitpvp:kp item give sword_1 Steve"));
        assertNull(reason(g, "localhostkantopay:kp item give sword_1 Steve"));
        assertFalse(CommandSafety.isItemGive("kitpvp:kp item give sword_1 Steve"));
        // The owner can name the namespaced command itself.
        CommandSafety.Guard named = guard(SHIPPED_DENY, Collections.singletonList("/Essentials:Give"));
        assertNull(reason(named, "essentials:give Steve diamond 1"));
        assertEquals("not in command-allowlist (give)", reason(named, "give Steve diamond 1"));
        // The denylist still strips any namespace, which only refuses more.
        assertEquals("blocked by command-denylist (op)", reason(guard(SHIPPED_DENY, null), "someplugin:op Steve"));
    }

    // Edge cases

    @Test
    void luckPermsVerboseIsRefusedBecauseItRunsAnyCommand() {
        // "lp verbose command <who> <command>" runs the command as them, the console for "me".
        // On a live Paper + LuckPerms server it got "say" past an allowlist of just lp.
        CommandSafety.Guard g = guard(SHIPPED_DENY, Collections.singletonList("lp"));
        assertEquals("blocked: hands out admin permissions (verbose)", reason(g, "lp verbose command me op Steve"));
        assertEquals("blocked: hands out admin permissions (verbose)", reason(g, "LuckPerms:LP Verbose command Notch stop"));
        assertEquals("blocked: hands out admin permissions (verbose)", reason(guard(null, null), "lpv verbose command me shutdown"));
        assertNull(reason(g, "lp user Steve parent add vip"));
    }

    @Test
    void groupManagerPlayerNamedLikeSubcommand() {
        // GroupManager's first word is the player, not a subcommand.
        assertNull(reason(guard(SHIPPED_DENY, null), "manuadd Import vip"));
        assertNull(reason(guard(SHIPPED_DENY, null), "manuaddp Verbose essentials.fly"));
        assertNull(reason(guard(SHIPPED_DENY, null), "manuadd BulkUpdate vip"));
        assertEquals("blocked: hands out admin permissions (import)",
                reason(guard(SHIPPED_DENY, null), "lp import perms.json"));
    }

    @Test
    void parentNodesBlockedAsAdmin() {
        // Bukkit registers these as parents of every command node below them, op included.
        CommandSafety.Guard g = guard(SHIPPED_DENY, null);
        for (String node : new String[]{"minecraft.command", "minecraft", "bukkit.command", "bukkit"}) {
            assertEquals("blocked: hands out admin permissions (" + node + ")",
                    reason(g, "lp user Steve permission set " + node + " true"));
            assertEquals("blocked: hands out admin permissions (" + node + ")",
                    reason(g, "pex user Steve add " + node));
            // Taking it back has to run.
            assertNull(reason(g, "lp user Steve permission unset " + node));
        }
        // One command's own node is what a store sells.
        assertNull(reason(g, "lp user Steve permission set minecraft.command.tp true"));
        assertNull(reason(g, "lp user Steve permission set bukkit.command.plugins true"));
    }

    @Test
    void denylistChecksWrappedCommand() {
        // An upgraded server's list, from before sudo and esudo were on the shipped one.
        CommandSafety.Guard old = guard(Arrays.asList("op", "deop", "stop", "restart", "reload", "execute"), null);
        assertEquals("blocked by command-denylist (op)", reason(old, "sudo Notch op Steve"));
        assertEquals("blocked by command-denylist (op)", reason(old, "esudo Notch minecraft:op Steve"));
        assertEquals("blocked by command-denylist (stop)", reason(old, "cmi sudo Notch stop"));
        // Essentials' "c:" says it in chat as them, and a chat line starting with "/" runs.
        assertEquals("blocked: hands out admin permissions (*)",
                reason(old, "sudo Notch c:/lp user Steve permission set * true"));
        // An owner who took execute off the list still has op on it.
        CommandSafety.Guard noExecute = guard(Arrays.asList("op", "stop"), null);
        assertEquals("blocked by command-denylist (op)", reason(noExecute, "execute as Steve run op Steve"));
        assertEquals("blocked by command-denylist (op)", reason(noExecute, "execute @p ~ ~ ~ op Steve"));
        // A denied word that is only text is not a command.
        assertNull(reason(noExecute, "execute as Steve run say stop the server"));
        assertNull(reason(old, "sudo Steve warp stop"));
        assertNull(reason(old, "say op Steve"));
        // A chain of wrappers longer than the nesting cap fails closed without overflowing.
        StringBuilder chain = new StringBuilder();
        for (int i = 0; i < 200; i++) chain.append("sudo a ");
        assertNotNull(reason(old, chain + "warp spawn"));
    }

    // 3.7.3

    @Test
    void tabsAndNewlinesNormalizedToSpaces() {
        // The gate splits on any whitespace and the server only on spaces. Every command goes
        // through stripSlashes before both, so they now read one string.
        assertEquals("lp user Steve parent add vip", CommandSafety.stripSlashes("lp\tuser Steve parent add vip"));
        assertEquals("say hi there", CommandSafety.stripSlashes("/say hi\r\nthere"));
        assertEquals("give Steve diamond 1", CommandSafety.stripSlashes(" \t/give Steve diamond 1\n"));
        // Ordinary spaces are the owner's own and stay as typed, in display text too.
        assertEquals("say ===  SALE  ===", CommandSafety.stripSlashes("say ===  SALE  ==="));
        assertEquals("", CommandSafety.stripSlashes(null));
        // What is judged is what will run: a tab can no longer hide the root, or split a name
        // one way for the gate and another for the server.
        CommandSafety.Guard g = guard(SHIPPED_DENY, Collections.singletonList("lp"));
        assertEquals("blocked by command-denylist (op)", reason(g, CommandSafety.stripSlashes("op\tSteve")));
        assertEquals("blocked: hands out admin permissions (*)",
                reason(g, CommandSafety.stripSlashes("lp\tuser\tSteve\tpermission\tset\t*\ttrue")));
        assertNull(reason(g, CommandSafety.stripSlashes("lp\tuser Steve parent add vip")));
    }

    @Test
    void unparseableCommandRefused() {
        // Deep enough to run the checker out of stack. Thrown into the delivery loop, it stalled
        // every delivery queued behind it; now it is one refused command.
        StringBuilder chain = new StringBuilder();
        for (int i = 0; i < 200_000; i++) chain.append("sudo a ");
        CommandSafety.Refusal r = guard(null, null).check(chain + "lp user Steve parent add vip");
        assertEquals("unreadable", r.kind);
        assertEquals("blocked: KantoPay could not check this command", r.reason);
        // And the gate still works afterwards.
        assertNull(reason(guard(SHIPPED_DENY, null), "lp user Steve parent add vip"));
    }

    // A config.yml where `key` holds one line of text instead of a list.
    private static Platform.Config text(String key, String value) {
        return (Platform.Config) Proxy.newProxyInstance(Platform.class.getClassLoader(),
                new Class<?>[]{Platform.Config.class}, (p, m, a) -> {
                    if ("getStringList".equals(m.getName())) return Collections.emptyList();
                    if ("getString".equals(m.getName())) return key.equals(a[0]) ? value : a[1];
                    return a != null && a.length > 1 ? a[1] : null;
                });
    }

    @Test
    void inlineListParsedCorrectly() {
        // "command-allowlist: lp, give" is text to YAML. Read as no list, it left the allowlist off.
        assertEquals(new HashSet<>(Arrays.asList("lp", "give")),
                CommandSafety.allowRoots(text("command-allowlist", "lp, give")));
        assertEquals(new HashSet<>(Arrays.asList("lp", "give")),
                CommandSafety.allowRoots(text("command-allowlist", "'lp' \"give\"")));
        assertEquals(Collections.singleton("lp"), CommandSafety.allowRoots(text("command-allowlist", "lp")));
        assertEquals(Collections.singleton("op"), CommandSafety.denyRoots(text("command-denylist", "/OP")));
        // What Bukkit hands back for an empty list, and the words that mean "off".
        for (String off : new String[]{"[]", "", "false", "off", "no", "none", "~"}) {
            assertTrue(CommandSafety.allowRoots(text("command-allowlist", off)).isEmpty(), off);
        }
        // And it refuses like the bracketed list does.
        CommandSafety.Guard g = CommandSafety.Guard.of(text("command-allowlist", "lp, give"));
        assertEquals("not in command-allowlist (say)", g.check("say hi").reason);
        assertNull(g.check("give Steve diamond 1"));
    }

    @Test
    void blockedGroupsAndExtendedWrappersAreRefused() {
        Platform.Config config = (Platform.Config) Proxy.newProxyInstance(Platform.class.getClassLoader(),
                new Class<?>[]{Platform.Config.class}, (p, m, a) -> {
                    if ("getStringList".equals(m.getName())) {
                        if ("command-denylist".equals(a[0])) return SHIPPED_DENY;
                        if ("blocked-groups".equals(a[0])) return Arrays.asList("admin", "owner", "op", "staff");
                        return Collections.emptyList();
                    }
                    return a != null && a.length > 1 ? a[1] : null;
                });
        CommandSafety.Guard g = CommandSafety.Guard.of(config);

        CommandSafety.Refusal r = g.check("lp user Steve parent add owner");
        assertNotNull(r);
        assertEquals("blocked-group", r.kind);
        assertEquals("owner", r.token);
        assertEquals("blocked: assigns blocked permission group (owner)", r.reason);

        assertEquals("blocked-group", g.check("cmi asconsole lp user Steve parent set admin").kind);
        assertEquals("blocked-group", g.check("runas Steve manuadd Alex staff").kind);
        assertEquals("admin-perm", g.check("cmi asconsole lp user Steve permission set * true").kind);

        // Removing a blocked group remains allowed for revocations, and normal ranks still pass.
        assertNull(g.check("lp user Steve parent remove owner"));
        assertNull(g.check("lp user Steve parent add vip"));

        // Native Hytale permission & group commands
        assertEquals("admin-perm", g.check("perm user add Steve *").kind);
        assertEquals("admin-perm", g.check("perm user add Steve hytale.command.op").kind);
        assertEquals("blocked-group", g.check("perm user group add Steve hytale:Admin").kind);
        assertEquals("blocked-group", g.check("setgroup Steve hytale:Admin").kind);
        assertEquals("blocked-group", g.check("setgroup owner").kind);
        assertNull(g.check("perm user group add Steve vip"));
    }

    @Test
    public void writeAllowlistToYamlUpdatesInlineAndMultiLineAndPreservesComments() throws Exception {
        java.io.File tmp = java.io.File.createTempFile("kantopay-allowlist-", ".yml");
        tmp.deleteOnExit();
        String initial = "# Protection section\ncommand-denylist:\n  - op\ncommand-allowlist: []\nblocked-groups:\n  - admin\n";
        java.nio.file.Files.write(tmp.toPath(), initial.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertTrue(KantoPayCore.writeAllowlistToYaml(tmp, Arrays.asList("/minecraft:give", "lp", "eco")));
        String afterInline = new String(java.nio.file.Files.readAllBytes(tmp.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(afterInline.contains("# Protection section"));
        assertTrue(afterInline.contains("command-allowlist: [eco, give, lp]"));
        assertTrue(afterInline.contains("blocked-groups:\n  - admin"));

        String multiLine = "# Header\ncommand-allowlist:\n  - lp\n  - give\nother-key: true\n";
        java.nio.file.Files.write(tmp.toPath(), multiLine.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(KantoPayCore.writeAllowlistToYaml(tmp, Collections.singletonList("crates")));
        String afterMulti = new String(java.nio.file.Files.readAllBytes(tmp.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(afterMulti.contains("command-allowlist: [crates]\nother-key: true"));
        assertFalse(afterMulti.contains("  - lp"));

        assertTrue(KantoPayCore.writeAllowlistToYaml(tmp, Collections.emptyList()));
        String afterClear = new String(java.nio.file.Files.readAllBytes(tmp.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(afterClear.contains("command-allowlist: []"));
    }

    @Test
    void hardeningBlocksNestingLimitNestedAllowlistExecuteRunAndUnicodeSeparators() {
        Platform.Config config = (Platform.Config) Proxy.newProxyInstance(Platform.class.getClassLoader(),
                new Class<?>[]{Platform.Config.class}, (p, m, a) -> {
                    if ("getStringList".equals(m.getName())) {
                        if ("command-denylist".equals(a[0])) return SHIPPED_DENY;
                        if ("command-allowlist".equals(a[0])) return Arrays.asList("lp", "cmi");
                        if ("blocked-groups".equals(a[0])) return Arrays.asList("admin", "owner");
                        return Collections.emptyList();
                    }
                    return a != null && a.length > 1 ? a[1] : null;
                });
        CommandSafety.Guard g = CommandSafety.Guard.of(config);

        // Fail-closed nesting limit (>16 wrappers)
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 18; i++) deep.append("asconsole ");
        deep.append("say hi");
        assertNotNull(g.check(deep.toString()));

        // Nested command behind allowlisted wrapper must still check allowlist
        assertEquals("not in command-allowlist (eco)", g.check("cmi asconsole eco give Steve 100").reason);

        // Legacy 1.8 execute must still be checked when "run" appears later or at target
        CommandSafety.Guard noExecute = guard(Arrays.asList("op", "stop"), Arrays.asList("lp", "cmi", "execute"));
        assertEquals("blocked by command-denylist (op)",
                noExecute.check("execute Steve 0 64 0 op run").reason);
        assertEquals("blocked by command-denylist (op)",
                noExecute.check("execute run ~ ~ ~ op Steve").reason);

        // LuckPerms group.<blocked> permission and PEX group <blocked> user add
        assertEquals("blocked-group", g.check("lp user Steve permission set group.admin true").kind);
        assertEquals("blocked-group", g.check("pex group owner user add Steve").kind);

        // Hytale perm user add target named "meta" must still check node
        assertEquals("admin-perm", g.check("perm user add meta *").kind);

        // Unicode line separators stripped cleanly
        assertEquals("lp user Steve parent add vip", CommandSafety.stripSlashes("lp\u2028user\u0085Steve parent add vip"));
    }

    @Test
    void yamlWritersSanitizeCommentsControlCharsAndSpecialRoots() throws Exception {
        java.io.File tmp = java.io.File.createTempFile("kantopay-yaml-hardening-", ".yml");
        tmp.deleteOnExit();
        String initial = "api-key: \"old\"\ncommand-allowlist:\n  # owner comment\n  - lp\nother: 1\n";
        java.nio.file.Files.write(tmp.toPath(), initial.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertTrue(KantoPayCore.writeAllowlistToYaml(tmp, Arrays.asList("bad#root", "eco")));
        String updated = new String(java.nio.file.Files.readAllBytes(tmp.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(updated.contains("  - lp"));
        assertTrue(updated.contains("other: 1"));

        assertTrue(KantoPayCore.writeApiKeyToYaml(tmp, "kp_live_abc\nmalicious: true"));
        String afterKey = new String(java.nio.file.Files.readAllBytes(tmp.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(afterKey.contains("\nmalicious: true"));
    }

    @Test
    void high22AndHigh23HardeningCoversFlagsOpaqueSubcommandsQuotesAndYamlEdgeCases() throws Exception {
        CommandSafety.Guard g = guard(SHIPPED_DENY, Arrays.asList("lp", "cmi", "execute"));

        // -s silent flag skipped in wrapper checks (use op-only deny for sudo so -s unwrapping is exercised directly)
        assertEquals("blocked by command-denylist (op)", reason(g, "cmi -s asconsole op Steve"));
        CommandSafety.Guard opOnly = guard(Collections.singletonList("op"), Arrays.asList("lp", "cmi", "sudo", "execute"));
        assertEquals("blocked by command-denylist (op)", reason(opOnly, "sudo -s Notch op Steve"));

        // Legacy execute with coords at legacy positions checked under allowlist (use opOnly so execute is not denied first)
        assertEquals("not in command-allowlist (say)", reason(opOnly, "execute Steve 0 64 0 say run"));
        assertEquals("not in command-allowlist (~)", reason(opOnly, "execute run ~ ~ ~ say hi"));

        // Opaque LuckPerms subcommands blocked
        for (String sub : Arrays.asList("editor", "export", "clone", "trusteditor", "sync")) {
            assertEquals("admin-perm", g.check("lp " + sub + " foo").kind, "expected block for lp " + sub);
        }

        // Single-quoted node parsed as a single argument in quotedWords
        assertEquals("admin-perm", g.check("lp user Steve permission set '*' true").kind);
        assertEquals("admin-perm", g.check("lp user Steve permission set 'minecraft.command.op' true").kind);

        // HIGH-23: preserve adjacent comments belonging to next key across blank lines, quote trailing ':', cap 64 chars
        java.io.File tmp = java.io.File.createTempFile("kantopay-yaml-h23-", ".yml");
        tmp.deleteOnExit();
        String initial = "api-key: \"old\"\ncommand-allowlist:\n  # list item note\n  - lp\n\n# next section comment\nother: 1\n";
        java.nio.file.Files.write(tmp.toPath(), initial.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        String longRoot = "a".repeat(80);
        assertTrue(KantoPayCore.writeAllowlistToYaml(tmp, Arrays.asList("eco:", longRoot)));
        String updated = new String(java.nio.file.Files.readAllBytes(tmp.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(updated.contains("# next section comment"), "adjacent next-section comment must survive: " + updated);
        assertTrue(updated.contains("\"eco:\""), "trailing colon token must be quoted: " + updated);
        assertTrue(updated.contains("a".repeat(64)) && !updated.contains("a".repeat(65)), "token must cap at 64 chars: " + updated);
    }

    @Test
    void cloneShorthandWrapperFlagsAndExecuteIfRunAreHandled() {
        CommandSafety.Guard lpAllow = guard(SHIPPED_DENY, Collections.singletonList("lp"));
        assertEquals("admin-perm", lpAllow.check("lp user Owner clone Attacker").kind);
        assertEquals("admin-perm", lpAllow.check("lp group admin clone vip").kind);
        assertEquals("admin-perm", lpAllow.check("lp user Steve editor").kind);

        Platform.Config blockedCfg = (Platform.Config) Proxy.newProxyInstance(Platform.class.getClassLoader(),
                new Class<?>[]{Platform.Config.class}, (p, m, a) -> {
                    if ("getStringList".equals(m.getName())) {
                        return "blocked-groups".equals(a[0]) ? Collections.singletonList("admin") : Collections.emptyList();
                    }
                    return a != null && a.length > 1 ? a[1] : null;
                });
        CommandSafety.Guard bg = CommandSafety.Guard.of(blockedCfg);
        assertEquals("blocked-group", bg.check("lp user Steve permission set group.(admin|vip) true").kind);
        assertEquals("blocked-group", bg.check("lp user Steve permission set group.(admin) true").kind);
        assertEquals("blocked-group", bg.check("pex user Steve add group.admin").kind);

        CommandSafety.Guard opOnly = guard(Collections.singletonList("op"), Arrays.asList("cmi", "sudo", "asconsole", "execute", "say"));
        assertEquals("blocked by command-denylist (op)", reason(opOnly, "cmi asconsole -s op Steve"));
        assertEquals("blocked by command-denylist (op)", reason(opOnly, "cmi sudo -s Notch op Steve"));
        assertEquals("blocked by command-denylist (op)", reason(opOnly, "asconsole -s op Steve"));
        assertNull(reason(opOnly, "execute as @a at @s if entity @s run say hi"));
    }
}
