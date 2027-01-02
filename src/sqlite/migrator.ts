import { version } from '../version';
import { SQLITE_MIGRATIONS, SqliteMigration } from './schema';
import type { SqliteDatabase } from './sqlite-database';

const BULLMQ_MAJOR_VERSION = parseInt(version.split('.')[0], 10);

/**
 * Thrown when a newer BullMQ migrated the database to a schema that this
 * version cannot use. Schema downgrades are not supported.
 */
export class SqliteSchemaVersionMismatchError extends Error {
  constructor(
    public readonly minimumClientVersion: number,
    public readonly clientVersion: number,
  ) {
    super(
      `BullMQ: the SQLite schema requires BullMQ major version ` +
        `${minimumClientVersion} or newer, but this client is major version ` +
        `${clientVersion}. Upgrade BullMQ to use this database.`,
    );
    this.name = 'SqliteSchemaVersionMismatchError';
  }
}

/**
 * Applies the pending migrations and returns the resulting schema version.
 *
 * Unlike in the PostgreSQL backend this runs every time a database is opened:
 * there is no server shared with other instances to coordinate with. It all
 * happens in one transaction, so a failed migration leaves the database exactly
 * as it was.
 */
export function runMigrations(
  database: SqliteDatabase,
  migrations: readonly SqliteMigration[] = SQLITE_MIGRATIONS,
): number {
  return database.transaction(() => {
    database.exec(
      `CREATE TABLE IF NOT EXISTS migration (
         version            INTEGER PRIMARY KEY,
         name               TEXT    NOT NULL,
         min_client_version INTEGER NOT NULL,
         applied_at_ms      INTEGER NOT NULL
       )`,
    );

    const current = database.get<{ version: number; min_client: number }>(
      `SELECT COALESCE(MAX(version), 0) AS version,
              COALESCE(MAX(min_client_version), 0) AS min_client
         FROM migration`,
    )!;
    if (current.min_client > BULLMQ_MAJOR_VERSION) {
      throw new SqliteSchemaVersionMismatchError(
        current.min_client,
        BULLMQ_MAJOR_VERSION,
      );
    }

    let schemaVersion = current.version;
    for (const migration of migrations) {
      if (migration.version > schemaVersion) {
        database.exec(migration.load());
        database.run(
          `INSERT INTO migration (version, name, min_client_version, applied_at_ms)
           VALUES (?, ?, ?, ?)`,
          migration.version,
          migration.name,
          migration.minClientVersion,
          Date.now(),
        );
        schemaVersion = migration.version;
      }
    }
    return schemaVersion;
  });
}
