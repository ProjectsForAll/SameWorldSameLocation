package host.plas.worldback.data;

import host.plas.worldback.WorldBack;
import lombok.Getter;
import lombok.Setter;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * The in-memory cache of {@link WorldBackSet}s, backed by {@code config.yml} rather than the
 * database.
 * <p>
 * Everything is static, matching {@link PlayerManager}. {@code WorldBack.onBaseEnabled} primes
 * the cache with {@link #loadWorldSets()} once the config is available; after that the lookup
 * methods fall back to reading config on a cache miss and promote whatever they find, so the
 * cache converges on the full set without an explicit refresh.
 * <p>
 * <strong>Name kept for continuity.</strong> The managed type was renamed from {@code WorldSet}
 * to {@link WorldBackSet} to avoid clashing with BukkitOfUtils' own
 * {@link host.plas.bou.world.WorldSet}; this class was deliberately left as
 * {@code WorldSetManager}.
 * <p>
 * These are ordinary config reads and writes with no locking beyond the concurrent set itself,
 * so treat concurrent mutation of the same named set as unsupported. Config I/O here is
 * synchronous -- avoid calling the loading paths in a hot main-thread loop.
 */
public class WorldSetManager {
    /**
     * Every WorldSet currently in memory, ordered by identifier.
     * <p>
     * Safe as a {@link ConcurrentSkipListSet} because {@link WorldBackSet} inherits
     * {@code Identifiable}'s identifier-based {@code compareTo}; the set therefore dedupes by
     * set name rather than by {@code equals}. That comparison is case-sensitive while the
     * lookups below are case-insensitive.
     * <p>
     * This is a cache, not the source of truth -- {@code config.yml} is. An entry here can be
     * stale if the file was edited by hand since the last {@link #loadWorldSets()}.
     */
    @Getter @Setter
    private static ConcurrentSkipListSet<WorldBackSet> loadedWorldBackSets = new ConcurrentSkipListSet<>();

    /**
     * Creates a new, empty WorldSet and immediately writes it to {@code config.yml} so it
     * survives a restart even before any worlds are added.
     * <p>
     * Does not check for an existing set of the same name: because the cache dedupes by
     * identifier, adding a duplicate name is a no-op on the cache while the save still
     * overwrites the config entry. Callers that care should check {@link #getWorldSet(String)}
     * first.
     *
     * @param name the set's name, which becomes its {@code config.yml} key
     * @return the newly created set
     */
    public static WorldBackSet createWorldSet(String name) {
        WorldBackSet worldBackSet = new WorldBackSet(name);
        getLoadedWorldBackSets().add(worldBackSet);
        WorldBack.getMainConfig().saveWorldSet(worldBackSet);
        return worldBackSet;
    }

    /**
     * Resolves a WorldSet by name, checking the cache first and falling back to a
     * {@code config.yml} read.
     * <p>
     * A successful config read is promoted into the cache as a side effect, so this is not a
     * pure query -- {@link #removeWorldSet(String)} relies on that. Name matching is
     * case-insensitive against the cache but exact against config, so a set that is not yet
     * cached will only be found under its exact configured spelling.
     *
     * @param name the set's name
     * @return the set, or empty if no such set exists in memory or in config
     */
    public static Optional<WorldBackSet> getWorldSet(String name) {
        // First check loaded WorldSets
        Optional<WorldBackSet> loaded = getLoadedWorldBackSets().stream()
                .filter(ws -> ws.getName().equalsIgnoreCase(name))
                .findFirst();
        if (loaded.isPresent()) {
            return loaded;
        }

        // If not loaded, try loading from config
        return WorldBack.getMainConfig().getWorldSet(name).map(ws -> {
            getLoadedWorldBackSets().add(ws);
            return ws;
        });
    }

    /**
     * Finds the WorldSet containing the named world.
     * <p>
     * Resolves the name through {@code Bukkit.getWorld} first, so this only works for
     * <em>loaded</em> worlds -- an unloaded or misspelled world name yields empty rather than
     * matching a config entry that names it.
     *
     * @param worldName the world's name
     * @return the owning set, or empty if the world is not loaded or belongs to no set
     */
    public static Optional<WorldBackSet> getWorldSetByWorld(String worldName) {
        return getWorldSetByWorld(Bukkit.getWorld(worldName));
    }

    /**
     * Finds the WorldSet containing a world, checking the cache before falling back to scanning
     * every set in {@code config.yml}.
     * <p>
     * A world belongs to at most one set by convention; if config lists it in several, the
     * first match wins arbitrarily. As with {@link #getWorldSet(String)}, a set found in config
     * is promoted into the cache. The fallback re-reads and re-parses the whole
     * {@code worldsets} section, which is why the cache exists -- do not call this in a tight
     * loop before {@link #loadWorldSets()} has run.
     *
     * @param world the world to look up; may be {@code null}
     * @return the owning set, or empty for {@code null} or a world in no set
     */
    public static Optional<WorldBackSet> getWorldSetByWorld(World world) {
        if (world == null) return Optional.empty();

        // Check loaded WorldSets first
        Optional<WorldBackSet> found = getLoadedWorldBackSets().stream()
                .filter(ws -> ws.containsWorld(world))
                .findFirst();
        if (found.isPresent()) {
            return found;
        }

        // If not found, check all WorldSets from config
        List<WorldBackSet> allWorldBackSets = WorldBack.getMainConfig().getAllWorldSets();
        for (WorldBackSet worldBackSet : allWorldBackSets) {
            if (worldBackSet.containsWorld(world)) {
                getLoadedWorldBackSets().add(worldBackSet);
                return Optional.of(worldBackSet);
            }
        }

        return Optional.empty();
    }

    /**
     * Writes a WorldSet's worlds and spawnpoint back to {@code config.yml}. Call this after any
     * mutation ({@link WorldBackSet#addWorld}, {@link WorldBackSet#removeWorld},
     * {@code setSpawnpoint}) -- those only change memory.
     * <p>
     * Does not add the set to the cache; a set obtained from one of the lookup methods is
     * already there.
     *
     * @param worldBackSet the set to persist
     */
    public static void saveWorldSet(WorldBackSet worldBackSet) {
        WorldBack.getMainConfig().saveWorldSet(worldBackSet);
    }

    /**
     * Replaces the entire cache with a fresh read of {@code config.yml}. Called last in
     * {@code WorldBack.onBaseEnabled}, once the config exists, and usable afterwards to pick up
     * hand edits to the file.
     * <p>
     * Existing {@link WorldBackSet} instances are discarded rather than updated in place, so any
     * reference held elsewhere becomes detached -- mutating it afterwards changes an object the
     * manager no longer tracks. Unsaved in-memory changes are lost.
     */
    public static void loadWorldSets() {
        List<WorldBackSet> worldBackSets = WorldBack.getMainConfig().getAllWorldSets();
        getLoadedWorldBackSets().clear();
        getLoadedWorldBackSets().addAll(worldBackSets);
    }

    /**
     * Deletes a WorldSet from both the cache and {@code config.yml}.
     * <p>
     * Two wrinkles worth knowing. First, the existence check goes through
     * {@link #getWorldSet(String)}, which <em>loads</em> a config-only set into the cache before
     * this method removes it again -- harmless, but it means the method is not read-only on the
     * way to a negative answer. Second, the config delete is a raw
     * {@link YamlConfiguration} load/save of {@code config.yml}, side-stepping the framework's
     * own resource; the in-memory {@code MainConfig} resource is therefore not updated here and
     * only catches up on its next {@code reloadResource()}. A failure to write is logged, not
     * thrown, so a {@code true} return means the set left the cache -- not necessarily that the
     * file was updated.
     *
     * @param name the set's name
     * @return {@code true} if a matching set existed and was removed from the cache,
     *         {@code false} if no such set was found
     */
    public static boolean removeWorldSet(String name) {
        Optional<WorldBackSet> worldSet = getWorldSet(name);
        if (worldSet.isPresent()) {
            getLoadedWorldBackSets().remove(worldSet.get());
            // Remove from config by setting it to null or deleting the key
            try {
                java.io.File configFile = new java.io.File(WorldBack.getInstance().getDataFolder(), "config.yml");
                YamlConfiguration yamlConfig = YamlConfiguration.loadConfiguration(configFile);
                yamlConfig.set("worldsets." + name, null);
                yamlConfig.save(configFile);
            } catch (Throwable e) {
                WorldBack.getInstance().logWarning("Failed to remove WorldSet " + name, e);
            }
            return true;
        }
        return false;
    }

    /**
     * Names of the WorldSets currently in the cache.
     * <p>
     * Reads the cache only -- a set that exists in {@code config.yml} but has not been touched
     * since startup will be missing unless {@link #loadWorldSets()} has run. The result is a
     * fresh copy; mutating it does not affect the manager.
     *
     * @return a new sorted set of set names
     */
    public static ConcurrentSkipListSet<String> getAllWorldSetNames() {
        ConcurrentSkipListSet<String> names = new ConcurrentSkipListSet<>();
        for (WorldBackSet ws : getLoadedWorldBackSets()) {
            names.add(ws.getName());
        }
        return names;
    }

    /**
     * {@link #getAllWorldSetNames()} in array form, for command tab-completion APIs that expect
     * varargs or a {@code String[]} of suggestions.
     *
     * @return the cached set names, alphabetically ordered
     */
    public static String[] getAllWorldSetNamesAsArray() {
        ConcurrentSkipListSet<String> namesSet = getAllWorldSetNames();
        return namesSet.toArray(new String[0]);
    }
}