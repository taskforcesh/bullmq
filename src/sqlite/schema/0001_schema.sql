-- BullMQ SQLite backend: initial schema (schema version 1).
--
-- Portable source of truth, to be shared verbatim with the ports. It is the
-- PostgreSQL schema (src/postgres/migrations/0001_schema.sql, which documents
-- the storage model) with the same tables and columns, and these differences:
--
-- * enums are TEXT columns with a CHECK constraint;
-- * jsonb and array columns are TEXT columns holding JSON;
-- * booleans are INTEGER columns holding 0 or 1;
-- * sequences are rows of the `counter` table.
--
-- The `migration` ledger table is created by the migration runner.

-- Replaces the PostgreSQL sequences. A counter starts when its row is first
-- inserted, and is advanced inside the transaction that uses the value.
CREATE TABLE counter (
  queue text    NOT NULL,  -- '' for counters shared by all the queues
  name  text    NOT NULL,  -- 'job_seq' (shared FIFO order) | 'job_id' (per queue)
  value integer NOT NULL,
  PRIMARY KEY (queue, name)
) WITHOUT ROWID;

-- Per-queue key/value metadata (version, concurrency, paused flag, …).
CREATE TABLE meta (
  queue text NOT NULL,
  field text NOT NULL,
  value text,
  PRIMARY KEY (queue, field)
) WITHOUT ROWID;

CREATE TABLE job (
  queue             text    NOT NULL,
  id                text    NOT NULL,  -- custom id, or numeric counter as text
  seq               integer NOT NULL,  -- FIFO order (negative = LIFO)
  name              text    NOT NULL,
  -- "paused" and "prioritized" are not states: pausing is a flag in `meta`, and
  -- a prioritized job is a waiting one with `priority > 0`.
  state             text    NOT NULL CHECK (state IN (
    'waiting', 'active', 'completed', 'failed', 'delayed', 'waiting-children'
  )),

  data              text    NOT NULL DEFAULT '{}',  -- JSON
  opts              text    NOT NULL DEFAULT '{}',  -- JSON

  priority          integer NOT NULL DEFAULT 0,  -- 0 = no priority (FIFO)
  delay_ms          integer NOT NULL DEFAULT 0,
  max_attempts      integer NOT NULL DEFAULT 1,
  attempts_made     integer NOT NULL DEFAULT 0,
  attempts_started  integer NOT NULL DEFAULT 0,

  progress          text,  -- JSON
  return_value      text,  -- JSON
  failed_reason     text,
  stacktrace        text,  -- JSON array of frames
  deferred_failure  text,
  processed_by      text,  -- worker id that processed it

  -- Timestamps (epoch ms).
  added_at_ms       integer NOT NULL,
  process_at_ms     integer,  -- when a delayed job becomes ready
  processed_at_ms   integer,
  finished_at_ms    integer,

  -- An active job is locked until `locked_until_ms`, then considered stalled.
  lock_token        text,
  locked_until_ms   integer,
  stalled_count     integer NOT NULL DEFAULT 0,

  dedup_id          text,
  scheduler_id      text,  -- id of the scheduler that produced this job

  -- Flow linkage. A child stores its parent's coordinates; a parent tracks how
  -- many children are still unfinished.
  parent_queue      text,
  parent_id         text,
  parent_key        text,  -- denormalized "<queue>:<id>"
  pending_deps      integer NOT NULL DEFAULT 0,
  stalled_marked    integer NOT NULL DEFAULT 0 CHECK (stalled_marked IN (0, 1)),

  PRIMARY KEY (queue, id)
);

-- Claim the next ready job, for both the FIFO/LIFO and the prioritized views.
CREATE INDEX job_ready_idx
  ON job (queue, priority, seq)
  WHERE state = 'waiting';

-- Promote due delayed jobs and find the next wake-up.
CREATE INDEX job_delayed_idx
  ON job (queue, process_at_ms)
  WHERE state = 'delayed';

-- Stalled scan by lock expiry, and concurrency counting.
CREATE INDEX job_active_idx
  ON job (queue, locked_until_ms)
  WHERE state = 'active';

-- Range listing, retention and cleaning of finished jobs.
CREATE INDEX job_finished_idx
  ON job (queue, state, finished_at_ms)
  WHERE state IN ('completed', 'failed');

-- Parents blocked on children.
CREATE INDEX job_waiting_children_idx
  ON job (queue, seq)
  WHERE state = 'waiting-children';

-- Reverse lookup from a child to its parent.
CREATE INDEX job_parent_idx
  ON job (parent_queue, parent_id)
  WHERE parent_id IS NOT NULL;

