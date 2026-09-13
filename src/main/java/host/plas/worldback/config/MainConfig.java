package host.plas.worldback.config;

import gg.drak.thebase.storage.resources.flat.simple.SimpleConfiguration;
import host.plas.worldback.WorldBack;
import host.plas.worldback.data.WorldBackSet;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.Location;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListSet;


/**
 * {@code config.yml} -- the ignored-world list, optional per-world spawn overrides, and the
 * persistent store for {@link WorldBackSet}s.
 * <p>
 * WorldSets live here rather than in the database on purpose: they are server layout, edited by
 * admins, not per-player state. Only player locations go to SQL (see
 * {@link host.plas.worldback.config.DatabaseConfig}).
 * <p>
 * <strong>Only {@code ignored-worlds} is auto-created.</strong> {@link #init()} materialises
 * that key alone, so a generated {@code config.yml} contains no {@code world-spawns} and no
 * {@code worldsets} section. {@code worldsets} appears the first time a set is saved, but
 * {@code world-spawns} is never written by the plugin at all -- an admin who wants per-world
 * spawn overrides must add the section by hand. That is a deliberate consequence of the fix
 * described on {@link #getSpawnLocation(World)}.
 * <p>
 * <strong>Dual-write wart.</strong> {@link #saveWorldSet} (and
 * {@link host.plas.worldback.data.WorldSetManager#removeWorldSet}) write {@code config.yml}
 * twice: once through the framework's own resource, and again through a raw
 * {@link YamlConfiguration} load/save of the same file, the latter being the pass that
 * explicitly flushes to disk. Anything added to the save path must be mirrored in both halves
 * or it will be silently dropped.
 * <p>
 * The getters here call {@code reloadResource()} on entry, so they re-read the file each time
 * and pick up hand edits, but are far from free -- do not call them per tick.
 */
public class MainConfig extends SimpleConfiguration {
    /**
     * Binds this config to {@code config.yml} in the plugin's data folder.
     * <p>
     * The trailing {@code false} suppresses copying a packaged template, so the file starts
     * empty and is filled in by {@link #init()} plus later saves.
     */
    public MainConfig() {
        super("config.yml", WorldBack.getInstance(), false);
    }

    /**
     * Materialises the default configuration on first run.
     * <p>
     * The lone {@link #getIgnoredWorlds()} call is not a discarded read -- it writes the empty
     * {@code ignored-worlds} list when absent. It is also the reason a generated
     * {@code config.yml} shows nothing else: see the class documentation.
     */
    @Override
    public void init() {
        getIgnoredWorlds();
    }

    /**
     * Worlds this plugin leaves alone entirely -- no location is remembered for them and no
     * teleport-on-entry happens, so a player entering one keeps whatever position the server
     * gave them (see {@code PlayerData.teleportWorldLoc}). Useful for minigame or lobby worlds
     * that manage their own spawn logic.
     * <p>
     * Re-reads the file on every call, and creates the key with an empty list when missing.
     * Matching against world names is exact and case-sensitive.
     *
     * @return a new set of ignored world names; mutating it does not change the config
     */
    public ConcurrentSkipListSet<String> getIgnoredWorlds() {
        reloadResource();

        return new ConcurrentSkipListSet<>(getOrSetDefault("ignored-worlds", new ArrayList<>()));
    }

    /**
     * Returns the configured spawn override for a world, or the world's own spawn if the
     * admin has not configured one.
     * <p>
     * This deliberately only <em>reads</em> the config. Using {@code getOrSetDefault} here
     * would write the world's spawn into config.yml on the very first lookup, freezing it --
     * later changes to the world spawn (e.g. {@code /setworldspawn}) would then be ignored
     * forever, because the stale copy in config.yml would keep winning.
     * <p>
     * The consequence of reading only is that the {@code world-spawns} section is no longer
     * auto-created: nothing in the plugin ever writes it. An admin who wants a per-world spawn
     * override must add the section to {@code config.yml} by hand. Missing sub-keys within an
     * existing entry fall back to the corresponding component of the world's own spawn, so a
     * partial override (for example {@code y} only) is valid.
     * <p>
     * This is the fallback used whenever a player enters a world they have no remembered
     * location in.
     *
     * @param world the destination world; must be loaded, as its own spawn supplies both the
     *              defaults and the returned location's world
     * @return the override from {@code world-spawns.<world>} if one is configured, otherwise the
     *         world's current spawn location
     */
    public Location getSpawnLocation(World world) {
        Location location = world.getSpawnLocation();

        String key = "world-spawns." + world.getName();
        if (! getResource().contains(key)) {
            return location;
        }

        // getOrDefault reads without writing, unlike getOrSetDefault.
        double x = getResource().getOrDefault(key + ".x", location.getX());
        double y = getResource().getOrDefault(key + ".y", location.getY());
        double z = getResource().getOrDefault(key + ".z", location.getZ());

        float yaw = getResource().getOrDefault(key + ".yaw", location.getYaw());
        float pitch = getResource().getOrDefault(key + ".pitch", location.getPitch());

        return new Location(world, x, y, z, yaw, pitch);
    }

