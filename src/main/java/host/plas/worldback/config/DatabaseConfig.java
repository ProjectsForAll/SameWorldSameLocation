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

    public String getDatabasePassword() {
        reloadResource();

        return getOrSetDefault("database.password", "password");
    }

    public String getDatabaseDatabase() {
        reloadResource();

        return getOrSetDefault("database.database", "worldback");
    }

    public String getDatabaseTablePrefix() {
        reloadResource();

        return getOrSetDefault("database.table-prefix", "worldback_");
    }

    public DatabaseType getDatabaseType() {
        reloadResource();

        return DatabaseType.valueOf(getOrSetDefault("database.type", DatabaseType.SQLITE.name()).toUpperCase());
    }

    public String getSqliteFileName() {
        reloadResource();

        return getOrSetDefault("database.sqlite-file-name", "worldback.db");
    }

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
