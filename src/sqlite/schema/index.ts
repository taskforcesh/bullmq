import { loadSchemaSql } from '../sql-loader';

/**
 * A single, ordered schema migration. Same shape and rules as the PostgreSQL
 * backend's migrations.
 */
export interface SqliteMigration {
  /** Monotonically increasing schema version (1, 2, 3, …). */
  version: number;
  /** Human-readable name (matches the `.sql` filename without extension). */
  name: string;
  /** Oldest BullMQ major version that can use the schema afterwards. */
  minClientVersion: number;
  /** Loads this migration's SQL from its `.sql` file. */
  load(): string;
}

/**
 * The ordered list of migrations bundled with this version of BullMQ. Append a
 * new entry (never edit or reorder existing ones) whenever the schema changes.
 */
export const SQLITE_MIGRATIONS: readonly SqliteMigration[] = [
  {
    version: 1,
    name: '0001_schema',
    minClientVersion: 6,
    load: () => loadSchemaSql('0001_schema.sql'),
  },
];
