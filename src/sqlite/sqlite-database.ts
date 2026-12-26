import { realpathSync } from 'node:fs';
import { basename, dirname, join, resolve } from 'node:path';
import { runMigrations } from './migrator';
import { openSqliteHandle, SqliteDriverName } from './sqlite-driver';
import { SqliteHandle, SqliteStatement, SqliteValue } from './sqlite-types';

export interface SqliteOptions {
  /** Path of the database file, or `':memory:'`. */
  filename: string;
  /** Driver to use. Defaults to the first one available. */
  driver?: SqliteDriverName;
  /**
   * `PRAGMA synchronous` level. With `'normal'` (the default) the database
   * always survives a crash of the process, but the last transactions can be
   * lost on a power failure. `'full'` syncs to disk on every commit.
   */
  synchronous?: 'normal' | 'full';
}

/**
 * What the user may pass as the SQLite `connection` option: options to open a
 * file, or an already-open database of a supported driver. The caller owns an
 * already-open database, so BullMQ never closes it.
 */
export type SqliteConnectionOptions = SqliteOptions | SqliteHandle;

/** Thrown when another connection already has the database file open. */
export class SqliteDatabaseLockedError extends Error {
  constructor(public readonly filename: string) {
    super(
      `BullMQ: the SQLite database ${JSON.stringify(filename)} is already in ` +
        'use. Only one process can use a SQLite database at a time; use the ' +
        'Redis or PostgreSQL backend to share queues between processes.',
    );
    this.name = 'SqliteDatabaseLockedError';
  }
}

/**
 * An open, migrated SQLite database. This is the only class that talks to a
 * driver, so it also evens out the few differences between them.
 *
 * Every call is synchronous. Together with SQLite's single writer, this makes a
 * {@link transaction} atomic without any row locking.
 */
export class SqliteDatabase {
  private readonly statements = new Map<string, SqliteStatement>();

  constructor(private readonly handle: SqliteHandle) {}

  /** Runs a statement that returns no rows. Returns the rows it changed. */
  run(sql: string, ...params: SqliteValue[]): number {
    return Number(this.prepare(sql).run(...params).changes);
  }

  /** Returns the first row, or `undefined` when there is none. */
  get<T>(sql: string, ...params: SqliteValue[]): T | undefined {
    return (this.prepare(sql).get(...params) as T | null) ?? undefined;
  }

  /** Returns all the rows. */
  all<T>(sql: string, ...params: SqliteValue[]): T[] {
    return this.prepare(sql).all(...params) as T[];
  }

  /** Runs one or more statements without parameters, ignoring any rows. */
  exec(sql: string): void {
    this.handle.exec(sql);
  }

  /**
   * Runs `fn` in a transaction: everything it writes is committed together, or
   * nothing is when it throws.
   *
   * `fn` must be synchronous. An async one would let other work run on this
   * same connection, and so inside this same transaction, while it waits.
   */
  transaction<T>(fn: () => T): T {
    // Outside the `try`: when BEGIN fails there is nothing to roll back.
    this.exec('BEGIN IMMEDIATE');
    try {
      const result = fn();
      if (typeof (result as any)?.then === 'function') {
        throw new TypeError('BullMQ: SQLite transactions must be synchronous');
      }
      this.exec('COMMIT');
      return result;
    } catch (err) {
      try {
        this.exec('ROLLBACK');
      } catch {
        // SQLite already rolled back by itself (e.g. the disk is full). Keep
        // the original error, which is the one that explains the failure.
      }
      throw err;
    }
  }

  /**
   * Finalizes the cached statements. Must be called before closing the handle:
   * in Bun, a file stays open, and locked, while it has pending statements.
   */
  dispose(): void {
    this.statements.forEach(statement => statement.finalize?.());
    this.statements.clear();
  }

  private prepare(sql: string): SqliteStatement {
    let statement = this.statements.get(sql);
    if (!statement) {
      statement = this.handle.prepare(sql);
      this.statements.set(sql, statement);
    }
    return statement;
  }
}

