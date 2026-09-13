package host.plas.worldback.database;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import gg.drak.thebase.async.AsyncUtils;
import host.plas.bou.sql.DBOperator;
import host.plas.bou.sql.DatabaseType;
import host.plas.worldback.WorldBack;
import host.plas.worldback.data.PlayerData;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.World.Environment;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Reads and writes player data to SQL (SQLite by default, MySQL optionally).
 * <p>
 * Everything lives in a single {@code Players} table: {@code Uuid}, {@code Name}, and a
 * {@code WorldLocs} JSON blob shaped like
 * <pre>
 * {"locations": [{world,x,y,z,yaw,pitch}, ...],
 *  "lastWorldPerWorldSet": {"&lt;set&gt;": "&lt;world&gt;"}}
 * </pre>
 * An older format stored a bare JSON array; reads stay tolerant of both, and
 * {@link #isOldFormat}/{@link #migrateToNewFormat} upgrade it in place on first pull.
 * <p>
 * <strong>Unloaded worlds are the subtlety to know about.</strong>
 * {@link #deserializeWorldLocs} silently skips any world {@link Bukkit#getWorld} cannot
 * resolve, so a naive save would delete the player's position in every world that happened
 * to be unloaded. To prevent that, the raw pulled JSON is kept on
 * {@link PlayerData#getRawWorldLocs()} and its unrepresented entries are carried back into
 * every save by {@link #serializeWorldLocs}.
 * <p>
 * WorldSet <em>definitions</em> are deliberately not stored here -- they live in config.yml,
 * managed by {@link host.plas.worldback.config.MainConfig}.
 */
public class MainOperator extends DBOperator {
    /**
     * Opens the operator against the configured connector set.
     * <p>
     * Requires {@link WorldBack#getDatabaseConfig()} to already be set, which is why the
     * plugin wires the database config before constructing this.
     */
    public MainOperator() {
        super(WorldBack.getDatabaseConfig().getConnectorSet(), WorldBack.getInstance());
    }

    /** Creates the {@code Players} table if it does not already exist. */
    @Override
    public void ensureTables() {
        String s1 = Statements.getStatement(Statements.StatementType.CREATE_TABLES, getConnectorSet());

        execute(s1, stmt -> {});
    }

    /**
     * Creates the database if it does not already exist. A no-op under SQLite, whose
     * {@code CREATE_DATABASE} statement is deliberately empty -- the file itself is the database.
     */
    @Override
    public void ensureDatabase() {
        String s1 = Statements.getStatement(Statements.StatementType.CREATE_DATABASE, getConnectorSet());

        execute(s1, stmt -> {});
    }

    /**
     * Writes a player's data asynchronously.
     *
     * @param playerData the data to persist
     */
    public void putPlayer(PlayerData playerData) {
        putPlayer(playerData, true);
    }

    /**
     * Writes a player's data.
     *
     * @param playerData the data to persist
     * @param async      {@code false} to block until the write completes -- necessary on
     *                   shutdown, where the server would otherwise exit mid-write
     */
    public void putPlayer(PlayerData playerData, boolean async) {
        if (async) {
            putPlayerThreaded(playerData);
        } else {
            putPlayerThreaded(playerData).join();
        }
    }

    /**
     * Performs the actual upsert of a player's row.
     * <p>
     * The parameter binding differs by backend and must be kept in step with
     * {@link Statements}: MySQL's {@code ON DUPLICATE KEY UPDATE} form binds five parameters
     * (three to insert, two to update), while SQLite's {@code INSERT OR REPLACE} binds three.
     * Adding a column means updating both the statements and this binding.
     *
     * @param playerData the data to persist
     * @return a future completing when the write has been issued
     */
    public CompletableFuture<Void> putPlayerThreaded(PlayerData playerData) {
        return AsyncUtils.executeAsync(() -> {
            ensureUsable();

            String s1 = Statements.getStatement(Statements.StatementType.PUSH_PLAYER_MAIN, getConnectorSet());

            execute(s1, stmt -> {
                try {
                    stmt.setString(1, playerData.getIdentifier());
                    stmt.setString(2, playerData.getName());
                    stmt.setString(3, serializeWorldLocs(playerData));

                    if (getType() == DatabaseType.MYSQL) {
                        stmt.setString(4, playerData.getName());
                        stmt.setString(5, serializeWorldLocs(playerData));
                    }
                } catch (Throwable e) {
                    WorldBack.getInstance().logWarning("Failed to set values for statement: " + s1, e);
                }
            });
        });
    }

    /**
     * Writes a pre-built {@code WorldLocs} JSON string straight to a player's row, without
     * round-tripping it through {@link PlayerData}.
     * <p>
     * Used by the format migration: re-serializing from a {@link PlayerData} would drop every
     * world that was not loaded at the time, permanently deleting those positions. Writing the
     * migrated JSON verbatim preserves them.
     *
     * @param uuid          the player's UUID in string form
     * @param name          the player's username
     * @param worldLocsJson the JSON to store as-is
     * @return a future completing when the write has been issued
     */
    public CompletableFuture<Void> putRawWorldLocs(String uuid, String name, String worldLocsJson) {
        return AsyncUtils.executeAsync(() -> {
            ensureUsable();

            String s1 = Statements.getStatement(Statements.StatementType.PUSH_PLAYER_MAIN, getConnectorSet());

            execute(s1, stmt -> {
                try {
                    stmt.setString(1, uuid);
                    stmt.setString(2, name);
                    stmt.setString(3, worldLocsJson);

                    if (getType() == DatabaseType.MYSQL) {
                        stmt.setString(4, name);
                        stmt.setString(5, worldLocsJson);
                    }
                } catch (Throwable e) {
                    WorldBack.getInstance().logWarning("Failed to set values for statement: " + s1, e);
                }
            });
        });
    }

    /**
     * Renders a player's data to the {@code WorldLocs} JSON stored in their row.
     * <p>
     * Emits the live locations, then appends any entry from the raw pulled JSON whose world is
     * absent from {@link PlayerData#getWorldPlaces()} -- see {@link #carriedOverLocations}.
     * Without that merge, saving while a world is unloaded would erase the player's position
     * in it.
     *
     * @param playerData the data to serialize
     * @return the JSON to store
     */
    public static String serializeWorldLocs(PlayerData playerData) {
        ConcurrentSkipListMap<String, Location> locs = playerData.getWorldPlaces();

        JsonObject root = new JsonObject();

        // Serialize world locations
        JsonArray locationsArray = new JsonArray();
        locs.forEach((worldName, location) -> {
            JsonObject obj = new JsonObject();
            obj.addProperty("world", worldName);
            obj.addProperty("x", location.getX());
            obj.addProperty("y", location.getY());
            obj.addProperty("z", location.getZ());
            obj.addProperty("yaw", location.getYaw());
            obj.addProperty("pitch", location.getPitch());

            locationsArray.add(obj);
        });

        // Carry over locations for worlds that were not loaded when this data was
        // pulled -- those are absent from worldPlaces, and dropping them here would
        // permanently delete the player's position in any unloaded world.
        for (JsonObject carried : carriedOverLocations(playerData)) {
            locationsArray.add(carried);
        }

        root.add("locations", locationsArray);

        // Serialize last world per WorldSet
        JsonObject lastWorldsObj = new JsonObject();
        playerData.getLastWorldPerWorldSet().forEach(lastWorldsObj::addProperty);
        if (!lastWorldsObj.isEmpty()) {
            root.add("lastWorldPerWorldSet", lastWorldsObj);
        }

        return root.toString();
    }

    /**
     * Returns the location entries from the player's last-pulled raw JSON whose worlds
     * are not present in {@link PlayerData#getWorldPlaces()}. Those worlds were not loaded
     * at pull time, so they were skipped by {@link #deserializeWorldLocs(String)}; they must
     * be written back untouched instead of being silently dropped.
     */
    private static java.util.List<JsonObject> carriedOverLocations(PlayerData playerData) {
        java.util.List<JsonObject> carried = new java.util.ArrayList<>();

        String raw = playerData.getRawWorldLocs();
        if (raw == null || raw.isEmpty()) return carried;

        try {
            JsonElement rootElement = new Gson().fromJson(raw, JsonElement.class);

            JsonArray dataArray;
            if (rootElement.isJsonArray()) {
                dataArray = rootElement.getAsJsonArray();
            } else if (rootElement.isJsonObject() && rootElement.getAsJsonObject().has("locations")) {
                dataArray = rootElement.getAsJsonObject().getAsJsonArray("locations");
            } else {
                return carried;
            }

            for (JsonElement element : dataArray) {
                try {
                    JsonObject obj = element.getAsJsonObject();
                    String worldName = obj.get("world").getAsString();

                    // Only carry over worlds we did not deserialize -- a world that is
                    // loaded is already represented by the live location.
                    if (playerData.getWorldPlaces().containsKey(worldName)) continue;

                    carried.add(obj);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }

        return carried;
    }

    /**
     * Detects the legacy storage format, which was a bare JSON array of locations rather than
     * an object with a {@code locations} key.
     *
     * @param data the stored JSON
     * @return {@code true} if the data needs migrating; {@code false} for current-format data
     *         and for anything unparseable
     */
    public static boolean isOldFormat(String data) {
        try {
            JsonElement rootElement = new Gson().fromJson(data, JsonElement.class);
            return rootElement.isJsonArray();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Upgrades legacy {@code WorldLocs} JSON to the current shape, purely at the JSON level.
     * <p>
     * Deliberately does not parse into {@link Location} objects: doing so would discard every
     * world that is not currently loaded. A bare array becomes {@code {"locations": [...]}};
     * an object that already has {@code locations} is returned untouched; the removed
     * {@code currentWorldSet} and {@code lastEnvironment} keys are dropped.
     *
     * @param oldData the stored JSON
     * @return the migrated JSON, or {@code oldData} unchanged if migration is not possible
     */
    public static String migrateToNewFormat(String oldData) {
        try {
            JsonElement rootElement = new Gson().fromJson(oldData, JsonElement.class);
            
            JsonObject newRoot = new JsonObject();
            
            // Handle old format (just array)
            if (rootElement.isJsonArray()) {
                newRoot.add("locations", rootElement.getAsJsonArray());
                return newRoot.toString();
            }
            
            // Handle new format but missing locations wrapper
            if (rootElement.isJsonObject()) {
                JsonObject oldRoot = rootElement.getAsJsonObject();
                
                // If it already has locations, it's already new format
                if (oldRoot.has("locations")) {
                    return oldData; // Already new format
                }
                
                // If it has old currentWorldSet/lastEnvironment, migrate those
                // Copy all existing properties
                for (String key : oldRoot.keySet()) {
                    if (!key.equals("currentWorldSet") && !key.equals("lastEnvironment")) {
                        newRoot.add(key, oldRoot.get(key));
                    }
                }
                
                // If no locations array exists, try to create one from the root
                // This handles edge cases where data might be malformed
                return newRoot.toString();
            }
        } catch (Throwable e) {
            WorldBack.getInstance().logWarning("Failed to migrate old format data", e);
        }
        
        return oldData; // Return original if migration fails
    }

    /**
     * Parses the {@code locations} out of stored JSON, accepting both the current object form
     * and the legacy bare-array form.
     * <p>
     * <strong>Worlds that are not loaded are skipped</strong> -- a {@link Location} cannot be
     * built without a {@link World}. Callers that intend to write the result back must first
     * arrange to carry those entries over (see {@link #carriedOverLocations}), or the skipped
     * worlds are deleted. Malformed entries are skipped individually rather than failing the
     * whole parse.
     *
     * @param data the stored JSON
     * @return world name to location; empty if the data is unparseable or has no locations
     */
    public static ConcurrentSkipListMap<String, Location> deserializeWorldLocs(String data) {
        ConcurrentSkipListMap<String, Location> locs = new ConcurrentSkipListMap<>();

        try {
            JsonElement rootElement = new Gson().fromJson(data, JsonElement.class);
            
            // Check if it's the old format (JsonArray) or new format (JsonObject)
            JsonArray dataArray;
            boolean isOldFormat = rootElement.isJsonArray();
            
            if (isOldFormat) {
                // Old format - just an array of locations
                dataArray = rootElement.getAsJsonArray();
            } else if (rootElement.isJsonObject()) {
                // New format - object with locations array
                JsonObject root = rootElement.getAsJsonObject();
                if (root.has("locations")) {
                    dataArray = root.getAsJsonArray("locations");
                } else {
                    // No locations array found - return empty
                    return locs;
                }
            } else {
                return locs;
            }

            for (JsonElement element : dataArray) {
                try {
                    JsonObject obj = element.getAsJsonObject();
                    String worldName = obj.get("world").getAsString();
                    World world = Bukkit.getWorld(worldName);
                    if (world == null) continue;

                    double x = obj.get("x").getAsDouble();
                    double y = obj.get("y").getAsDouble();
                    double z = obj.get("z").getAsDouble();
                    float yaw = obj.get("yaw").getAsFloat();
                    float pitch = obj.get("pitch").getAsFloat();

                    Location location = new Location(world, x, y, z, yaw, pitch);
                    locs.put(worldName, location);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
            return locs;
        }

        return locs;
    }

    /**
     * Populates the non-location parts of a player's data -- currently the
     * {@code lastWorldPerWorldSet} pointers -- from stored JSON.
     * <p>
     * Also handles two removed legacy keys. A {@code currentWorldSet} paired with
     * {@code lastEnvironment} is resolved to a concrete world by finding the member of that
     * WorldSet with a matching environment; without an environment, the first member world the
     * player has a saved location for is used instead. Legacy array-format data carries no
     * WorldSet information at all, so it is left empty and rebuilt as the player moves around.
     * <p>
     * Requires {@link #deserializeWorldLocs} to have run first, since the fallback consults
     * the player's already-loaded locations.
     *
     * @param playerData the data to populate, modified in place
     * @param data       the stored JSON
     */
    public static void deserializePlayerData(PlayerData playerData, String data) {
        try {
            JsonElement rootElement = new Gson().fromJson(data, JsonElement.class);
            
            // Handle old format (just array) - migrate it
            if (rootElement.isJsonArray()) {
                // Old format detected - try to migrate legacy data
                // For old format, we can't determine WorldSet info, so we'll leave it empty
                // The data will be migrated to new format on next save
                return;
            }
            
            if (rootElement.isJsonObject()) {
                JsonObject root = rootElement.getAsJsonObject();
                
                // Deserialize last world per WorldSet
                if (root.has("lastWorldPerWorldSet") && root.get("lastWorldPerWorldSet").isJsonObject()) {
                    JsonObject lastWorldsObj = root.getAsJsonObject("lastWorldPerWorldSet");
                    for (String worldSetName : lastWorldsObj.keySet()) {
                        if (!lastWorldsObj.get(worldSetName).isJsonNull()) {
                            String worldName = lastWorldsObj.get(worldSetName).getAsString();
                            playerData.getLastWorldPerWorldSet().put(worldSetName, worldName);
                        }
                    }
                }
                
                // Legacy support: migrate old currentWorldSet/lastEnvironment to new format
                if (root.has("currentWorldSet") && !root.get("currentWorldSet").isJsonNull()) {
                    String worldSetName = root.get("currentWorldSet").getAsString();
                    // Try to find a world in that WorldSet based on lastEnvironment
                    if (root.has("lastEnvironment") && !root.get("lastEnvironment").isJsonNull()) {
                        try {
                            Environment env = Environment.valueOf(root.get("lastEnvironment").getAsString());
                            // Find a world in the WorldSet with that environment
                            host.plas.worldback.data.WorldSetManager.getWorldSet(worldSetName).ifPresent(worldSet -> {
                                for (String worldName : worldSet.getWorldNames()) {
                                    World world = Bukkit.getWorld(worldName);
                                    if (world != null && world.getEnvironment() == env) {
                                        playerData.getLastWorldPerWorldSet().put(worldSetName, worldName);
                                        break;
                                    }
                                }
                            });
                        } catch (Throwable ignored) {
                        }
                    } else {
                        // If we have currentWorldSet but no lastEnvironment, try to find any world
                        // that the player has a location for in that WorldSet
                        host.plas.worldback.data.WorldSetManager.getWorldSet(worldSetName).ifPresent(worldSet -> {
                            // Find the first world in the WorldSet that the player has a location for
                            for (String worldName : worldSet.getWorldNames()) {
                                if (playerData.getWorldLoc(worldName) != null) {
                                    playerData.getLastWorldPerWorldSet().put(worldSetName, worldName);
                                    break;
                                }
                            }
                        });
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Loads a player's data from the database, migrating legacy formats on the way through.
     * <p>
     * When the stored JSON is in the old format it is migrated and written straight back via
     * {@link #putRawWorldLocs}, so the upgrade is a one-time cost per player. The raw JSON is
     * also retained on the returned data so that later saves preserve worlds that were not
     * loaded at this moment.
     *
     * @param uuid the player's UUID in string form
     * @return a future yielding the data, or empty if the player has no row yet
     */
    public CompletableFuture<Optional<PlayerData>> pullPlayerThreaded(String uuid) {
        return CompletableFuture.supplyAsync(() -> {
            ensureUsable();

            String s1 = Statements.getStatement(Statements.StatementType.PULL_PLAYER_MAIN, getConnectorSet());

            AtomicReference<Optional<PlayerData>> ref = new AtomicReference<>(Optional.empty());
            AtomicReference<Boolean> needsMigrationRef = new AtomicReference<>(false);

            executeQuery(s1, stmt -> {
                try {
                    stmt.setString(1, uuid);
                } catch (Throwable e) {
                    WorldBack.getInstance().logWarning("Failed to set values for statement: " + s1, e);
                }
            }, rs -> {
                try {
                    if (rs.next()) {
                        String name = rs.getString("Name");
                        String worldLocsData = rs.getString("WorldLocs");

                        // Check if data is in old format and migrate if needed
                        boolean needsMigration = isOldFormat(worldLocsData);
                        needsMigrationRef.set(needsMigration);

                        if (needsMigration) {
                            WorldBack.getInstance().logInfo("Migrating old format data for player: " + uuid);
                            // Migrate the data format
                            worldLocsData = migrateToNewFormat(worldLocsData);
                        }

                        ConcurrentSkipListMap<String, Location> worldLocs = deserializeWorldLocs(worldLocsData);

                        PlayerData playerData = new PlayerData(uuid, name);
                        playerData.getWorldPlaces().putAll(worldLocs);
                        // Initialize lastWorldPerWorldSet if null (shouldn't happen, but safety check)
                        if (playerData.getLastWorldPerWorldSet() == null) {
                            playerData.setLastWorldPerWorldSet(new java.util.concurrent.ConcurrentSkipListMap<>());
                        }
                        deserializePlayerData(playerData, worldLocsData);

                        // Remember the raw JSON so saves can preserve locations for worlds that
                        // are not currently loaded -- deserializeWorldLocs drops those, and
                        // writing the deserialized map back would delete them permanently.
                        playerData.setRawWorldLocs(worldLocsData);

                        // If we migrated the data, write the migrated JSON back verbatim.
                        // Re-serializing from playerData here would prune unloaded worlds.
                        if (needsMigrationRef.get()) {
                            putRawWorldLocs(uuid, name, worldLocsData);
                        }

                        ref.set(Optional.of(playerData));
                    }
                } catch (Throwable e) {
                    WorldBack.getInstance().logWarning("Failed to get values from result set for statement: " + s1, e);
                }
            });

            return ref.get();
        });
    }
}
