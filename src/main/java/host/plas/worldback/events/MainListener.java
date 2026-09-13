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
 * never spans two worlds), and {@link #onPortal} suppresses both for a moment so portal
 * exit coordinates are not mistaken for where the player chose to stand.
 */
public class MainListener extends AbstractConglomerate {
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
                if (worldSetOpt.isPresent()) {
                    WorldBackSet worldBackSet = worldSetOpt.get();
                    data.setLastWorldForWorldSet(worldBackSet.getName(), location.getWorld().getName());
                }
            }

            data.saveAndUnload(false);
        });
    }

    /**
     * UUIDs of players who just used a portal.
     * <p>
     * While a player is in this set, {@link #onWorldMove} and {@link #onChangedWorld} leave
     * their location alone, so the portal's exit coordinates are never recorded as the
     * player's "last spot" -- otherwise returning to that world would drop them straight
     * back into the portal and bounce them through it again.
     * <p>
     * Keyed by UUID rather than by {@link Player}: holding Player instances would keep the
     * whole entity alive if the cleanup task below never ran (e.g. the player disconnects
     * mid-portal).
     */
    private static final java.util.Set<UUID> justUsedPortal = java.util.concurrent.ConcurrentHashMap.newKeySet();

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
                    if (worldSetOpt.isPresent()) {
                        WorldBackSet worldBackSet = worldSetOpt.get();
                        data.setLastWorldForWorldSet(worldBackSet.getName(), exitWorld.getName());
                    }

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

        // Portal transitions are handled by onPortal, which records the post-teleport
        // location once the player has moved clear of the portal. Teleporting them again
        // here would fight that, and would send them back through the portal they just took.
        if (justUsedPortal.contains(player.getUniqueId())) return;

        AsyncUtils.executeAsync(() -> {
            PlayerData data = PlayerManager.getOrCreatePlayer(player);
            data.waitUntilFullyLoaded();

            // Track last world per WorldSet when player changes worlds
            Optional<WorldBackSet> toWorldSetOpt = WorldSetManager.getWorldSetByWorld(toWorld);
            if (toWorldSetOpt.isPresent()) {
                WorldBackSet worldBackSet = toWorldSetOpt.get();
                data.setLastWorldForWorldSet(worldBackSet.getName(), toWorld.getName());
            }

            data.teleportWorldLoc(toWorld);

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