    /**
     * Reads one WorldSet out of {@code config.yml}. Normally reached through
     * {@link host.plas.worldback.data.WorldSetManager#getWorldSet(String)}, which caches the
     * result; this always re-reads the file.
     * <p>
     * <strong>Gotcha: an unloaded spawn world silently drops the spawnpoint.</strong> If
     * {@code spawnpoint.world} names a world {@code Bukkit.getWorld} cannot resolve -- typically
     * because this ran before that world finished loading -- the returned set comes back with no
     * spawnpoint, and {@link #saveWorldSet} on that same object will then write
     * {@code spawnpoint: null} and erase the configured value from disk for good. Avoid saving a
     * set that was read while its spawn world was unloaded.
     * <p>
     * Unlike {@link #getSpawnLocation}, the reads here still use the writing
     * {@code getOrSetDefault}, so merely loading a set can add missing sub-keys to
     * {@code config.yml}.
     *
     * @param name the set's name, matched exactly against the {@code worldsets} keys
     * @return the set, or empty if {@code worldsets.<name>} does not exist
     */
    public Optional<WorldBackSet> getWorldSet(String name) {
        reloadResource();

        String baseKey = "worldsets." + name;
        if (!getResource().contains(baseKey)) {
            return Optional.empty();
        }

        WorldBackSet worldBackSet = new WorldBackSet(name);

        // Load worlds
        List<String> worldNames = getOrSetDefault(baseKey + ".worlds", new ArrayList<>());
        worldBackSet.getWorldNames().addAll(worldNames);

        // Load spawnpoint if exists
        if (getResource().contains(baseKey + ".spawnpoint")) {
            String spawnWorldName = getOrSetDefault(baseKey + ".spawnpoint.world", "");
            World spawnWorld = Bukkit.getWorld(spawnWorldName);
            if (spawnWorld != null) {
                double x = getOrSetDefault(baseKey + ".spawnpoint.x", 0.0);
                double y = getOrSetDefault(baseKey + ".spawnpoint.y", 64.0);
                double z = getOrSetDefault(baseKey + ".spawnpoint.z", 0.0);
                float yaw = getOrSetDefault(baseKey + ".spawnpoint.yaw", 0.0f);
                float pitch = getOrSetDefault(baseKey + ".spawnpoint.pitch", 0.0f);
                worldBackSet.setSpawnpoint(new Location(spawnWorld, x, y, z, yaw, pitch));
            }
        }

        return Optional.of(worldBackSet);
    }

