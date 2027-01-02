import { SQL_SCHEMA } from './sql-scripts';

/**
 * Loads a migration's SQL. As in the PostgreSQL backend, the `.sql` files are
 * the source of truth shared with the ports, and are inlined at build time (see
 * scripts/generateSqlScripts.js) so that nothing is read from disk at runtime.
 *
 * @param file - Migration filename, e.g. `0001_schema.sql`.
 */
export function loadSchemaSql(file: string): string {
  const sql = SQL_SCHEMA[file];
  if (sql === undefined) {
    throw new Error(`Could not find SQLite schema SQL for '${file}'`);
  }
  return sql;
}
