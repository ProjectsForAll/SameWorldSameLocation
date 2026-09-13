# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A Paper/Folia Minecraft plugin that remembers each player's last location **per world**, so moving between worlds returns you where you left off rather than to spawn. Worlds can be grouped into **WorldSets** (e.g. an overworld/nether/end trio), which share a respawn point and a "last world visited" pointer.

It is built on **BukkitOfUtils (BOU)** — see the `bou` skill for framework APIs. `gg.drak:BukkitOfUtils` is `compileOnly` + `annotationProcessor`; it must be installed on the server (declared in `plugin.yml` `depend`). Nothing is shaded; the jar is minimized.

## Build

```powershell
.\gradlew.bat shadowJar      # output: target/WorldBack-<version>.jar
.\gradlew.bat build
```

There is **no test suite** and no lint config — verification is done by dropping the jar on a server.

`build.gradle` derives the `plugin.yml` `main` from `gradle.properties` (`plugin.main = default` → `<group>.<name lowercased>.<Name>`), and expands `${name}`/`${version}`/`${main}` at `processResources` time. Bump `version` in `gradle.properties`, not anywhere else. Dependency coordinates live in `dependencies.gradle`, not `build.gradle`.

## Architecture

`WorldBack` (extends BOU's `BetterPlugin`) is a service locator: every subsystem is a **static** field with a Lombok getter, wired in `onBaseEnabled()` in dependency order — `MainConfig` → `DatabaseConfig` → `MainOperator` (needs the DB config) → `MainListener` → `SaveTicker` → commands → `WorldSetManager.loadWorldSets()`. Anything new that other classes must reach follows the same pattern; access it as `WorldBack.getMainConfig()` etc. Use `onBaseEnabled`/`onBaseDisable`, never `onEnable`/`onDisable`.

Two storage backends, deliberately split:

- **Player data → SQL** (`MainOperator` extends BOU `DBOperator`, SQLite by default). One `Players` table with a JSON `WorldLocs` column. Statements are enum pairs in `Statements.java` — a `StatementType` must have an entry in **both** `MySQL` and `SQLite` enums with the same name, or `getStatement` throws. MySQL upsert binds 5 params (3 insert + 2 update), SQLite 3; `putPlayerThreaded` branches on `getType()`, so adding a column means updating that binding too.
- **WorldSets → config.yml** (`MainConfig.getWorldSet` / `saveWorldSet` / `getAllWorldSets`), not the database.

### The `WorldLocs` JSON format

`{"locations": [{world,x,y,z,yaw,pitch}, ...], "lastWorldPerWorldSet": {"<set>": "<world>"}}`. An older format was a bare JSON array. `MainOperator` carries live migration for it (`isOldFormat` → `migrateToNewFormat`, applied on pull and written back), plus legacy handling of removed `currentWorldSet`/`lastEnvironment` keys in `deserializePlayerData`. Keep reads tolerant of both shapes; deserialization silently skips worlds that aren't loaded (`Bukkit.getWorld` null).

### Async and load ordering

`PlayerData` is loaded asynchronously and guarded by a `fullyLoaded` `AtomicBoolean`. The established pattern for any code touching player data off the main thread is:

```java
AsyncUtils.executeAsync(() -> {
    PlayerData data = PlayerManager.getOrCreatePlayer(player);
    data.waitUntilFullyLoaded();   // spin-waits — never call on the main thread
    ...
    TaskManager.runTask(() -> { /* Bukkit API work */ });
});
```

`waitUntilFullyLoaded()` busy-spins, so it is only safe inside `AsyncUtils.executeAsync`. All teleports and scheduling go through BOU's `TaskManager` (`teleport`, `runTask`, `runTaskLater`) because the plugin is Folia-supported — plain `Bukkit.getScheduler()` and `player.teleport()` are wrong here.

`PlayerManager` holds loaded `PlayerData` in a static `ConcurrentSkipListSet`; `getOrCreatePlayer` loads-and-augments on miss, so it is cheap to call repeatedly. `SaveTicker` (BOU `BaseRunnable`, every 10s) snapshots every online player's location; `onBaseDisable` saves everything synchronously.

### Event flow (`MainListener`)

`MainListener` extends `AbstractConglomerate`, which self-registers in its constructor (both Bukkit listeners and BOU's `BaseEventHandler.bake`) — merely constructing it registers it.

- `PlayerMoveEvent` saves the `from` location every tick's worth of movement, and on a world change teleports the player to their remembered spot in the destination world (`teleportWorldLoc`, which falls back to `MainConfig.getSpawnLocation` and no-ops for `ignored-worlds`).
- `PlayerPortalEvent` is the awkward case: a `justUsedPortal` set suppresses the move handler and two delayed tasks (5 and 20 ticks) record the post-teleport location, so portal exit coordinates aren't saved as the player's "last spot". Changes to move/portal handling must keep that suppression consistent.
- `PlayerRespawnEvent` (HIGHEST) redirects respawn to the WorldSet's spawnpoint, else the first `NORMAL`-environment world in the set — but only when nothing else set a respawn location.

### Naming gotcha

`host.plas.worldback.data.WorldBackSet` extends BOU's `host.plas.bou.world.WorldSet`. The local class was renamed from `WorldSet` to avoid the clash; `WorldSetManager` (unrenamed) manages `WorldBackSet` instances. `WorldBackSet.getName()` delegates to the parent's `getIdentifier()`.

## Commands

`SimplifiedCommand` subclasses (BOU) register themselves from their constructor; permissions come from `plugin.yml` (`worldback.commands.<name>`). Argument access is via `CommandContext` (`isArgUsable(i)`, `getStringArg(i)`, `getPlayerArg(i)`, `getPlayer()`), and args are **0-indexed excluding the command name** — `/worldset create foo` puts `create` at 0 and `foo` at 1.

- `/worldback <world> <player>`
- `/worldset <create|add|remove|join|teleport|spawnpoint> ...`

Messages use legacy `&` color codes passed straight to `ctx.sendMessage`.