-- Locate the jobs produced by a scheduler.
CREATE INDEX job_scheduler_idx
  ON job (queue, scheduler_id)
  WHERE scheduler_id IS NOT NULL;

-- Append-only log lines of a job.
CREATE TABLE job_log (
  queue  text    NOT NULL,
  job_id text    NOT NULL,
  idx    integer NOT NULL,  -- per-job ordinal (0-based)
  row    text    NOT NULL,
  PRIMARY KEY (queue, job_id, idx),
  FOREIGN KEY (queue, job_id)
    REFERENCES job (queue, id) ON DELETE CASCADE
);

-- Flow dependencies, owned by the parent. `pending_deps` on the parent job is
-- the count of its rows here that are still 'pending'.
CREATE TABLE job_dependency (
  parent_queue text NOT NULL,
  parent_id    text NOT NULL,
  child_queue  text NOT NULL,
  child_id     text NOT NULL,
  child_key    text NOT NULL,  -- denormalized "<queue>:<id>"
  status       text NOT NULL DEFAULT 'pending' CHECK (status IN (
    'pending', 'processed', 'ignored', 'failed'
  )),
  value        text,  -- JSON: the child's return value or failure reason
  PRIMARY KEY (parent_queue, parent_id, child_key),
  FOREIGN KEY (parent_queue, parent_id)
    REFERENCES job (queue, id) ON DELETE CASCADE
);

-- Paginate a parent's children by status.
CREATE INDEX dep_parent_status_idx
  ON job_dependency (parent_queue, parent_id, status);

-- Resolve dependencies from the child side.
CREATE INDEX dep_child_idx
  ON job_dependency (child_queue, child_id);

-- Event stream. AUTOINCREMENT, so that trimming never makes an id be reused and
-- consumers can page forward with `id > cursor`.
CREATE TABLE event (
  id            integer PRIMARY KEY AUTOINCREMENT,
  queue         text    NOT NULL,
  event         text    NOT NULL,
  data          text    NOT NULL DEFAULT '{}',  -- JSON
  created_at_ms integer NOT NULL
);

CREATE INDEX event_queue_idx
  ON event (queue, id);

CREATE TABLE metrics (
  queue      text    NOT NULL,
  kind       text    NOT NULL CHECK (kind IN ('completed', 'failed')),
  count      integer NOT NULL DEFAULT 0,     -- cumulative finished jobs
  prev_ts    integer,                        -- ts of the last data point
  prev_count integer NOT NULL DEFAULT 0,     -- count at the last data point
  data       text    NOT NULL DEFAULT '[]',  -- JSON per-minute deltas, newest first
  PRIMARY KEY (queue, kind)
);

-- The current rate limiter window of each queue.
CREATE TABLE rate_limit (
  queue        text    NOT NULL PRIMARY KEY,
  points       integer NOT NULL DEFAULT 0,  -- jobs consumed in the window
  expire_at_ms integer NOT NULL
);

CREATE TABLE dedup (
  queue        text    NOT NULL,
  dedup_id     text    NOT NULL,
  job_id       text    NOT NULL,
  expire_at_ms integer,  -- NULL = no expiry
  PRIMARY KEY (queue, dedup_id)
);

CREATE INDEX dedup_expire_idx
  ON dedup (queue, expire_at_ms)
  WHERE expire_at_ms IS NOT NULL;

CREATE INDEX dedup_job_idx
  ON dedup (queue, job_id);

-- Payload to turn into a job once the active winner of a deduplication id
-- finishes (`keepLastIfActive`).
CREATE TABLE dedup_next (
  queue    text NOT NULL,
  dedup_id text NOT NULL,
  payload  text NOT NULL,  -- JSON { name, data, opts, jobId }
  PRIMARY KEY (queue, dedup_id)
);

CREATE TABLE scheduler (
  queue           text    NOT NULL,
  scheduler_id    text    NOT NULL,
  name            text,
  next_run_ms     integer,  -- next iteration's due time
  pattern         text,     -- cron expression (mutually exclusive with every_ms)
  every_ms        integer,  -- fixed interval in ms
  tz              text,     -- timezone for cron evaluation
  start_date_ms   integer,
  end_date_ms     integer,
  limit_count     integer,  -- max number of iterations (NULL = unlimited)
  iteration_count integer NOT NULL DEFAULT 0,
  template_data   text,     -- JSON payload reused for every iteration
  template_opts   text,     -- JSON options reused for every iteration
  producer_id     text,
  offset_ms       integer,  -- 'every' phase offset from start_date
  PRIMARY KEY (queue, scheduler_id)
);

CREATE INDEX scheduler_next_idx
  ON scheduler (queue, next_run_ms);
