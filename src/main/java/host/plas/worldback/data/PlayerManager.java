package host.plas.worldback.data;

import host.plas.bou.utils.UuidUtils;
import host.plas.worldback.WorldBack;
import lombok.Getter;
import lombok.Setter;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * The in-memory registry of loaded {@link PlayerData}, and the only sanctioned way to obtain
 * a player's remembered locations.
 * <p>
 * Everything here is static: the plugin keeps exactly one registry for the server's lifetime,
 * and {@link WorldBack} wires no instance of this class.
 * <p>
 * <strong>Threading.</strong> The lookup-or-load methods ({@link #getOrCreatePlayer} and
 * {@link #getOrGetPlayer}) start an asynchronous database pull and hand back data that is not
 * yet populated. Callers must follow the project's established pattern -- run inside
 * {@code AsyncUtils.executeAsync}, call {@link PlayerData#waitUntilFullyLoaded()} (which
 * busy-spins, so never on the main thread), then hop back with {@code TaskManager.runTask} for
 * any Bukkit API work. Reading or writing the location maps before that wait is a silent
 * data-loss bug, because {@link PlayerData#augment} replaces them wholesale when the load lands.
 */
public class PlayerManager {
    /**
     * Every currently loaded player's data, ordered by UUID string.
     * <p>
     * A {@link ConcurrentSkipListSet} is safe here only because {@link PlayerData} implements
     * {@code Identifiable}, whose inherited {@code compareTo} orders by identifier -- the set
     * therefore dedupes by UUID rather than by {@code equals}. Note that comparison is
     * case-<em>sensitive</em> while the lookup helpers below match case-insensitively, so
     * callers should consistently pass UUIDs in the same case
     * ({@code UUID.toString()} produces lowercase).
     */
    @Getter @Setter
    private static ConcurrentSkipListSet<PlayerData> loadedPlayers = new ConcurrentSkipListSet<>();

    /**
     * Registers a player's data, replacing whatever was previously loaded under the same UUID.
     * <p>
     * The unload-first step is not redundant: the backing set dedupes via the identifier
     * comparator, so adding a <em>different</em> instance with an existing identifier would be
     * rejected rather than overwriting. Removing first makes this a true replace, which is what
     * a re-login needs.
     *
     * @param player the data to register
     */
    public static void loadPlayer(PlayerData player) {
        unloadPlayer(player);

        loadedPlayers.add(player);
    }

    /**
     * Drops a player's data from the registry without saving it first. Callers that care about
     * persistence should go through {@link PlayerData#saveAndUnload()} instead.
     *
     * @param uuid the player's UUID in string form; matched case-insensitively
     */
    public static void unloadPlayer(String uuid) {
        getLoadedPlayers().removeIf(p -> p.getIdentifier().equalsIgnoreCase(uuid));
    }

    /**
     * Drops the given data from the registry by its identifier. Any other instance sharing that
     * UUID is removed too, since the match is on identifier rather than object identity.
     *
     * @param player the data to unregister
     */
    public static void unloadPlayer(PlayerData player) {
        unloadPlayer(player.getIdentifier());
    }

    /**
     * Looks up already-loaded data. Performs no database access, so an online player whose load
     * has not been triggered yet will not be found -- use {@link #getOrCreatePlayer} for that.
     *
     * @param uuid the player's UUID in string form; matched case-insensitively
     * @return the loaded data, or empty if nothing is registered under that UUID
     */
    public static Optional<PlayerData> getPlayer(String uuid) {
        return getLoadedPlayers().stream().filter(p -> p.getIdentifier().equalsIgnoreCase(uuid)).findFirst();
    }

    /**
     * @param uuid the player's UUID in string form
     * @return whether data for that UUID is currently in memory; says nothing about whether the
     *         player has a database row
     */
    public static boolean hasPlayer(String uuid) {
        return getPlayer(uuid).isPresent();
    }

    /**
     * Persists a player's data asynchronously. Unsafe during shutdown, where the write would be
     * cut off before it lands -- use {@link #savePlayer(PlayerData, boolean)} with
     * {@code async = false} there.
     *
     * @param player the data to write
     */
    public static void savePlayer(PlayerData player) {
        WorldBack.getDatabase().putPlayer(player);
    }

    /**
     * Persists a player's data.
     *
     * @param player the data to write
     * @param async  {@code false} to block until the write completes, as
     *               {@code onBaseDisable} requires
     */
    public static void savePlayer(PlayerData player, boolean async) {
        WorldBack.getDatabase().putPlayer(player, async);
    }

    /**
     * Builds empty data for an online player. The result is neither registered nor populated
     * from the database; {@link #getOrCreatePlayer} is the method that does both.
     *
     * @param player the online player
     * @return fresh, unloaded data
     */
    public static PlayerData createPlayer(Player player) {
        return new PlayerData(player);
    }

    /**
     * Builds empty data for a player known only by UUID, with a blank name until a load fills
     * it in. "Temporary" in the sense that it stands in for an offline player rather than an
     * online session; it is still registered like any other entry once {@code load()} is called.
     *
     * @param uuid the player's UUID in string form
     * @return fresh, unloaded data
     */
    public static PlayerData createTemporaryPlayer(String uuid) {
        return new PlayerData(uuid);
    }

    /**
     * Returns an online player's data, loading it from the database if it is not already in
     * memory. The normal entry point for event handlers and commands.
     * <p>
     * On a miss this registers the new instance <em>before</em> the database pull resolves and
     * returns immediately, so the returned data is not yet usable -- see the class
     * documentation's threading contract. Because {@link #getPlayer} makes the hit path cheap,
     * calling this repeatedly is fine.
     * <p>
     * Unlike {@link #getOrGetPlayer}, the augment is not a read-only get: a player with no
     * existing row has an empty one written for them.
     *
     * @param player the online player
     * @return their data, loaded or loading
     */
    public static PlayerData getOrCreatePlayer(Player player) {
        String uuid = player.getUniqueId().toString();

        Optional<PlayerData> data = getPlayer(uuid);
        if (data.isPresent()) return data.get();

        PlayerData d = createPlayer(player);
        d.load();

        d.augment(WorldBack.getDatabase().pullPlayerThreaded(uuid), false);

        return d;
    }

    /**
     * Returns a possibly-offline player's data by UUID, loading it from the database if needed.
     * Used by admin commands that act on players who are not online.
     * <p>
     * Read-only in the sense that matters: the augment is performed with {@code isGet = true},
     * so a player with no existing row does <em>not</em> get an empty one written for them --
     * the returned data simply stays empty. This avoids littering the table with rows for
     * mistyped names.
     * <p>
     * As with {@link #getOrCreatePlayer}, the returned data may still be loading; see the class
     * documentation's threading contract.
     *
     * @param uuid the player's UUID in string form
     * @return their data, or empty if {@code uuid} is not a well-formed player UUID or the
     *         player has never joined this server
     */
    public static Optional<PlayerData> getOrGetPlayer(String uuid) {
        Optional<PlayerData> data = getPlayer(uuid);
        if (data.isPresent()) return data;

        if (! UuidUtils.isValidPlayerUUID(uuid)) return Optional.empty();
        OfflinePlayer player = Bukkit.getOfflinePlayer(UUID.fromString(uuid));
        if (! player.hasPlayedBefore()) return Optional.empty();

        PlayerData d = createTemporaryPlayer(uuid);
        d.setName(player.getName());
        d.load();

        d.augment(WorldBack.getDatabase().pullPlayerThreaded(uuid), true);

        return Optional.of(d);
    }
}
