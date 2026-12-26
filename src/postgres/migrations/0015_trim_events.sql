-- Event stream trimming on demand and on bulk adds, schema version 15.
--
-- publish_event and add_flow trim the stream to `opts.maxLenEvents`, but
-- add_jobs_bulk never did, so a bulk add kept all of its events whatever the
-- limit. There was also no function behind Queue.trimEvents.

-- Deletes all but the newest p_max_len events of a queue and returns how many
-- were deleted. Ids come from a sequence shared by every queue, so the events
-- are counted: like MAXLEN on Redis, this never keeps fewer than p_max_len.
CREATE FUNCTION trim_events(p_queue text, p_max_len bigint) RETURNS integer
LANGUAGE plpgsql STRICT
SET search_path FROM CURRENT
AS $$
DECLARE
  v_removed integer;
BEGIN
  -- One trimmer per queue, with the same key as publish_event and add_flow.
  PERFORM pg_advisory_xact_lock(hashtext('bullmq:evtrim:' || p_queue));

  DELETE FROM event
   WHERE queue = p_queue
     AND id <= (SELECT id FROM event
                 WHERE queue = p_queue
                 ORDER BY id DESC
                OFFSET p_max_len LIMIT 1);
  GET DIAGNOSTICS v_removed = ROW_COUNT;

  RETURN v_removed;
END;
$$;

-- Same as in 0011, plus a trim to `opts.maxLenEvents`. It counts the events: a
-- cut-off by id could leave a queue that shares its schema with busier ones
-- almost empty.
CREATE OR REPLACE FUNCTION add_jobs_bulk(p_queue text, p_entries jsonb)
RETURNS SETOF text
LANGUAGE plpgsql
SET search_path FROM CURRENT
AS $$
DECLARE
  v_max integer;
BEGIN
  PERFORM lock_producer_queues(jsonb_build_array(
    jsonb_build_object('queue', p_queue)));
  RETURN QUERY SELECT * FROM add_jobs_bulk_unlocked(p_queue, p_entries);

  SELECT value::integer INTO v_max
    FROM meta
   WHERE queue = p_queue AND field = 'opts.maxLenEvents';
  IF v_max IS NULL THEN
    v_max := 10000;
  END IF;
  -- Counting reads up to v_max index entries, so trim in chunks, as publish_event
  -- does: with a chance of 1 in 256 per event (two per job), so always from 128
  -- jobs up. `id % 256` would not do here. Ids are shared by the queues of a
  -- schema, so of two queues used in turn, one could get every multiple of 256
  -- and the other would never be trimmed.
  -- Skip when another transaction is trimming this queue: a later one covers
  -- the same rows.
  IF v_max > 0
     AND random() * 256 < 2 * jsonb_array_length(p_entries)
     AND pg_try_advisory_xact_lock(hashtext('bullmq:evtrim:' || p_queue))
  THEN
    PERFORM trim_events(p_queue, v_max);
  END IF;
END;
$$;
