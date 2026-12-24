import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { ChildProcess, spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtempSync, rmSync, symlinkSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import {
  acquireSqliteDatabase,
  SqliteConnectionOptions,
  SqliteDatabaseLockedError,
  SqliteLease,
} from '../../src/sqlite/sqlite-database';
import {
  openSqliteHandle,
  SQLITE_DRIVERS,
  SqliteDriverName,
} from '../../src/sqlite/sqlite-driver';

const availableDrivers = SQLITE_DRIVERS.filter(driver => {
  try {
    openSqliteHandle(':memory:', driver).close();
    return true;
  } catch {
    return false;
  }
});

/**
 * Opens a database from another process, with the runtime's own driver, and
 * reports whether it could write to it.
 */
const OTHER_PROCESS = `
  const { Database, DatabaseSync = Database } = process.getBuiltinModule(
    process.versions.bun ? 'bun:sqlite' : 'node:sqlite',
  );
  try {
    const db = new DatabaseSync(process.argv[1]);
    db.exec('PRAGMA locking_mode = EXCLUSIVE; PRAGMA journal_mode = WAL');
    db.exec("INSERT INTO meta (queue, field, value) VALUES ('q', 'other', '1')");
    console.log('written');
    setInterval(() => {}, 1000);
  } catch (err) {
    console.log(err.message);
  }
`;

describe('SQLite database', () => {
  let dir: string;
  let filename: string;
  let leases: SqliteLease[];
  let children: ChildProcess[];

  function acquire(connection: SqliteConnectionOptions) {
    const lease = acquireSqliteDatabase(connection);
    leases.push(lease);
    return lease;
  }

  async function openInOtherProcess() {
    const child = spawn(process.execPath, ['-e', OTHER_PROCESS, filename]);
    children.push(child);
    const [output] = await once(child.stdout, 'data');
    return { child, output: String(output).trim() };
  }

  const setMeta = (lease: SqliteLease, field: string) =>
    lease.database.run(
      'INSERT INTO meta (queue, field, value) VALUES (?, ?, ?)',
      'q',
      field,
      null,
    );
  const getFields = (lease: SqliteLease) =>
    lease.database
      .all<{ field: string }>('SELECT field FROM meta ORDER BY field')
      .map(row => row.field);

  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), 'bullmq-sqlite-'));
    filename = join(dir, 'bullmq.db');
    leases = [];
    children = [];
  });

  afterEach(() => {
    children.forEach(child => child.kill('SIGKILL'));
    leases.forEach(lease => lease.release());
    rmSync(dir, { recursive: true, force: true });
  });

  it('finds a driver in this environment', () => {
    expect(availableDrivers.length).toBeGreaterThan(0);
  });

  it('explains how to get a driver when it cannot be loaded', () => {
    expect(() =>
      openSqliteHandle(':memory:', 'missing' as SqliteDriverName),
    ).toThrow("could not load 'missing'");
  });

  for (const driver of availableDrivers) {
    describe(`with ${driver}`, () => {
      it('applies the connection settings', () => {
        const { database } = acquire({ filename, driver });

        expect(database.get('PRAGMA journal_mode')).toEqual({
          journal_mode: 'wal',
        });
        expect(database.get('PRAGMA locking_mode')).toEqual({
          locking_mode: 'exclusive',
        });
        expect(database.get('PRAGMA synchronous')).toEqual({ synchronous: 1 });
        expect(database.get('PRAGMA foreign_keys')).toEqual({
          foreign_keys: 1,
        });
      });

      it('syncs on every commit when asked to', () => {
        const { database } = acquire({ filename, driver, synchronous: 'full' });

        expect(database.get('PRAGMA synchronous')).toEqual({ synchronous: 2 });
      });

      it('runs statements and normalizes their results', () => {
        const lease = acquire({ filename, driver });

        expect(setMeta(lease, 'a')).toBe(1);
        expect(
          lease.database.get('SELECT * FROM meta WHERE field = ?', 'a'),
        ).toEqual({ queue: 'q', field: 'a', value: null });
        expect(
          lease.database.get('SELECT * FROM meta WHERE field = ?', 'none'),
        ).toBeUndefined();
      });

      it('rolls a transaction back when it throws', () => {
        const lease = acquire({ filename, driver });

        lease.database.transaction(() => setMeta(lease, 'kept'));
        expect(() =>
          lease.database.transaction(() => {
            setMeta(lease, 'lost');
            throw new Error('oops');
          }),
        ).toThrow('oops');

        expect(getFields(lease)).toEqual(['kept']);
      });

      it('rejects asynchronous transactions', () => {
        const lease = acquire({ filename, driver });

        expect(() =>
          lease.database.transaction(async () => setMeta(lease, 'lost')),
        ).toThrow('must be synchronous');

        expect(getFields(lease)).toEqual([]);
      });

      it('fails right away when another connection has the file', () => {
        const other = openSqliteHandle(filename, driver);
        try {
          other.exec('PRAGMA locking_mode = EXCLUSIVE');
          other.exec('PRAGMA journal_mode = WAL');
          other.exec('CREATE TABLE t (id integer)');

          expect(() => acquire({ filename, driver })).toThrow(
            SqliteDatabaseLockedError,
          );
        } finally {
          other.close();
        }

        // The failed attempt leaves nothing behind.
        acquire({ filename, driver });
      });
    });
  }

  it('keeps other processes out while it is open', async () => {
    const lease = acquire({ filename });

    expect((await openInOtherProcess()).output).toBe('database is locked');

    lease.release();
    expect((await openInOtherProcess()).output).toBe('written');
  });

  it('recovers the file after the process that used it is killed', async () => {
    acquire({ filename }).release();
    const { child, output } = await openInOtherProcess();
    expect(output).toBe('written');
    expect(() => acquire({ filename })).toThrow(SqliteDatabaseLockedError);

    child.kill('SIGKILL');
    await once(child, 'exit');

    expect(getFields(acquire({ filename }))).toEqual(['other']);
  });

  it('shares one connection per file until the last release', () => {
    symlinkSync(dir, `${dir}-link`);
    try {
      const first = acquire({ filename: join(`${dir}-link`, 'bullmq.db') });
      const second = acquire({ filename });
      expect(second.database).toBe(first.database);

      first.release();
      first.release();
      setMeta(second, 'a');
      second.release();
      expect(() => getFields(second)).toThrow();

      const third = acquire({ filename });
      expect(third.database).not.toBe(first.database);
      expect(getFields(third)).toEqual(['a']);
    } finally {
      rmSync(`${dir}-link`);
    }
  });

  it('shares an in-memory database, and starts empty after it', () => {
    const first = acquire({ filename: ':memory:' });
    const second = acquire({ filename: ':memory:' });
    setMeta(first, 'a');
    expect(getFields(second)).toEqual(['a']);

    first.release();
    second.release();
    expect(getFields(acquire({ filename: ':memory:' }))).toEqual([]);
  });

  it('uses a database passed in already open without closing it', () => {
    const handle = openSqliteHandle(filename);
    const first = acquire(handle);
    expect(acquire(handle).database).toBe(first.database);

    leases.forEach(lease => lease.release());
    handle.exec("INSERT INTO meta (queue, field) VALUES ('q', 'a')");
    handle.close();

    expect(getFields(acquire({ filename }))).toEqual(['a']);
  });

  it('requires a filename', () => {
    expect(() => acquire({ filename: '' })).toThrow('needs a `filename`');
  });
});
