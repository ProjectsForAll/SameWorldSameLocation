package host.plas.worldback.database;

import host.plas.bou.sql.ConnectorSet;
import lombok.Getter;
import lombok.Setter;

/**
 * Central registry of every SQL statement the plugin issues, kept as parallel per-dialect enums.
 * <p>
 * <b>The core invariant:</b> every constant in {@link StatementType} <b>must</b> have an
 * identically named constant in <b>both</b> {@link MySQL} and {@link SQLite}. {@link #getStatement}
 * resolves the dialect-specific text by calling {@code valueOf(type.name())}, so a name present in
 * {@code StatementType} but missing from one of the dialect enums does not fail at compile time —
 * it throws {@link IllegalArgumentException} at runtime, the first time that statement is used.
 * When adding a statement, add it in all three places.
 * <p>
 * Statement text carries {@code %database%} and {@code %table_prefix%} placeholders that
 * {@link #getStatement} substitutes from the {@link ConnectorSet}; the raw enum values are
 * templates, never executable as-is.
 * <p>
 * The two dialects are deliberately <i>not</i> interchangeable at the binding level: the MySQL
 * upsert takes five parameters while the SQLite one takes three (see {@link MySQL#PUSH_PLAYER_MAIN}).
 * Callers must branch on the connector type rather than assuming a shared parameter list.
 */
@Getter @Setter
public class Statements {
    /**
     * MySQL dialect of every {@link StatementType}. Names here must mirror {@link StatementType}
     * and {@link SQLite} exactly.
     */
    @Getter
    public enum MySQL {
        /**
         * Creates the plugin's schema if absent. Unlike SQLite — where the database is simply a
         * file and this statement is a no-op — MySQL needs an explicit {@code CREATE DATABASE},
         * so this is the one statement whose text differs meaningfully in kind between dialects.
         */
        CREATE_DATABASE("CREATE DATABASE IF NOT EXISTS `%database%`;"),
        /**
         * Creates the {@code Players} table. The {@code WorldLocs} column is a single TEXT blob
         * holding the whole per-world location document as JSON, of the shape
         * {@code {"locations": [{world,x,y,z,yaw,pitch}, ...], "lastWorldPerWorldSet": {"<set>": "<world>"}}} —
         * so remembering an extra world costs no schema change, but any change to the JSON shape
         * must stay backward-tolerant because existing rows are not migrated by DDL.
         */
        // WorldLocs stores JSON: {locations: [...], lastWorldPerWorldSet: {...}}
        CREATE_TABLES(
                "CREATE TABLE IF NOT EXISTS `%table_prefix%Players` ( " +
                "Uuid VARCHAR(36) NOT NULL, " +
                "Name TEXT NOT NULL, " +
                "WorldLocs TEXT NOT NULL, " +
                "PRIMARY KEY (Uuid) " +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;;"
        ),
        /**
         * Upserts one player row.
         * <p>
         * <b>Binds five parameters</b>, not three: {@code Uuid, Name, WorldLocs} for the INSERT,
         * then {@code Name, WorldLocs} again for the {@code ON DUPLICATE KEY UPDATE} clause. The
         * SQLite counterpart ({@link SQLite#PUSH_PLAYER_MAIN}) binds only three, which is why
         * {@code MainOperator.putPlayerThreaded} branches on the connector type when binding.
         * Adding a column here means updating that binding code as well as both enums.
         */
        PUSH_PLAYER_MAIN("INSERT INTO `%table_prefix%Players` ( " +
                "Uuid, Name, WorldLocs " +
                ") VALUES ( " +
                "?, ?, ? " +
                ") ON DUPLICATE KEY UPDATE " +
                "Name = ?, " +
                "WorldLocs = ?" +
                ";"),
        /** Fetches a single player row by UUID. Binds one parameter: the UUID. */
        PULL_PLAYER_MAIN("SELECT * FROM `%table_prefix%Players` WHERE Uuid = ?;"),
        /**
         * Counts rows for a UUID, used as a cheap existence probe that avoids pulling and
         * deserializing the {@code WorldLocs} JSON. Binds one parameter: the UUID.
         */
        PLAYER_EXISTS("SELECT COUNT(*) FROM `%table_prefix%Players` WHERE Uuid = ?;"),
        ;

        /**
         * Raw statement template for this constant, still containing its {@code %database%} and
         * {@code %table_prefix%} placeholders. Exposed through the Lombok-generated
         * {@code getStatement()}; resolve it via {@link Statements#getStatement} rather than
         * executing it directly.
         *
         * @return the raw, placeholder-bearing SQL template
         */
        private final String statement;

        /**
         * @param statement the raw, placeholder-bearing SQL template for this constant
         */
        MySQL(String statement) {
            this.statement = statement;
        }
    }