/** A reference to a shared {@link SqliteDatabase}. */
export interface SqliteLease {
  database: SqliteDatabase;
  /**
   * Gives the reference back. The last one closes the database, unless it was
   * passed in already open. Calling it more than once has no effect.
   */
  release(): void;
}

interface RegistryEntry {
  database: SqliteDatabase;
  /** The handle to close at the end, when BullMQ is the one that opened it. */
  ownHandle?: SqliteHandle;
  references: number;
}

/**
 * Databases in use in this process, keyed by absolute path (or by the handle
 * itself when it was passed in already open).
 */
const registry = new Map<string | SqliteHandle, RegistryEntry>();

/**
 * Returns the database for `connection`, opening it on first use.
 *
 * All the queue classes of a process that use the same file share a single
 * connection. Besides being cheaper, this is required by the exclusive lock
 * described in {@link configure}. The options of the first caller apply.
 */
export function acquireSqliteDatabase(
  connection: SqliteConnectionOptions,
): SqliteLease {
  const isHandle = 'prepare' in connection;
  const key = isHandle ? connection : resolveFilename(connection.filename);

  let entry = registry.get(key);
  if (!entry) {
    entry = isHandle
      ? { database: open(connection, {}), references: 0 }
      : openFile(key as string, connection);
    registry.set(key, entry);
  }
  entry.references++;

  const acquired = entry;
  let released = false;
  return {
    database: acquired.database,
    release() {
      if (!released) {
        released = true;
        if (--acquired.references === 0) {
          registry.delete(key);
          acquired.database.dispose();
          acquired.ownHandle?.close();
        }
      }
    },
  };
}

function openFile(filename: string, options: SqliteOptions): RegistryEntry {
  const handle = openSqliteHandle(filename, options.driver);
  try {
    return {
      database: open(handle, options),
      ownHandle: handle,
      references: 0,
    };
  } catch (err) {
    handle.close();
    throw isLockedError(err) ? new SqliteDatabaseLockedError(filename) : err;
  }
}

function open(
  handle: SqliteHandle,
  options: Pick<SqliteOptions, 'synchronous'>,
): SqliteDatabase {
  const database = new SqliteDatabase(handle);
  try {
    configure(database, options);
    runMigrations(database);
    return database;
  } catch (err) {
    database.dispose();
    throw err;
  }
}

/**
 * Applies the connection settings.
 *
 * `locking_mode = EXCLUSIVE` keeps the file locked until the connection closes,
 * so a second process fails when it opens the file instead of missing the
 * wake-ups that only exist in this one. The operating system drops the lock
 * when the process dies, so a crash never leaves the file locked. It must be
 * set before `journal_mode`, and `busy_timeout = 0` makes the failure
 * immediate. The lock itself is taken by the first transaction, in
 * `runMigrations`.
 */
function configure(
  database: SqliteDatabase,
  { synchronous }: Pick<SqliteOptions, 'synchronous'>,
): void {
  database.exec('PRAGMA busy_timeout = 0');
  database.exec('PRAGMA locking_mode = EXCLUSIVE');
  database.exec('PRAGMA journal_mode = WAL');
  database.exec(
    `PRAGMA synchronous = ${synchronous === 'full' ? 'FULL' : 'NORMAL'}`,
  );
  database.exec('PRAGMA foreign_keys = ON');
}

/** Resolves links too, so that two paths to one file share a connection. */
function resolveFilename(filename: string): string {
  if (!filename) {
    // SQLite would silently open a temporary database.
    throw new Error('BullMQ: the SQLite connection needs a `filename`');
  }
  if (filename === ':memory:') {
    return filename;
  }
  const path = resolve(filename);
  try {
    return realpathSync(path);
  } catch {
    // The file does not exist yet, but its directory may be a link.
  }
  try {
    return join(realpathSync(dirname(path)), basename(path));
  } catch {
    return path;
  }
}

function isLockedError(err: unknown): boolean {
  // The drivers report the SQLITE_BUSY code in different ways, but all of them
  // use SQLite's own message.
  return /database is locked/i.test((err as Error)?.message);
}
