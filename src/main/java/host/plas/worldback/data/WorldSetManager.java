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

public class WorldSetManager {
    @Getter @Setter
    private static ConcurrentSkipListSet<WorldBackSet> loadedWorldBackSets = new ConcurrentSkipListSet<>();

    public static WorldBackSet createWorldSet(String name) {
        WorldBackSet worldBackSet = new WorldBackSet(name);
        getLoadedWorldBackSets().add(worldBackSet);
        WorldBack.getMainConfig().saveWorldSet(worldBackSet);
        return worldBackSet;
    }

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

    public static Optional<WorldBackSet> getWorldSetByWorld(String worldName) {
        return getWorldSetByWorld(Bukkit.getWorld(worldName));
    }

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

    public static void saveWorldSet(WorldBackSet worldBackSet) {
        WorldBack.getMainConfig().saveWorldSet(worldBackSet);
    }

    public static void loadWorldSets() {
        List<WorldBackSet> worldBackSets = WorldBack.getMainConfig().getAllWorldSets();
        getLoadedWorldBackSets().clear();
        getLoadedWorldBackSets().addAll(worldBackSets);
    }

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

    public static ConcurrentSkipListSet<String> getAllWorldSetNames() {
        ConcurrentSkipListSet<String> names = new ConcurrentSkipListSet<>();
        for (WorldBackSet ws : getLoadedWorldBackSets()) {
            names.add(ws.getName());
        }
        return names;
    }

    public static String[] getAllWorldSetNamesAsArray() {
        ConcurrentSkipListSet<String> namesSet = getAllWorldSetNames();
        return namesSet.toArray(new String[0]);
    }
}