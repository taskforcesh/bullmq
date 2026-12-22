-- Commit-safe event reads, schema version 14.
--
-- event.id is taken on insert, not on commit, so a reader paging by id could
-- skip an event whose transaction committed later (#5183). Event writers now
-- hold a shared advisory lock keyed by event_seq before their first insert,
-- and read_events_page stops below the lowest key still held.

CREATE FUNCTION event_writer_lock_key() RETURNS integer
LANGUAGE sql STABLE
SET search_path FROM CURRENT
AS $$ SELECT hashtext('bullmq:evwrite:' || current_schema()) & 2147483647 $$;

CREATE FUNCTION event_register_writer() RETURNS trigger
LANGUAGE plpgsql
SET search_path FROM CURRENT
AS $$
DECLARE
  v_key  integer := event_writer_lock_key();
  v_flag text    := 'bullmq.evwrite_' || v_key;
  v_low  bigint;
BEGIN
  IF current_setting(v_flag, true) IS DISTINCT FROM 'on' THEN
    -- Lock keys are 32-bit: keep the low bits, readers rebuild the rest.
    SELECT last_value % 4294967296 INTO v_low FROM event_seq;
    PERFORM pg_advisory_xact_lock_shared(
      v_key,
      (CASE WHEN v_low >= 2147483648 THEN v_low - 4294967296
            ELSE v_low END)::integer);
    PERFORM set_config(v_flag, 'on', true);
  END IF;
  RETURN NULL;
END;
$$;

CREATE TRIGGER event_register_writer
  BEFORE INSERT ON event
  FOR EACH STATEMENT EXECUTE FUNCTION event_register_writer();

CREATE FUNCTION read_events_page(
  p_queue  text,
  p_cursor bigint,
  p_limit  integer
) RETURNS TABLE (id bigint, event text, data jsonb)
LANGUAGE plpgsql
SET search_path FROM CURRENT
AS $$
DECLARE
  v_seq     bigint;
  v_horizon bigint;
BEGIN
  -- Sequence first, then locks: a writer of any id up to v_seq is either
  -- still listed in pg_locks or already visible to the query below.
  SELECT last_value INTO v_seq FROM event_seq;

  SELECT min(v_seq - (v_seq - l.objid::bigint) % 4294967296)
    INTO v_horizon
    FROM pg_locks l
   WHERE l.locktype = 'advisory'
     AND l.objsubid = 2
     AND l.classid = event_writer_lock_key()::oid
     AND l.database = (SELECT oid FROM pg_database
                        WHERE datname = current_database());

  RETURN QUERY
    SELECT e.id, e.event, e.data
      FROM event e
     WHERE e.queue = p_queue
       AND e.id > p_cursor
       AND e.id <= LEAST(v_seq, v_horizon)
     ORDER BY e.id
     LIMIT p_limit;
END;
$$;