    /**
     * Writes a WorldSet's worlds and spawnpoint to {@code config.yml}, replacing whatever was
     * stored under that name.
     * <p>
     * This is the dual-write path described in the class documentation: the set is written once
     * into the framework's resource and then again through a raw {@link YamlConfiguration} load
     * and save of the same file, the latter being the pass that explicitly flushes to disk. A
     * new field must be added to <em>both</em> halves. The
     * {@code getOrSetDefault} on the worlds list followed immediately by a {@code set} of the
     * same key is likewise redundant-looking but harmless -- the second call is what carries the
     * real value.
     * <p>
     * A set with no spawnpoint explicitly clears {@code spawnpoint} rather than leaving it
     * alone, so saving a set whose spawnpoint was dropped at load time deletes the configured
     * value -- see {@link #getWorldSet(String)}.
     * <p>
     * I/O failures are logged rather than thrown, so a successful return does not guarantee the
     * file was updated.
     *
     * @param worldBackSet the set to persist; its {@code getName()} selects the config key
     */
    public void saveWorldSet(WorldBackSet worldBackSet) {
        reloadResource();

        String baseKey = "worldsets." + worldBackSet.getName();

        // Save worlds - use getOrSetDefault which will set if not exists
        getOrSetDefault(baseKey + ".worlds", new ArrayList<>(worldBackSet.getWorldNames()));
        // Update with actual values
        getResource().set(baseKey + ".worlds", new ArrayList<>(worldBackSet.getWorldNames()));

        // Save spawnpoint if exists
        if (worldBackSet.hasSpawnpoint()) {
            Location spawnpoint = worldBackSet.getSpawnpoint();
            getResource().set(baseKey + ".spawnpoint.world", spawnpoint.getWorld().getName());
            getResource().set(baseKey + ".spawnpoint.x", spawnpoint.getX());
            getResource().set(baseKey + ".spawnpoint.y", spawnpoint.getY());
            getResource().set(baseKey + ".spawnpoint.z", spawnpoint.getZ());
            getResource().set(baseKey + ".spawnpoint.yaw", spawnpoint.getYaw());
            getResource().set(baseKey + ".spawnpoint.pitch", spawnpoint.getPitch());
        } else {
            // Remove spawnpoint if it doesn't exist
            getResource().set(baseKey + ".spawnpoint", null);
        }

        try {
            java.io.File configFile = new java.io.File(WorldBack.getInstance().getDataFolder(), "config.yml");
            YamlConfiguration yamlConfig = YamlConfiguration.loadConfiguration(configFile);
            
            // Set the worlds list
            yamlConfig.set(baseKey + ".worlds", new ArrayList<>(worldBackSet.getWorldNames()));
            
            // Set spawnpoint if exists
            if (worldBackSet.hasSpawnpoint()) {
                Location spawnpoint = worldBackSet.getSpawnpoint();
                yamlConfig.set(baseKey + ".spawnpoint.world", spawnpoint.getWorld().getName());
                yamlConfig.set(baseKey + ".spawnpoint.x", spawnpoint.getX());
                yamlConfig.set(baseKey + ".spawnpoint.y", spawnpoint.getY());
                yamlConfig.set(baseKey + ".spawnpoint.z", spawnpoint.getZ());
                yamlConfig.set(baseKey + ".spawnpoint.yaw", spawnpoint.getYaw());
                yamlConfig.set(baseKey + ".spawnpoint.pitch", spawnpoint.getPitch());
            } else {
                yamlConfig.set(baseKey + ".spawnpoint", null);
            }
            
            yamlConfig.save(configFile);
        } catch (Throwable e) {
            WorldBack.getInstance().logWarning("Failed to save WorldSet " + worldBackSet.getName(), e);
        }
    }

    /**
     * Reads every configured WorldSet. Used to prime
     * {@link host.plas.worldback.data.WorldSetManager#loadWorldSets()} at startup and as the
     * fallback scan when a world-to-set lookup misses the cache.
     * <p>
     * Each set is parsed through {@link #getWorldSet(String)}, so the whole file is reloaded
     * once per set -- fine at startup, but the reason the manager caches rather than calling
     * this repeatedly. The spawnpoint caveat on {@link #getWorldSet(String)} applies to every
     * set returned here, which matters because this runs during enable, when other worlds may
     * not be loaded yet.
     *
     * @return the configured sets, or an empty list if the {@code worldsets} section is absent
     *         or is not a configuration section
     */
    public List<WorldBackSet> getAllWorldSets() {
        reloadResource();

        List<WorldBackSet> worldBackSets = new ArrayList<>();

        if (!getResource().contains("worldsets")) {
            return worldBackSets;
        }

        // Get all WorldSet names from config
        Object worldsetsObj = getResource().get("worldsets");
        if (worldsetsObj instanceof org.bukkit.configuration.ConfigurationSection) {
            org.bukkit.configuration.ConfigurationSection worldsetsSection = (org.bukkit.configuration.ConfigurationSection) worldsetsObj;
            for (String name : worldsetsSection.getKeys(false)) {
                getWorldSet(name).ifPresent(worldBackSets::add);
            }
        }

        return worldBackSets;
    }
}
