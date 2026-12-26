/**
 * Minimal structural types for the synchronous SQLite drivers BullMQ supports
 * (`bun:sqlite`, `node:sqlite` and `better-sqlite3`). They describe only the
 * surface the three drivers have in common, so none of them needs to be
 * installed, or its types available, to compile BullMQ.
 */

/** Values that every supported driver can bind and return. */
export type SqliteValue = string | number | bigint | null | Uint8Array;

/** A prepared statement. Parameters are positional (`?`). */
export interface SqliteStatement {
  run(...params: SqliteValue[]): { changes: number | bigint };
  /** Returns the first row, or `undefined`/`null` (per driver) without one. */
  get(...params: SqliteValue[]): unknown;
  all(...params: SqliteValue[]): unknown[];
  /** Only in `bun:sqlite`. The other drivers finalize statements on close. */
  finalize?(): void;
}

/** An open database of any of the supported drivers. */
export interface SqliteHandle {
  prepare(sql: string): SqliteStatement;
  /** Runs one or more statements that take no parameters. */
  exec(sql: string): unknown;
  close(): void;
}

/** Constructor shared by the `Database` / `DatabaseSync` driver classes. */
export type SqliteHandleConstructor = new (filename: string) => SqliteHandle;
