package host.plas.worldback.events;

import gg.drak.thebase.async.AsyncUtils;
import host.plas.bou.scheduling.TaskManager;
import host.plas.worldback.WorldBack;
import host.plas.worldback.data.PlayerData;
import host.plas.worldback.data.PlayerManager;
import host.plas.worldback.data.WorldBackSet;
import host.plas.worldback.data.WorldSetManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.World.Environment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerRespawnEvent;

import java.util.Optional;
import java.util.UUID;

/**
 * Records where each player was in every world, and puts them back there when they return.
 * <p>
 * Extends {@link AbstractConglomerate}, which self-registers in its constructor -- simply
 * constructing this class registers every handler below.
 * <p>
 * Responsibilities are split across handlers because Bukkit reports the relevant moments
 * separately: {@link #onWorldMove} keeps the running position within a world,
 * {@link #onChangedWorld} handles the actual world transition (a {@link PlayerMoveEvent}
 * never spans two worlds), and {@link #onPortal} briefly suppresses <em>saving</em> so portal
 * exit coordinates are not mistaken for where the player chose to stand.
 * <p>
 * Note the asymmetry: restoring a player on arrival and recording where they stood are
 * separate concerns with separate suppression. A portal arrival still restores.
 */
public class MainListener extends AbstractConglomerate {
    /**
     * On login, returns the player to their remembered spot within whichever WorldSet they
     * logged into.
     * <p>
     * Prefers the set's last-visited world over the world they actually logged into, so a
     * player who quit in the nether comes back to the nether. Skips the teleport when they are
     * already within five blocks of the target, to avoid a pointless jolt on every login.
     * <p>
     * Runs asynchronously because the player's data may not be loaded yet; the teleport itself
     * hops back via {@code TaskManager}.
     */
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();

