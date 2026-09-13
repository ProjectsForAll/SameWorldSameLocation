package host.plas.worldback.data;

import host.plas.bou.world.WorldSet;
import host.plas.worldback.WorldBack;
import lombok.Getter;
import lombok.Setter;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.ConcurrentSkipListSet;

/**
 * A named group of worlds -- typically an overworld/nether/end trio -- that share a respawn
 * point and a "last world visited" pointer.
 * <p>
 * WorldSets live in {@code config.yml}, not the database; see
 * {@link host.plas.worldback.config.MainConfig#getWorldSet} and
 * {@link host.plas.worldback.config.MainConfig#saveWorldSet}. Only the per-player pointer
 * naming which world of the set a player was last in is stored in SQL, on
 * {@link PlayerData}'s {@code lastWorldPerWorldSet} map.
 * <p>
 * <strong>Naming.</strong> This class was renamed from {@code WorldSet} to {@code WorldBackSet}
 * purely to avoid clashing with the BukkitOfUtils {@link WorldSet} it extends. The manager that
 * handles these was <em>not</em> renamed and is still called
 * {@link WorldSetManager}. {@link #getName()} exists as part of that shim.
 * <p>
 * Inherits {@code Identifiable} through {@link WorldSet}, whose {@code compareTo} orders by
 * identifier -- that ordering is what makes it safe to hold these in
 * {@link WorldSetManager}'s {@code ConcurrentSkipListSet}. Note that comparison is
 * case-sensitive, while the name lookups in {@link WorldSetManager} are not, so two sets
 * differing only in case would coexist in the set yet resolve to whichever was found first.
 */
@Getter @Setter
public class WorldBackSet extends WorldSet {
    /**
     * Where members of this set respawn, or {@code null} when no spawnpoint has been set.
     * <p>
     * Nullability is meaningful rather than incidental: with no spawnpoint,
     * {@code MainListener}'s respawn handler falls back to the first {@code NORMAL}-environment
     * world in the set. Be aware that a set read back from config drops its spawnpoint silently
     * if the spawn's world is not loaded, and saving that object then erases the spawnpoint
     * from {@code config.yml} -- see {@link host.plas.worldback.config.MainConfig#getWorldSet}.
     */
    @Nullable
    private Location spawnpoint; // nullable

    /**
     * Creates an empty set with no worlds and no spawnpoint. Populating it from config, or
     * persisting it, is {@link host.plas.worldback.config.MainConfig}'s job; creating one for
     * general use should go through {@link WorldSetManager#createWorldSet(String)} so it is
     * registered and written out.
     *
     * @param name the set's identifier, used as its {@code config.yml} key under
     *             {@code worldsets}
     */
    public WorldBackSet(String name) {
        super(name);
        this.spawnpoint = null;
    }

    /**
     * Tests membership by world name. Matching is exact and case-sensitive, mirroring how world
     * names are stored, so this will not find {@code "World"} given {@code "world"}.
     *
     * @param worldName the world name to test
     * @return whether this set lists that world
     */
    public boolean containsWorld(String worldName) {
        return getWorldNames().contains(worldName);
    }

    /**
     * Tests membership by loaded world, tolerating {@code null} so callers can pass the result
     * of {@code Bukkit.getWorld} straight through.
     *
     * @param world the world to test; may be {@code null}
     * @return whether this set lists that world; {@code false} for {@code null}
     */
    public boolean containsWorld(World world) {
        if (world == null) return false;
        return containsWorld(world.getName());
    }

    /**
     * @return whether a respawn point has been configured for this set; when {@code false},
     *         respawn falls back to the set's first {@code NORMAL}-environment world
     */
    public boolean hasSpawnpoint() {
        return spawnpoint != null;
    }

    /**
     * The spawnpoint to actually use for this set: the manually configured one when there is
     * one, otherwise the spawn of the first {@code NORMAL}-environment (overworld) member
     * world.
     * <p>
     * <strong>The derived value is never stored.</strong> It is recomputed on every call and
     * deliberately does not touch {@link #spawnpoint}, so {@link #hasSpawnpoint()} keeps
     * meaning "set manually" and {@code saveWorldSet} keeps writing only what an admin chose.
     * Caching it would freeze the overworld's spawn into {@code config.yml} on first use, so
     * that later changes (a {@code /setworldspawn}, or adding a different overworld to the set)
     * would be ignored -- the same trap
     * {@link host.plas.worldback.config.MainConfig#getSpawnLocation} documents.
     * <p>
     * "First" resolves alphabetically, not in the order worlds were added, because
     * {@link #getWorldNames()} is a sorted set. Member worlds that are not currently loaded are
     * skipped.
     *
     * @return the manual spawnpoint, else the first loaded overworld's spawn, else {@code null}
     *         when the set has no loaded {@code NORMAL} world at all
     */
    @Nullable
    public Location getEffectiveSpawnpoint() {
        // A manually configured spawnpoint always wins.
        if (hasSpawnpoint()) return spawnpoint;

        for (String worldName : getWorldNames()) {
            World world = Bukkit.getWorld(worldName);
            if (world != null && world.getEnvironment() == World.Environment.NORMAL) {
                return WorldBack.getMainConfig().getSpawnLocation(world);
            }
        }

        return null;
    }

    /**
     * The set's name. Not a plain field accessor -- it delegates to the inherited
     * {@link WorldSet#getIdentifier()}, so that code written against the original
     * {@code WorldSet} naming keeps reading naturally after the rename. There is no
     * corresponding {@code setName}; use {@code setIdentifier} or
     * {@link WorldSet#withIdentifier(String)}.
     *
     * @return the identifier, which doubles as the {@code config.yml} key
     */
    public String getName() {
        return super.getIdentifier();
    }

    /**
     * Adds a world to this set, reporting whether anything actually changed. The inherited
     * {@link WorldSet#add} silently tolerates duplicates; this wrapper exists so commands can
     * tell the user "already in that set" instead.
     * <p>
     * Only mutates memory -- persist with {@link WorldSetManager#saveWorldSet(WorldBackSet)}.
     *
     * @param worldName the world name to add
     * @return {@code true} if added, {@code false} if it was already present
     */
    public boolean addWorld(String worldName) {
        if (containsWorld(worldName)) return false;

        super.add(worldName);
        return true;
    }

    /**
     * Removes a world from this set, reporting whether anything actually changed. As with
     * {@link #addWorld}, the boolean exists to give commands accurate feedback.
     * <p>
     * Only mutates memory -- persist with {@link WorldSetManager#saveWorldSet(WorldBackSet)}.
     *
     * @param worldName the world name to remove
     * @return {@code true} if removed, {@code false} if it was not in the set
     */
    public boolean removeWorld(String worldName) {
        if (! containsWorld(worldName)) return false;

        super.remove(worldName);
        return true;
    }
}