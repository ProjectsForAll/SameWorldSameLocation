package host.plas.worldback.data;

import gg.drak.thebase.objects.Identifiable;
import host.plas.bou.scheduling.TaskManager;
import host.plas.worldback.WorldBack;
import lombok.Getter;
import lombok.Setter;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One player's remembered positions -- where they last stood in each world, and which world
 * they were last in for each WorldSet.
 * <p>
 * Instances are loaded from SQL <em>asynchronously</em>. Until that load finishes,
 * {@link #worldPlaces} and {@link #lastWorldPerWorldSet} hold placeholder state and
 * {@link #isFullyLoaded()} reports {@code false}. Anything reading or writing those maps must
 * first call {@link #waitUntilFullyLoaded()}, which busy-spins and is therefore only safe off
 * the main thread:
 * <pre>{@code
 * AsyncUtils.executeAsync(() -> {
 *     PlayerData data = PlayerManager.getOrCreatePlayer(player);
 *     data.waitUntilFullyLoaded();
 *     ...
 *     TaskManager.runTask(() -> doBukkitApiWork());
 * });
 * }</pre>
 * Storing a location <em>before</em> that wait is a silent data-loss bug: {@link #augment}
 * replaces both maps wholesale when the load lands, discarding anything written in the interim.
 * <p>
 * Implements {@link Identifiable}, whose {@code compareTo} orders by identifier (the player's
 * UUID string) -- that ordering is what lets {@link PlayerManager} hold these in a
 * {@code ConcurrentSkipListSet}.
 */
@Getter @Setter
public class PlayerData implements Identifiable {
    /**
     * How long {@link #waitUntilFullyLoaded()} will spin before giving up and proceeding with
     * whatever data it has. A backstop against a load that never completes, which would
     * otherwise hang the calling thread forever and silently do nothing.
     */
    public static final long LOAD_TIMEOUT_MILLIS = 5_000L;

    /** The player's UUID, in string form. Also the primary key of their database row. */
    private String identifier;

    /** The player's last known username, kept for readability of the database table. */
    private String name;

    /**
     * Maps world name to the player's last position in that world.
     * <p>
     * Only contains worlds that were loaded when this data was pulled --
     * deserialization skips worlds {@link Bukkit#getWorld} cannot resolve. Locations for
     * unloaded worlds survive in {@link #rawWorldLocs} instead.
     */
    private ConcurrentSkipListMap<String, Location> worldPlaces;

    /**
     * Whether the asynchronous load has finished. Guards the maps above; see the class
     * documentation for the required access pattern.
     */
    private AtomicBoolean fullyLoaded;

    /**
     * Maps a WorldSet's name to the name of the member world the player was last in.
     * <p>
     * Lets {@code /worldset join} and {@code /worldset teleport} return a player to whichever
     * world of the set they actually left from, rather than always the set's first world.
     */
    private ConcurrentSkipListMap<String, String> lastWorldPerWorldSet;

    /**
     * The raw WorldLocs JSON this data was last pulled with. Kept so that saves can
     * preserve locations for worlds that were not loaded at pull time -- those never
     * make it into {@link #worldPlaces} and would otherwise be erased on the next save.
     * <p>
     * This is a snapshot taken at pull time and is <em>not</em> refreshed on save. It stays
     * correct because data is unloaded when the player quits and re-pulled when they return,
     * so it never outlives a world load/unload cycle. A future save path that keeps a
     * {@link PlayerData} loaded across such a cycle would invalidate that assumption.
     */
    private String rawWorldLocs;

    /**
     * Creates empty data for a player. The maps start empty and {@code fullyLoaded} starts
     * {@code false}; call {@link #augment} to populate it from the database.
     *
     * @param identifier the player's UUID in string form
     * @param name       the player's username
     */
    public PlayerData(String identifier, String name) {
        this.identifier = identifier;
        this.name = name;
        this.worldPlaces = new ConcurrentSkipListMap<>();
        this.lastWorldPerWorldSet = new ConcurrentSkipListMap<>();
        this.fullyLoaded = new AtomicBoolean(false);
    }

    /**
     * Creates empty data for an online player, taking their UUID and current username.
     *
     * @param player the player to create data for
     */
    public PlayerData(Player player) {
        this(player.getUniqueId().toString(), player.getName());
    }

    /**
     * Creates empty data for a player known only by UUID, leaving the name blank until a
     * load fills it in. Used for offline lookups.
     *
     * @param uuid the player's UUID in string form
     */
    public PlayerData(String uuid) {
        this(uuid, "");
    }

    /**
     * Resolves this data back to an online {@link Player}.
     *
     * @return the player, or empty if they are offline or the identifier is not a valid UUID
     */
    public Optional<Player> asPlayer() {
        try {
            return Optional.ofNullable(Bukkit.getPlayer(UUID.fromString(identifier)));
        } catch (Throwable e) {
            WorldBack.getInstance().logWarning("Failed to get player from identifier: " + identifier, e);

            return Optional.empty();
        }
    }

    /**
     * Resolves this data to an {@link OfflinePlayer}, which need not have played before.
     *
     * @return the offline player, or empty if the identifier is not a valid UUID
     */
    public Optional<OfflinePlayer> asOfflinePlayer() {
        try {
            return Optional.of(Bukkit.getOfflinePlayer(UUID.fromString(identifier)));
        } catch (Throwable e) {
            WorldBack.getInstance().logWarning("Failed to get offline player from identifier: " + identifier, e);

            return Optional.empty();
        }
    }

    /**
     * @return whether the player this data belongs to is currently online
     */
    public boolean isOnline() {
        return asPlayer().isPresent();
    }

    /** Registers this data in {@link PlayerManager}'s loaded set, replacing any prior entry. */
    public void load() {
        PlayerManager.loadPlayer(this);
    }

    /** Removes this data from {@link PlayerManager}'s loaded set. Does not save first. */
    public void unload() {
        PlayerManager.unloadPlayer(this);
    }

    /** Writes this data to the database asynchronously. */
    public void save() {
        PlayerManager.savePlayer(this);
    }

    /**
     * Writes this data to the database.
     *
     * @param async {@code false} to block until the write completes -- required during
     *              shutdown, where an async write would be cut off before it lands
     */
    public void save(boolean async) {
        PlayerManager.savePlayer(this, async);
    }

    /**
     * Fills this instance in from a pending database load, then marks it fully loaded.
     * <p>
     * Replaces {@link #worldPlaces} and {@link #lastWorldPerWorldSet} <em>wholesale</em>, so
     * anything written to those maps between construction and completion is lost. That is why
     * callers must {@link #waitUntilFullyLoaded()} before storing anything.
     * <p>
     * {@code fullyLoaded} is set even when the load fails, so a database error cannot leave
     * {@link #waitUntilFullyLoaded()} spinning forever.
     *
     * @param future the in-flight load; empty means the player has no row yet
     * @param isGet  {@code true} for a read-only lookup. When {@code false} and no row exists,
     *               one is created by saving this (empty) data immediately.
     */
    public void augment(CompletableFuture<Optional<PlayerData>> future, boolean isGet) {
        fullyLoaded.set(false);

        future.whenComplete((data, error) -> {
            if (error != null) {
                WorldBack.getInstance().logWarning("Failed to augment player data", error);

                this.fullyLoaded.set(true);
                return;
            }

            if (data.isPresent()) {
                PlayerData newData = data.get();

                this.name = newData.getName();
                this.worldPlaces = newData.getWorldPlaces();
                this.lastWorldPerWorldSet = newData.getLastWorldPerWorldSet();
                this.rawWorldLocs = newData.getRawWorldLocs();
            } else {
                if (! isGet) {
                    this.save();
                }
            }

            this.fullyLoaded.set(true);
        });
    }

    /**
     * @return whether the asynchronous load has completed (successfully or not)
     */
    public boolean isFullyLoaded() {
        return fullyLoaded.get();
    }

    /**
     * Saves this data, then drops it from the loaded set. Used when a player disconnects.
     *
     * @param async {@code false} to block until the write completes
     */
    public void saveAndUnload(boolean async) {
        save(async);
        unload();
    }

    /** Saves this data asynchronously, then drops it from the loaded set. */
    public void saveAndUnload() {
        saveAndUnload(true);
    }

    /**
     * Blocks until the asynchronous load has completed.
     * <p>
     * <strong>Busy-spins</strong> -- it burns the calling thread rather than parking it, so it
     * must never be called on the main server thread. Use it only inside
     * {@code AsyncUtils.executeAsync}, or from a BOU {@code BaseRunnable}, whose {@code run()}
     * is itself dispatched asynchronously.
     *
     * Gives up after {@link #LOAD_TIMEOUT_MILLIS} and logs, rather than spinning forever. The
     * load normally completes or fails quickly, but {@code AsyncUtils.executeAsync} dispatches
     * onto the common ForkJoinPool, so a caller that spins here is occupying a pool thread the
     * database pull may itself need -- an unbounded wait can deadlock on a small pool. Callers
     * must therefore treat a return as "loaded or gave up" and tolerate empty data; check
     * {@link #isFullyLoaded()} when the difference matters.
     *
     * @return this instance, for chaining
     */
    public PlayerData waitUntilFullyLoaded() {
        long deadline = System.currentTimeMillis() + LOAD_TIMEOUT_MILLIS;

        while (! isFullyLoaded()) {
            if (System.currentTimeMillis() > deadline) {
                WorldBack.getInstance().logWarning(
                        "Timed out waiting for player data to load: " + identifier
                                + " -- continuing with possibly incomplete data.");
                break;
            }

            Thread.onSpinWait();
        }

        return this;
    }

    /**
     * Records the player's position in the location's own world, replacing any previous
     * entry for it. Null locations and locations with no world are ignored.
     * <p>
     * Call {@link #waitUntilFullyLoaded()} first, or the load may overwrite this.
     *
     * @param location the position to remember
     */
    public void putWorldLoc(Location location) {
        if (location == null || location.getWorld() == null) return;

        worldPlaces.put(location.getWorld().getName(), location);
    }

    /**
     * @param worldName the world to look up
     * @return the player's last position in that world, or {@code null} if none is remembered
     *         -- including when the world was not loaded at pull time
     */
    public Location getWorldLoc(String worldName) {
        return worldPlaces.get(worldName);
    }

    /**
     * @param world the world to look up
     * @return the player's last position in that world, or {@code null} if none is remembered
     *         or {@code world} is null
     */
    public Location getWorldLoc(World world) {
        if (world == null) return null;

        return getWorldLoc(world.getName());
    }

    /**
     * Sends the player to their remembered spot in the given world, falling back to that
     * world's configured spawn when nothing is remembered.
     * <p>
     * Does nothing for worlds listed under {@code ignored-worlds}, or if the player is offline.
     * Teleports via BOU's {@code TaskManager} for Folia compatibility, so the move is scheduled
     * rather than immediate -- it has not necessarily happened by the time this returns.
     * <p>
     * The spawn fallback makes this suitable for <em>explicit</em> requests such as
     * {@code /worldback}. Passive world arrivals should teleport only when
     * {@link #getWorldLoc(World)} is non-null, so a player with nothing remembered is left
     * wherever they were sent.
     *
     * @param world the destination world
     */
    public void teleportWorldLoc(World world) {
        asPlayer().ifPresent(player -> {
//            World playerWorld = player.getWorld();
//            if (playerWorld == null) return;
            if (WorldBack.getMainConfig().getIgnoredWorlds().contains(world.getName())) {
                return;
            }

            Location loc = getWorldLoc(world);
            if (loc != null) {
                TaskManager.teleport(player, loc);
            } else {
                TaskManager.teleport(player, WorldBack.getMainConfig().getSpawnLocation(world));
            }
        });
    }

    /**
     * Records which world of a WorldSet the player was most recently in.
     * <p>
     * This is the pointer {@code /worldset join} and {@code /worldset teleport} follow to
     * decide which member world to return the player to. Null arguments are ignored.
     *
     * @param worldSetName the WorldSet's name
     * @param worldName    the member world the player is in
     */
    public void setLastWorldForWorldSet(String worldSetName, String worldName) {
        if (worldSetName != null && worldName != null) {
            lastWorldPerWorldSet.put(worldSetName, worldName);
        }
    }

    /**
     * @param worldSetName the WorldSet's name
     * @return the name of the member world the player was last in, or {@code null} if they
     *         have never been tracked in that WorldSet. The world may since have been
     *         unloaded or removed from the set, so callers should re-validate it.
     */
    public String getLastWorldForWorldSet(String worldSetName) {
        return lastWorldPerWorldSet.get(worldSetName);
    }
}