        AsyncUtils.executeAsync(() -> {
            PlayerData data = PlayerManager.getOrCreatePlayer(player);
            data.waitUntilFullyLoaded();

            // Check if player's current world belongs to a WorldSet
            World currentWorld = player.getWorld();
            if (currentWorld != null) {
                Optional<WorldBackSet> worldSetOpt = WorldSetManager.getWorldSetByWorld(currentWorld);
                if (worldSetOpt.isPresent()) {
                    WorldBackSet worldBackSet = worldSetOpt.get();
                    
                    // Check if player has a last world for this WorldSet
                    String lastWorldName = data.getLastWorldForWorldSet(worldBackSet.getName());
                    
                    // Determine which world to teleport to
                    World targetWorld = null;
                    Location targetLoc = null;
                    
                    if (lastWorldName != null) {
                        World lastWorld = Bukkit.getWorld(lastWorldName);
                        if (lastWorld != null && worldBackSet.containsWorld(lastWorld)) {
                            targetLoc = data.getWorldLoc(lastWorld);
                            if (targetLoc != null) {
                                targetWorld = lastWorld;
                            }
                        }
                    }
                    
                    // If no location in last world, check current world for saved location
                    if (targetLoc == null) {
                        targetLoc = data.getWorldLoc(currentWorld);
                        if (targetLoc != null) {
                            targetWorld = currentWorld;
                        }
                    }
                    
                    // If we found a location, teleport there (unless they're already very close)
                    if (targetLoc != null && targetWorld != null) {
                        final Location finalLoc = targetLoc;
                        final World finalWorld = targetWorld;
                        TaskManager.runTask(() -> {
                            // Only teleport if player is not already very close to the saved location
                            Location currentLoc = player.getLocation();
                            if (currentLoc.getWorld() == finalWorld && 
                                currentLoc.distance(finalLoc) > 5.0) { // More than 5 blocks away
                                TaskManager.teleport(player, finalLoc);
                            }
                        });
                        // Update tracking
                        data.setLastWorldForWorldSet(worldBackSet.getName(), targetWorld.getName());
                        data.save();
                        return;
                    }
                    
                    // Track that player is in this world for this WorldSet
                    data.setLastWorldForWorldSet(worldBackSet.getName(), currentWorld.getName());
                    data.save();
                }
            }
        });
    }

    /**
     * On disconnect, records the player's final position and flushes their data to the
     * database, then unloads it from memory.
     * <p>
     * The position is snapshotted synchronously, but the save happens on an async task that
     * first waits for any in-flight load -- saving immediately could write empty placeholder
     * data over a good row, or have the arriving load discard the position just recorded.
     * The write itself is synchronous within that task so it cannot be dropped.
     */
    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();

        // Snapshot the location on the main thread; the save itself must wait for the
        // load to finish first, since augment() replaces worldPlaces wholesale and would
        // otherwise discard this position -- or write empty data over a good row.
        Location location = player.getLocation();

        AsyncUtils.executeAsync(() -> {
            PlayerData data = PlayerManager.getOrCreatePlayer(player);
            data.waitUntilFullyLoaded();

            data.putWorldLoc(location);

            // Track last world per WorldSet when player quits
            if (location.getWorld() != null) {
                Optional<WorldBackSet> worldSetOpt = WorldSetManager.getWorldSetByWorld(location.getWorld());
                worldSetOpt.ifPresent(worldBackSet -> data.setLastWorldForWorldSet(worldBackSet.getName(), location.getWorld().getName()));
            }

            data.saveAndUnload(false);
        });
    }

    /**
     * UUIDs of players who just used a portal.
     * <p>
     * While a player is in this set, {@link #onWorldMove} stops recording their position, so
     * the portal's exit coordinates are never saved as the player's "last spot" -- otherwise
     * returning to that world would drop them straight back into the portal and bounce them
     * through it again.
     * <p>
     * This suppresses <em>saving</em> only. {@link #onChangedWorld} deliberately ignores this
     * flag and still restores the player on a portal arrival; suppressing that too would mean
     * portals -- the most common world change there is -- never returned anyone to where they
     * left off.
     * <p>
     * Keyed by UUID rather than by {@link Player}: holding Player instances would keep the
     * whole entity alive if the cleanup task below never ran (e.g. the player disconnects
     * mid-portal).
     */
    private static final java.util.Set<UUID> justUsedPortal = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * UUIDs of players currently being teleported by this plugin's own commands.
     * <p>
     * {@code /worldback} and {@code /worldset join|teleport} pick a destination deliberately
     * (a remembered spot, a WorldSet spawnpoint, a world spawn) and then teleport there. That
     * teleport crosses worlds, which fires {@link PlayerChangedWorldEvent} -- without this
     * guard {@link #onChangedWorld} would immediately move the player again and override the
     * destination the command just chose.
     *
     * @see #suppressWorldChange(UUID)
     * @see #allowWorldChange(UUID)
     */
    private static final java.util.Set<UUID> suppressedWorldChanges = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Marks a player's next world change as plugin-initiated, so {@link #onChangedWorld}
     * leaves their destination alone.
     * <p>
     * Callers must pair this with {@link #allowWorldChange(UUID)} once the teleport has
     * been issued, or the player stops being tracked across worlds entirely.
     *
     * @param uuid the player to suppress handling for
     */
    public static void suppressWorldChange(UUID uuid) {
        if (uuid != null) suppressedWorldChanges.add(uuid);
    }

    /**
     * Lifts the suppression applied by {@link #suppressWorldChange(UUID)}.
     *
     * @param uuid the player to resume handling for
     */
    public static void allowWorldChange(UUID uuid) {
        if (uuid != null) suppressedWorldChanges.remove(uuid);
    }

    /**
     * Handles portal transitions, deferring the location save until the player has stepped
     * clear of the portal.
     * <p>
     * Saving on arrival would record the portal's own exit coordinates as the player's last
     * spot in that world; returning there later would drop them back inside the portal and
     * bounce them straight through it again. Instead the player is marked in
     * {@link #justUsedPortal} -- which stops {@link #onWorldMove} recording anything -- and
     * their position is saved a second later, by which time they have had a chance to walk out.
     * <p>
     * {@link #onChangedWorld} still runs on a portal arrival and restores the player to their
     * remembered spot in the destination world. The delayed save below then simply records
     * that restored position, so the two do not conflict.
     */
    @EventHandler
    public void onPortal(PlayerPortalEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        // Mark player as using portal - we save the location once they've stepped clear.
        justUsedPortal.add(uuid);

        // Record the position a second after the transition, by which time the player has
        // had a chance to walk out of the portal, then lift the suppression.
        TaskManager.runTaskLater(() -> {
            try {
                if (! player.isOnline()) return;

                Location loc = player.getLocation();
                if (loc == null || loc.getWorld() == null) return;

                // Snapshot on the main thread, then load and save off it.
                final Location exitLoc = loc;
                final World exitWorld = loc.getWorld();

                AsyncUtils.executeAsync(() -> {
                    PlayerData data = PlayerManager.getOrCreatePlayer(player);
                    data.waitUntilFullyLoaded();

                    // Save the location AFTER the player has moved away from the portal
                    data.putWorldLoc(exitLoc);

                    // Track last world per WorldSet
                    Optional<WorldBackSet> worldSetOpt = WorldSetManager.getWorldSetByWorld(exitWorld);
                    worldSetOpt.ifPresent(worldBackSet -> data.setLastWorldForWorldSet(worldBackSet.getName(), exitWorld.getName()));

                    data.save();
                });
            } finally {
                // Always lift the suppression, even if the player logged out or the save
                // failed -- a stale entry here would silently stop tracking them forever.
                justUsedPortal.remove(uuid);
            }
        }, 20L); // 1 second delay to give the player time to move away from the portal
    }

    /**
     * Keeps each player's current position up to date as they walk around.
     * <p>
     * Fires very frequently, so it does no I/O -- it only updates the in-memory map, which
     * {@link host.plas.worldback.tickers.SaveTicker} flushes periodically.
     */
    @EventHandler
    public void onWorldMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();

        Location from = event.getFrom();

        if (from == null) return;
        if (from.getWorld() == null) return;

        // Skip if player just used a portal - the portal handler saves the exit location
        // once they have stepped clear of it.
        if (justUsedPortal.contains(player.getUniqueId())) {
            return;
        }

        PlayerData data = PlayerManager.getOrCreatePlayer(player);

        // PlayerMoveEvent never crosses worlds -- a world change arrives as a teleport and
        // is handled by onChangedWorld below. This handler only keeps the per-tick position.
        data.putWorldLoc(from);
    }

    /**
     * Sends the player to their remembered spot whenever they arrive in a new world.
     * <p>
     * This is the plugin's core behaviour. It lives here rather than in
     * {@link #onWorldMove} because {@link PlayerMoveEvent} never fires with its from/to
     * in different worlds -- a world change reaches the server as a teleport, so the
     * old {@code fromWorld != toWorld} check in the move handler could never be true.
     */
    @EventHandler
    public void onChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();

        World toWorld = player.getWorld();
        if (toWorld == null) return;

        // Note: justUsedPortal is deliberately NOT checked here. That flag suppresses
        // *saving* the portal exit as the player's remembered spot; it must not suppress
        // *restoring*, or portals -- by far the most common way to change worlds -- would
        // never return the player to where they left off, which is the whole point of the
        // plugin. The portal task's later putWorldLoc then simply records the restored
        // position, which is idempotent.

        // Plugin-initiated teleports are left alone -- those already chose a destination.
        if (suppressedWorldChanges.contains(player.getUniqueId())) return;

        // Ignored worlds are not tracked or restored at all.
        if (WorldBack.getMainConfig().getIgnoredWorlds().contains(toWorld.getName())) return;

        AsyncUtils.executeAsync(() -> {
            PlayerData data = PlayerManager.getOrCreatePlayer(player);
            data.waitUntilFullyLoaded();

            // Track last world per WorldSet when player changes worlds
            Optional<WorldBackSet> toWorldSetOpt = WorldSetManager.getWorldSetByWorld(toWorld);
            toWorldSetOpt.ifPresent(worldBackSet -> data.setLastWorldForWorldSet(worldBackSet.getName(), toWorld.getName()));

            // Only move the player when we actually remember a spot for this world.
            // teleportWorldLoc's spawn fallback is deliberately NOT used here: on a passive
            // arrival (another plugin's warp, a hub selector, a plain /tp) a player with no
            // saved location would be yanked to world spawn, overriding wherever they were
            // sent. That fallback belongs to explicit requests like /worldback.
            Location remembered = data.getWorldLoc(toWorld);
            if (remembered != null) {
                TaskManager.teleport(player, remembered);
            }

            data.save();
        });
    }

    /**
     * Redirects respawns to the WorldSet's spawnpoint, so dying in a set's nether does not
     * throw the player back to the main world spawn.
     * <p>
     * Runs at {@link EventPriority#HIGHEST} to see the final respawn location other plugins
     * have chosen, and defers to a bed or respawn anchor when the player has one.
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();

        // Respect a bed/anchor spawn or a respawn location another plugin already chose.
        if (event.isBedSpawn() || event.isAnchorSpawn()) return;

        // The event must be mutated synchronously, before the handler returns -- setting
        // the respawn location from an async task is discarded, as the event has by then
        // already completed. Everything below only reads config and cached WorldSets.
        Location deathLocation = player.getLastDeathLocation();
        World deathWorld = deathLocation != null ? deathLocation.getWorld() : null;
        if (deathWorld == null) return;

        Optional<WorldBackSet> worldSetOpt = WorldSetManager.getWorldSetByWorld(deathWorld);
        if (worldSetOpt.isEmpty()) return;

        WorldBackSet worldBackSet = worldSetOpt.get();

        // Check if WorldSet has a spawnpoint
        if (worldBackSet.hasSpawnpoint()) {
            event.setRespawnLocation(worldBackSet.getSpawnpoint());
            return;
        }

        // No spawnpoint set - find first OVERWORLD world in WorldSet
        for (String worldName : worldBackSet.getWorldNames()) {
            World w = Bukkit.getWorld(worldName);
            if (w != null && w.getEnvironment() == Environment.NORMAL) {
                event.setRespawnLocation(WorldBack.getMainConfig().getSpawnLocation(w));
                return;
            }
        }
    }
}
