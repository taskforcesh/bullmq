import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { readdirSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import {
  runMigrations,
  SqliteSchemaVersionMismatchError,
} from '../../src/sqlite/migrator';
import { SQLITE_MIGRATIONS, SqliteMigration } from '../../src/sqlite/schema';
import { loadSchemaSql } from '../../src/sqlite/sql-loader';
import { SqliteDatabase } from '../../src/sqlite/sqlite-database';
import { openSqliteHandle } from '../../src/sqlite/sqlite-driver';
import { SqliteHandle } from '../../src/sqlite/sqlite-types';

const SCHEMA_DIR = resolve(__dirname, '../../src/sqlite/schema');
const LATEST = SQLITE_MIGRATIONS[SQLITE_MIGRATIONS.length - 1];

function nextMigration(sql: string, minClientVersion = 6): SqliteMigration {
  const version = LATEST.version + 1;
  return { version, name: `${version}`, minClientVersion, load: () => sql };
}

describe('SQLite migrations', () => {
  let handle: SqliteHandle;
  let database: SqliteDatabase;

  const getTables = () =>
    database
      .all<{ name: string }>(
        `SELECT name FROM sqlite_master
          WHERE type = 'table' AND name NOT LIKE 'sqlite_%'
          ORDER BY name`,
      )
      .map(row => row.name);
  const getVersions = () =>
    database
      .all<{ version: number }>(
        'SELECT version FROM migration ORDER BY version',
      )
      .map(row => row.version);

  const addJob = (id: string) =>
    database.run(
      `INSERT INTO job (queue, id, seq, name, state, added_at_ms)
       VALUES ('q', ?, 1, 'test', 'waiting', 1)`,
      id,
    );

  beforeEach(() => {
    handle = openSqliteHandle(':memory:');
    database = new SqliteDatabase(handle);
    database.exec('PRAGMA foreign_keys = ON');
  });

  afterEach(() => {
    database.dispose();
    handle.close();
  });

  it('creates the schema in an empty database, once', () => {
    expect(runMigrations(database)).toBe(LATEST.version);
    expect(runMigrations(database)).toBe(LATEST.version);

    expect(getVersions()).toEqual(SQLITE_MIGRATIONS.map(m => m.version));
    expect(getTables()).toEqual([
      'counter',
      'dedup',
      'dedup_next',
      'event',
      'job',
      'job_dependency',
      'job_log',
      'meta',
      'metrics',
      'migration',
      'rate_limit',
      'scheduler',
    ]);
  });

  it('applies only the pending migrations and keeps the data', () => {
    runMigrations(database);
    addJob('1');

    const next = nextMigration('ALTER TABLE job ADD COLUMN extra text');
    expect(runMigrations(database, [...SQLITE_MIGRATIONS, next])).toBe(
      next.version,
    );

    expect(database.all('SELECT id, extra FROM job')).toEqual([
      { id: '1', extra: null },
    ]);
  });

  it('leaves the database untouched when a migration fails', () => {
    runMigrations(database);
    const tables = getTables();

    const broken = nextMigration('CREATE TABLE extra (id integer); BROKEN;');
    expect(() =>
      runMigrations(database, [...SQLITE_MIGRATIONS, broken]),
    ).toThrow();

    expect(getTables()).toEqual(tables);
    expect(getVersions()).toEqual(SQLITE_MIGRATIONS.map(m => m.version));
  });

  it('accepts a newer schema only if it still supports this version', () => {
    const compatible = nextMigration('CREATE TABLE extra (id integer)');
    runMigrations(database, [...SQLITE_MIGRATIONS, compatible]);
    expect(runMigrations(database)).toBe(compatible.version);

    database.run('UPDATE migration SET min_client_version = 999');
    expect(() => runMigrations(database)).toThrow(
      SqliteSchemaVersionMismatchError,
    );
  });

  it('enforces job states and removes what a job owns with it', () => {
    runMigrations(database);
    addJob('1');
    database.run(
      "INSERT INTO job_log (queue, job_id, idx, row) VALUES ('q', '1', 0, 'x')",
    );
    database.run(
      `INSERT INTO job_dependency
         (parent_queue, parent_id, child_queue, child_id, child_key)
       VALUES ('q', '1', 'c', '2', 'c:2')`,
    );

    expect(() => database.run("UPDATE job SET state = 'paused'")).toThrow();

    database.run('DELETE FROM job');
    expect(database.all('SELECT * FROM job_log')).toEqual([]);
    expect(database.all('SELECT * FROM job_dependency')).toEqual([]);
  });

  it('never reuses the id of a trimmed event', () => {
    runMigrations(database);
    const addEvent = () =>
      database.get<{ id: number }>(
        `INSERT INTO event (queue, event, created_at_ms)
         VALUES ('q', 'added', 1) RETURNING id`,
      )!.id;

    const first = addEvent();
    database.run('DELETE FROM event');
    expect(addEvent()).toBeGreaterThan(first);
  });

  it('lists every .sql file, in sync with its source', () => {
    // Guards against editing a .sql file without regenerating
    // src/sqlite/sql-scripts.ts (yarn generate:sql:scripts).
    const files = readdirSync(SCHEMA_DIR).filter(file => file.endsWith('.sql'));

    expect(SQLITE_MIGRATIONS.map(m => `${m.name}.sql`)).toEqual(files.sort());
    for (const migration of SQLITE_MIGRATIONS) {
      expect(migration.load()).toBe(
        readFileSync(resolve(SCHEMA_DIR, `${migration.name}.sql`), 'utf8'),
      );
    }
    expect(() => loadSchemaSql('9999_missing.sql')).toThrow(
      "Could not find SQLite schema SQL for '9999_missing.sql'",
    );
  });
});
