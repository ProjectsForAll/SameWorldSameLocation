package host.plas.worldback.config;

import gg.drak.thebase.storage.resources.flat.simple.SimpleConfiguration;
import host.plas.bou.sql.ConnectorSet;
import host.plas.bou.sql.DatabaseType;
import host.plas.worldback.WorldBack;

/**
 * Backing store settings for player data ({@code database-config.yml}).
 * <p>
 * Only player data goes to SQL. WorldSets are kept in {@code config.yml} by
 * {@link MainConfig} and never touch this connection.
 * <p>
 * <strong>Every getter here reloads the file and may write to it.</strong> Each one calls
 * {@code reloadResource()} and then {@code getOrSetDefault}, which materialises the key with its
 * default when absent. That is intentional -- it is how the file is generated with a complete,
 * commented set of options on first run (see {@link #init()}) -- but it makes these getters
 * expensive and non-idempotent, not cheap field reads. Read them once at startup rather than
 * per-operation; {@link #getConnectorSet()} in particular reloads the file eight times.
 * <p>
 * {@code WorldBack.onBaseEnabled} constructs this before {@code MainOperator}, which needs the
 * connection details it supplies.
 */
public class DatabaseConfig extends SimpleConfiguration {
    /**
     * Binds this config to {@code database-config.yml} in the plugin's data folder.
     * <p>
     * The trailing {@code false} tells the framework not to copy a packaged resource as the
     * starting file; the defaults are instead written key-by-key by {@link #init()}, which the
     * framework invokes as part of construction.
     */
    public DatabaseConfig() {
        super("database-config.yml", WorldBack.getInstance(), false);
    }

    /**
     * Materialises every setting so a fresh {@code database-config.yml} lists all of them
     * rather than appearing empty.
     * <p>
     * The calls look like discarded reads but are not: each getter writes its default when the
     * key is missing. Adding a new setting means adding its getter here too, or admins will
     * never see the option in the generated file.
     */
    @Override
    public void init() {
        getDatabaseHost();
        getDatabasePort();
        getDatabaseUsername();
        getDatabasePassword();
        getDatabaseDatabase();
        getDatabaseTablePrefix();
        getDatabaseType();
        getSqliteFileName();
    }

    /**
     * MySQL server hostname. Ignored when {@link #getDatabaseType()} is
     * {@link DatabaseType#SQLITE}.
     *
     * @return the configured host, defaulting to {@code localhost}
     */
    public String getDatabaseHost() {
        reloadResource();

        return getOrSetDefault("database.host", "localhost");
    }

    /**
     * MySQL server port. Ignored under SQLite.
     *
     * @return the configured port, defaulting to MySQL's standard {@code 3306}
     */
    public int getDatabasePort() {
        reloadResource();

        return getOrSetDefault("database.port", 3306);
    }

    /**
     * MySQL login username. Ignored under SQLite.
     *
     * @return the configured username, defaulting to {@code root}
     */
    public String getDatabaseUsername() {
        reloadResource();

        return getOrSetDefault("database.username", "root");
    }

    /**
     * MySQL login password, stored in plaintext in {@code database-config.yml}. Ignored under
     * SQLite. The placeholder default is written into the generated file, so a MySQL setup that
     * is never configured will fail to connect rather than fall back to anything.
     *
     * @return the configured password, defaulting to {@code password}
     */
    public String getDatabasePassword() {
        reloadResource();

        return getOrSetDefault("database.password", "password");
    }

    /**
     * The MySQL schema (database) name to use. Ignored under SQLite, where
     * {@link #getSqliteFileName()} takes its place.
     *
     * @return the configured schema name, defaulting to {@code worldback}
     */
    public String getDatabaseDatabase() {
        reloadResource();

        return getOrSetDefault("database.database", "worldback");
    }

    /**
     * Prefix applied to this plugin's table names, so several plugins can share one schema
     * without colliding.
     * <p>
     * Changing it after first run does not rename anything -- the plugin simply creates a new,
     * empty {@code Players} table under the new prefix and existing player data appears lost.
     *
     * @return the configured prefix, defaulting to {@code worldback_}
     */
    public String getDatabaseTablePrefix() {
        reloadResource();

        return getOrSetDefault("database.table-prefix", "worldback_");
    }

    /**
     * Which backend to use. This selection reaches well beyond connection setup: {@code
     * MainOperator} picks its SQL from the matching enum in {@code Statements} and binds a
     * different number of upsert parameters per type, so the two backends are not fully
     * interchangeable at runtime.
     * <p>
     * The stored value is upper-cased before parsing, so {@code sqlite} and {@code SQLite} are
     * both accepted. Switching type does not migrate existing data between backends.
     *
     * @return the configured backend, defaulting to {@link DatabaseType#SQLITE}
     * @throws IllegalArgumentException if {@code database.type} names something that is not a
     *                                  {@link DatabaseType} constant -- a typo here fails plugin
     *                                  startup rather than falling back to the default
     */
    public DatabaseType getDatabaseType() {
        reloadResource();

        return DatabaseType.valueOf(getOrSetDefault("database.type", DatabaseType.SQLITE.name()).toUpperCase());
    }

    /**
     * Name of the SQLite database file inside the plugin's data folder. Ignored under MySQL.
     * <p>
     * Renaming it after first run points the plugin at a new, empty database; the old file is
     * left behind untouched.
     *
     * @return the configured file name, defaulting to {@code worldback.db}
     */
    public String getSqliteFileName() {
        reloadResource();

        return getOrSetDefault("database.sqlite-file-name", "worldback.db");
    }

    /**
     * Bundles every setting into the {@link ConnectorSet} that BukkitOfUtils' {@code DBOperator}
     * needs, which is the only reason most of the getters above are public.
     * <p>
     * Both the MySQL and the SQLite fields are always passed; the connector ignores whichever
     * group does not apply to {@link #getDatabaseType()}. Note that this takes a fresh reading
     * of the file per field -- eight reloads in total -- so build it once at startup rather than
     * per connection.
     *
     * @return a connector description reflecting the config as it is on disk right now
     * @throws IllegalArgumentException if {@code database.type} is not a recognised
     *                                  {@link DatabaseType}; see {@link #getDatabaseType()}
     */
    public ConnectorSet getConnectorSet() {
        return new ConnectorSet(
                getDatabaseType(),
                getDatabaseHost(),
                getDatabasePort(),
                getDatabaseDatabase(),
                getDatabaseUsername(),
                getDatabasePassword(),
                getDatabaseTablePrefix(),
                getSqliteFileName()
        );
    }
}
