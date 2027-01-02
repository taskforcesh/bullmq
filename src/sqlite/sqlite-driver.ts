import { SqliteHandle, SqliteHandleConstructor } from './sqlite-types';

/** The synchronous SQLite drivers BullMQ supports, in order of preference. */
export const SQLITE_DRIVERS = [
  'bun:sqlite',
  'node:sqlite',
  'better-sqlite3',
] as const;

export type SqliteDriverName = (typeof SQLITE_DRIVERS)[number];

/**
 * Loads a module built into the runtime, or returns `undefined` when this
 * runtime does not have it.
 *
 * `process.getBuiltinModule` works in both the CommonJS and ESM builds and is
 * invisible to bundlers, which would otherwise fail to resolve `bun:sqlite`
 * outside Bun. Runtimes that ship a SQLite module without it are not supported
 * through that module, and use `better-sqlite3` instead.
 */
function loadBuiltin(id: string): any {
  const { getBuiltinModule } = process as unknown as {
    getBuiltinModule?: (id: string) => unknown;
  };
  try {
    return getBuiltinModule?.(id);
  } catch {
    return undefined;
  }
}

const loaders: Record<
  SqliteDriverName,
  () => SqliteHandleConstructor | undefined
> = {
  'bun:sqlite': () => loadBuiltin('bun:sqlite')?.Database,
  'node:sqlite': () => loadBuiltin('node:sqlite')?.DatabaseSync,
  'better-sqlite3': () => {
    try {
      return typeof require === 'function'
        ? require('better-sqlite3')
        : undefined;
    } catch {
      return undefined;
    }
  },
};

/**
 * Opens a database file with the first driver available in this environment, or
 * with the given one.
 *
 * Drivers are loaded lazily, so users of the other backends never load SQLite.
 */
export function openSqliteHandle(
  filename: string,
  driver?: SqliteDriverName,
): SqliteHandle {
  for (const name of driver ? [driver] : SQLITE_DRIVERS) {
    const Handle = loaders[name]?.();
    if (Handle) {
      return new Handle(filename);
    }
  }

  throw new Error(
    `BullMQ: could not load ${driver ? `'${driver}'` : 'a SQLite driver'}. ` +
      'Use Bun, a Node.js version that includes `node:sqlite`, or install ' +
      '`better-sqlite3`. In a native ESM environment, pass an already-open ' +
      '`better-sqlite3` database as the connection instead of a filename.',
  );
}
