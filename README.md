# KantoPay

Server plugins and mods (v3.14.0) for delivering [KantoPay](https://kantopay.com) store purchases, processing refunds and expiries, and opening in-game shop menus with QR Ph checkout.

Delivered order IDs are stored in `pending-acks.json` before acknowledging them back to the API, so rewards run once even across restarts or disconnects.

## Platforms

| Module | Artifact | Supported Versions | Notes |
| --- | --- | --- | --- |
| `common` | *(shaded)* | Java 8 bytecode | Shared API client, SSE/polling loop, safety checks, shop engine, QR rendering, stats cache, and YAML upgrades. |
| `spigot` | `KantoPay.jar` | Spigot, Paper, Purpur, Folia 1.8 - 26.4.1+ | Chest menus (`/buy`), cart, gifting, renewals, QR Ph maps, custom items, signs, BossBar, Bedrock Forms, PlaceholderAPI, MiniPlaceholders, and `KantoPayAPI`. |
| `velocity` | `KantoPay-Velocity.jar` | Velocity 3.x (Java 17+) | Network-wide deliveries, revocations, `/kp redeliver`, `/kp celebrate`, MiniPlaceholders. No inventory GUIs or item deliveries. |
| `fabric` | `KantoPay-Fabric-<mc>.jar` | Fabric 1.20.1 - 26.4.1 (Java 25 for 26.x) | Delivery loop, shop GUIs, `/buy`, QR Ph maps, `/purchases`, `/redeliver`, `/buy link`. Requires Fabric API. |
| `neoforge` | `KantoPay-NeoForge-<mc>.jar` | NeoForge 1.20.4 - 26.4.1 (Java 25 for 26.x) | Same feature set as Fabric. |
| `forge` | `KantoPay-Forge-<mc>.jar` | Forge 1.20.6 - 26.4.1 (Java 25 for 26.x) | Same feature set as Fabric. |


## Setup

1. Put `KantoPay.jar` in `plugins/` (or the matching mod JAR in `mods/`) and start the server once.
2. Add your server at https://kantopay.com/dashboard/servers and copy the pairing code (or `kp_live_...` API key).
3. Run `/kp setup <code>` in console or in-game (or set `api-key` in `config.yml` or `KANTOPAY_API_KEY`, then run `/kp reload all`).
4. Run `/kp status` to confirm `Connected: Yes`.

The API base URL (`https://kantopay.com`) is compiled in and cannot be changed from `config.yml`. API docs: https://kantopay.com/documents.

## Commands & Permissions

`/kp` is an alias for `/kantopay`.

On Spigot, Paper, and Folia, every player command has its own node under `kantopay.default` (`default: true`). Players get `kantopay.default` automatically; with LuckPerms or another permissions plugin you can negate `kantopay.default` to disable all player commands, or negate single nodes like `-kantopay.link`, `-kantopay.goals`, `-kantopay.gift`, `-kantopay.top`, `-kantopay.cart`, or `-kantopay.renew`. On Fabric, NeoForge, and Forge, vanilla op levels apply (players for store commands, op level 2 for `/kp` and targeting other players).

| Command | Permission | Description |
| --- | --- | --- |
| *(bundle)* | `kantopay.default` (all) | Grants all 9 player nodes below. |
| `/buy [menu\|product...\|products\|code\|giftcard]` | `kantopay.buy` (`kantopay.default`) | Open the store menu, browse products, apply codes, or start checkout (`/kpbuy` alias; customizable). |
| `/cart [checkout\|clear\|remove\|add]` or `/buy cart` | `kantopay.cart` (`kantopay.default`; checkout/add also checks `kantopay.buy`) | Manage the shopping cart. |
| `/gift [player] [product...]` or `/buy gift` | `kantopay.gift` (`kantopay.default`; also checks `kantopay.buy`) | Gift a product to another player. |
| `/renew [product...]` or `/buy renew` | `kantopay.renew` (`kantopay.default`) | Renew an expiring or expired timed package. |
| `/buy link` | `kantopay.link` (`kantopay.default`; also checks `kantopay.buy`) | Get a Discord-linking URL and pre-filled store link. |
| `/buy goals` | `kantopay.goals` (`kantopay.default`; also checks `kantopay.buy`) | Show community store goal progress. |
| `/buy top` *(or `leaderboard` / `lb`, plus leaderboard signs)* | `kantopay.top` (`kantopay.default`) | Show top supporters and store goal. |
| `/purchases [player]` or `/buy purchases` | `kantopay.purchases` (`kantopay.default`) / `kantopay.purchases.others` (op) | View past purchases and pending deliveries. |
| `/redeliver [player]` or `/buy claim` | `kantopay.redeliver` (`kantopay.default`) / `kantopay.redeliver.others` (op) | Re-check pending deliveries (rate-limited). |
| `/kp gui` | `kantopay.admin` (op; or `kantopay.item` for item browser) | Open the admin panel or saved item browser. |
| `/kp setup <code\|api-key>` | `kantopay.admin` (op) | Pair with a one-time code or save an API key. |
| `/kp status` | `kantopay.admin` (op) | Connection state, SSE status, queues, and command roots. |
| `/kp reload [config\|all]` | `kantopay.admin` (op) | Reload local `.yml` files (default) or reconnect (`all`). |
| `/kp doctor` | `kantopay.admin` (op) | Check config syntax, API key, latency, SSE, and command safety. |
| `/kp menus` / `/kp products` / `/kp goals` / `/kp goalbar [on\|off]` | `kantopay.admin` (op) | Inspect cached menus/products/goals and toggle the goal BossBar. |
| `/kp lookup <player>` | `kantopay.admin` (op) | Show a player's purchases, ranks, and expirations. |
| `/kp replay <player\|all> [dry-run]` | `kantopay.admin` (op) | Replay active entitlements after a reset. |
| `/kp lock-commands [preview\|off]` | `kantopay.admin` (op) | Manage `command-allowlist` from dashboard command roots. |
| `/kp sendlink <player> <product...>` | `kantopay.admin` (op) | Send a checkout link to an online player from console. |
| `/kp test-delivery <player> <cmd...>` | `kantopay.admin` (op) | Test a delivery command through safety checks and console. |
| `/kp celebrate <player> [product...]` | `kantopay.admin` (op) | Preview `celebrations.yml` effects on a player. |
| `/kp item ...` | `kantopay.item` (op) | Manage custom catalog items in `items.json`. |
| *(passive)* | `kantopay.notify` (op) | In-game delivery, revocation, failure, and update notices. |

Spigot/Paper/Folia also support `[KantoPay]` / `[Shop]` signs (line 2 optional: `menu`, `product`, `cart`, `gift`, `purchases`, `claim`, `top`), `[KP Top]` / `[KP Recent]` / `[KP Goal]` signs (rank `1`-`10` on line 2), and the optional Store Goal BossBar (`goal-bar` in `config.yml`).

## Building

Requires **JDK 25+** (Minecraft 26.4+ targets Java 25; `:common` and `:spigot` still compile down to Java 8 bytecode). Pass `-Ploader=none` when building Spigot or Velocity so Gradle skips configuring the mod loaders:

```bash
# Unit tests + Spigot/Paper/Folia + Velocity
./gradlew --no-daemon :common:test :spigot:shadowJar :velocity:shadowJar -Ploader=none

# Mod loaders (defaults to 26.4.1; pass -Pmc=<version> to override)
./gradlew :fabric:build -Ploader=fabric
./gradlew :forge:build -Ploader=forge
./gradlew :neoforge:build -Ploader=neoforge
```

Outputs:
- `spigot/build/libs/KantoPay.jar`
- `velocity/build/libs/KantoPay-Velocity.jar`
- `fabric/build/libs/KantoPay-Fabric-<mc>.jar`
- `forge/build/libs/KantoPay-Forge-<mc>.jar`
- `neoforge/build/libs/KantoPay-NeoForge-<mc>.jar`

## Developer API

Soft-depend on `KantoPay` (keep any KantoPay imports in a separate class so your plugin still loads without it), look up `dev.lonaldeo.kantopay.api.KantoPayAPI` from Bukkit's `ServicesManager`, and listen for `KantoPayDeliveryEvent` / `KantoPayRemovalEvent`.

## Contributing & Security

- Keep `:common` free of server API imports, keep Java 8 bytecode in `:common` and `:spigot`, and route scheduling through `Platform` / `FoliaScheduler` for Folia safety.
- Avoid blocking the main or region thread on startup, shutdown, or ticks.
- Keep `CommandSafety.Guard` intact (denylist, optional allowlist, blocked staff groups, and admin-permission blocking), and never commit live API keys or `data/`.
- Run `./gradlew --no-daemon :common:test -Ploader=none` before sending a PR, with a JUnit 5 test for bug fixes.

Report security issues privately to `support@kantopay.com` instead of opening a public issue. If a server API key is leaked (for example in a shared config or log), generate a new key in your KantoPay dashboard under Servers to revoke the old one.