    /**
     * SQLite dialect of every {@link StatementType}. Names here must mirror {@link StatementType}
     * and {@link MySQL} exactly.
     */
    @Getter
    public enum SQLite {
        /**
         * Intentionally empty: an SQLite database is just a file created on connect, so there is
         * nothing to execute. {@link Statements#getStatement} still resolves it so that callers
         * can run the same startup sequence for both dialects without special-casing.
         */
        CREATE_DATABASE(""),
        /**
         * Creates the {@code Players} table. Mirrors {@link MySQL#CREATE_TABLES}, minus the
         * engine/charset clause and with SQLite's looser typing; the {@code WorldLocs} column
         * holds the same JSON document, of the shape
         * {@code {"locations": [{world,x,y,z,yaw,pitch}, ...], "lastWorldPerWorldSet": {"<set>": "<world>"}}}.
         */
        // WorldLocs stores JSON: {locations: [...], lastWorldPerWorldSet: {...}}
        CREATE_TABLES(
                "CREATE TABLE IF NOT EXISTS `%table_prefix%Players` ( " +
                "Uuid TEXT NOT NULL, " +
                "Name TEXT NOT NULL, " +
                "WorldLocs TEXT NOT NULL, " +
                "PRIMARY KEY (Uuid) " +
                ");;"
        ),
        /**
         * Upserts one player row via {@code INSERT OR REPLACE}.
         * <p>
         * <b>Binds only three parameters</b> ({@code Uuid, Name, WorldLocs}), because SQLite
         * expresses the conflict case by replacing the row outright rather than with a separate
         * update clause. The MySQL counterpart ({@link MySQL#PUSH_PLAYER_MAIN}) binds five, so
         * {@code MainOperator.putPlayerThreaded} must branch on connector type — and adding a
         * column means updating that binding code as well as both enums.
         * <p>
         * Note the replace semantics: any column omitted here is reset to its default rather than
         * preserved, so every column must always be supplied.
         */
        PUSH_PLAYER_MAIN("INSERT OR REPLACE INTO `%table_prefix%Players` ( " +
                "Uuid, Name, WorldLocs " +
                ") VALUES ( " +
                "?, ?, ? " +
                ");"),
        /** Fetches a single player row by UUID. Binds one parameter: the UUID. */
        PULL_PLAYER_MAIN("SELECT * FROM `%table_prefix%Players` WHERE Uuid = ?;"),
        /**
         * Counts rows for a UUID, used as a cheap existence probe that avoids pulling and
         * deserializing the {@code WorldLocs} JSON. Binds one parameter: the UUID.
         */
        PLAYER_EXISTS("SELECT COUNT(*) FROM `%table_prefix%Players` WHERE Uuid = ?;"),
        ;

        /**
         * Raw statement template for this constant, still containing its {@code %table_prefix%}
         * placeholder. Exposed through the Lombok-generated {@code getStatement()}; resolve it via
         * {@link Statements#getStatement} rather than executing it directly.
         *
         * @return the raw, placeholder-bearing SQL template
         */
        private final String statement;

        /**
         * @param statement the raw, placeholder-bearing SQL template for this constant
         */
        SQLite(String statement) {
            this.statement = statement;
        }
    }

    /**
     * Dialect-independent name of a statement — the key callers pass to
     * {@link Statements#getStatement}.
     * <p>
     * Each constant here is a contract that a constant of the same name exists in <b>both</b>
     * {@link MySQL} and {@link SQLite}. Nothing enforces that at compile time; a violation
     * surfaces as an {@link IllegalArgumentException} from {@code valueOf} the first time the
     * statement is requested on the affected backend.
     */
    public enum StatementType {
        /** Ensures the schema exists. A no-op on SQLite. @see MySQL#CREATE_DATABASE */
        CREATE_DATABASE,
        /** Ensures the {@code Players} table exists. @see MySQL#CREATE_TABLES */
        CREATE_TABLES,
        /** Upserts a player row. Parameter count differs by dialect — see {@link MySQL#PUSH_PLAYER_MAIN}. */
        PUSH_PLAYER_MAIN,
        /** Fetches one player row by UUID. */
        PULL_PLAYER_MAIN,
        /** Tests whether a player row exists, without deserializing it. */
        PLAYER_EXISTS,
        ;
    }

    /**
     * Resolves a {@link StatementType} into executable SQL for the backend described by
     * {@code connectorSet}, substituting the {@code %database%} and {@code %table_prefix%}
     * placeholders.
     * <p>
     * The lookup goes through {@code valueOf(type.name())} against the dialect enum, so this
     * method has two distinct failure modes worth telling apart:
     * <ul>
     *   <li>If the named constant is missing from the dialect enum — the invariant documented on
     *       {@link Statements} being broken — it throws {@link IllegalArgumentException}.</li>
     *   <li>If the connector reports a type that is neither MySQL nor SQLite, it returns the
     *       <b>empty string</b> silently. Executing that yields an obscure SQL error rather than a
     *       clear one, so a new backend must be handled here explicitly.</li>
     * </ul>
     * Note that only the MySQL branch substitutes {@code %database%}; SQLite has no database name
     * to inject, so a statement relying on that placeholder would leave it unreplaced there.
     *
     * @param type         the dialect-independent statement to resolve; must exist under the same
     *                     name in the enum matching {@code connectorSet}'s type
     * @param connectorSet connection descriptor supplying the backend type, database name and
     *                     table prefix
     * @return ready-to-prepare SQL, or an empty string for an unrecognised backend type
     * @throws IllegalArgumentException if the dialect enum has no constant named {@code type.name()}
     */
    public static String getStatement(StatementType type, ConnectorSet connectorSet) {
        switch (connectorSet.getType()) {
            case MYSQL:
                return MySQL.valueOf(type.name()).getStatement()
                        .replace("%database%", connectorSet.getDatabase())
                        .replace("%table_prefix%", connectorSet.getTablePrefix());
            case SQLITE:
                return SQLite.valueOf(type.name()).getStatement()
                        .replace("%table_prefix%", connectorSet.getTablePrefix());
            default:
                return "";
        }
    }
}
