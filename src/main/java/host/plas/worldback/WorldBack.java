package host.plas.worldback;

import host.plas.bou.BetterPlugin;
import host.plas.worldback.commands.WorldBackCMD;
import host.plas.worldback.commands.WorldSetCMD;
import host.plas.worldback.config.DatabaseConfig;
import host.plas.worldback.config.MainConfig;
import host.plas.worldback.data.PlayerManager;
import host.plas.worldback.data.WorldSetManager;
import host.plas.worldback.database.MainOperator;
import host.plas.worldback.events.MainListener;
import host.plas.worldback.tickers.SaveTicker;
import lombok.Getter;
import lombok.Setter;

/**
 * Plugin entry point and service locator for WorldBack, which remembers each player's last
 * location per world so that changing worlds returns them where they left off instead of to spawn.
 * <p>
 * Every subsystem is held in a {@code static} field with a Lombok-generated accessor, so
 * collaborators reach them as {@code WorldBack.getMainConfig()}, {@code WorldBack.getDatabase()}
 * and so on rather than by being passed references. The trade-off is that the fields are only
 * populated once {@link #onBaseEnabled()} has run — nothing may call these accessors from a static
 * initializer or from a constructor invoked earlier in that method than the field it depends on.
 * <p>
 * Being a BOU {@link BetterPlugin}, this class overrides {@link #onBaseEnabled()} and
 * {@link #onBaseDisable()}; {@code onEnable}/{@code onDisable} are owned by the framework and must
 * not be overridden, or BOU's own initialization is skipped.
 * <p>
 * The plugin supports Folia, so scheduling and teleportation throughout go through BOU's
 * {@code TaskManager}, never {@code Bukkit.getScheduler()} or {@code player.teleport()}.
 */
@Getter @Setter
public final class WorldBack extends BetterPlugin {
    /**
     * The running plugin instance, needed anywhere a {@code Plugin} handle is required (listener
     * registration, scheduling, logging). Set first in {@link #onBaseEnabled()} because every
     * subsequent subsystem constructed there depends on it already being available.
     *
     * @param instance the plugin instance to set
     * @return the running plugin instance
     */
    @Getter @Setter
    private static WorldBack instance;
    /**
     * General plugin configuration, and also the store for WorldSet definitions — those live in
     * {@code config.yml} rather than the database, unlike player data.
     *
     * @param mainConfig the main config to set
     * @return the main config
     */
    @Getter @Setter
    private static MainConfig mainConfig;
    /**
     * Database connection settings. Must exist before {@link #database} is constructed, since the
     * operator reads its connector details from here.
     *
     * @param databaseConfig the database config to set
     * @return the database config
     */
    @Getter @Setter
    private static DatabaseConfig databaseConfig;

    /**
     * Player-data persistence layer (BOU {@code DBOperator}; SQLite by default). Depends on
     * {@link #databaseConfig} being set already.
     *
     * @param database the database operator to set
     * @return the database operator
     */
    @Getter @Setter
    private static MainOperator database;

    /**
     * The plugin's event listener. Constructing it registers it — see
     * {@code AbstractConglomerate} — so this field mostly exists to keep the instance reachable
     * and alive rather than to be read.
     *
     * @param mainListener the main listener to set
     * @return the main listener
     */
    @Getter @Setter
    private static MainListener mainListener;

    /**
     * The 10-second autosave task. Like the listener, it self-starts on construction via BOU's
     * {@code TaskManager}; the field retains the handle so it can be inspected or cancelled.
     *
     * @param saveTicker the save ticker to set
     * @return the save ticker
     */
    @Getter @Setter
    private static SaveTicker saveTicker;

    /**
     * Required no-arg constructor invoked by the server's plugin loader. Deliberately does no
     * setup: the instance is not yet usable as a {@code Plugin} at construction time, so all
     * wiring happens in {@link #onBaseEnabled()}.
     */
    public WorldBack() {
        super();
    }

    /**
     * Wires up every subsystem. BOU calls this in place of {@code onEnable()}.
     * <p>
     * <b>The order of these statements is a dependency order, not a stylistic one</b>, and
     * reordering them breaks startup:
     * <ol>
     *   <li>{@link #instance} first — everything below needs a {@code Plugin} handle.</li>
     *   <li>{@link MainConfig}, then {@link DatabaseConfig} — configuration before consumers.</li>
     *   <li>{@link MainOperator}, which reads the database config just created.</li>
     *   <li>{@link MainListener}, which self-registers on construction and may immediately begin
     *       receiving events, so the database must already be able to serve it.</li>
     *   <li>{@link SaveTicker}, which self-schedules on construction and starts touching player
     *       data at once — hence after the database.</li>
     *   <li>The commands, which register themselves from their own constructors.</li>
     *   <li>{@code WorldSetManager.loadWorldSets()} last, reading the WorldSet definitions out of
     *       {@link MainConfig}.</li>
     * </ol>
     * Several of these steps are side-effecting constructors whose return value is discarded: the
     * commands register on construction, as do the listener and the ticker. Deleting a line that
     * "does nothing with its result" disables that feature.
     */
    @Override
    public void onBaseEnabled() {
        // Plugin startup logic
        setInstance(this); // Set the instance of the plugin. // For use in other classes.

        setMainConfig(new MainConfig()); // Instantiate the main config and set it.
        setDatabaseConfig(new DatabaseConfig()); // Instantiate the database config and set it.

        setDatabase(new MainOperator()); // Instantiate the database operator and set it. // Uses the database config.

        setMainListener(new MainListener()); // Instantiate the main listener and set it.

        setSaveTicker(new SaveTicker());

        new WorldBackCMD();
        new WorldSetCMD();

        // Load WorldSets from config
        WorldSetManager.loadWorldSets();
    }

    /**
     * Flushes all in-memory player data to storage on shutdown. BOU calls this in place of
     * {@code onDisable()}.
     * <p>
     * The save is deliberately <b>synchronous</b> (the {@code false} argument to
     * {@code saveAndUnload}): during shutdown the scheduler is being torn down, so an async save
     * queued here may never run and the last interval of movement — everything since the previous
     * {@link SaveTicker} tick — would be lost. Blocking the shutdown thread is the correct
     * trade-off.
     */
    @Override
    public void onBaseDisable() {
        // Plugin shutdown logic
        PlayerManager.getLoadedPlayers().forEach(playerData -> {
            // Save and unload all loaded player data.
            // Saves it in sync (hence the false) so it doesn't lose data.
            playerData.saveAndUnload(false);
        });
    }
}
