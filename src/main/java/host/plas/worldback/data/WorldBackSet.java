package host.plas.worldback.data;

import host.plas.bou.world.WorldSet;
import lombok.Getter;
import lombok.Setter;
import org.bukkit.Location;
import org.bukkit.World;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.ConcurrentSkipListSet;

@Getter @Setter
public class WorldBackSet extends WorldSet {
    @Nullable
    private Location spawnpoint; // nullable

    public WorldBackSet(String name) {
        super(name);
        this.spawnpoint = null;
    }

    public boolean containsWorld(String worldName) {
        return getWorldNames().contains(worldName);
    }

    public boolean containsWorld(World world) {
        if (world == null) return false;
        return containsWorld(world.getName());
    }

    public boolean hasSpawnpoint() {
        return spawnpoint != null;
    }

    public String getName() {
        return super.getIdentifier();
    }

    public boolean addWorld(String worldName) {
        if (containsWorld(worldName)) return false;

        super.add(worldName);
        return true;
    }

    public boolean removeWorld(String worldName) {
        if (! containsWorld(worldName)) return false;

        super.remove(worldName);
        return true;
    }
}