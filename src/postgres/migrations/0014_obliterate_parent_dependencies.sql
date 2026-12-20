-- A removed child must stop blocking a parent in another queue. Coordinate
-- those queues before taking dependency, parent, dedup or job row locks.
CREATE OR REPLACE FUNCTION obliterate(
  p_queue text, p_count integer, p_force boolean
) RETURNS integer
LANGUAGE plpgsql
SET search_path FROM CURRENT
AS $$
DECLARE
  v_ids text[];
  v_keys integer[];
  v_key integer;
  v_final boolean;
  v_remaining integer;
  r record;
BEGIN
  LOOP
    BEGIN
      SELECT COALESCE(array_agg(id), ARRAY[]::text[]) INTO v_ids
        FROM (
          SELECT id FROM job WHERE queue = p_queue ORDER BY id LIMIT p_count
        ) AS batch;

      SELECT array_agg(k ORDER BY k) INTO v_keys
        FROM (
          SELECT hashtext(p_queue) AS k
          UNION
          SELECT hashtext(parent_queue) FROM job
           WHERE queue = p_queue AND id = ANY(v_ids)
             AND parent_queue IS NOT NULL
        ) AS queues;

      -- Exclusive on the affected queues only. This also excludes sibling
      -- finalizers/producers updating the parents. Match the actual key order
      -- used by lock_producer_queues and lock_finalization_queues, including
      -- hash collisions and flows with edges in both directions.
      FOREACH v_key IN ARRAY v_keys LOOP
        PERFORM pg_advisory_xact_lock(hashtext('bullmq:finalization'), v_key);
      END LOOP;

      -- Waiting for a queue lock can change the batch or attach a new parent.
      -- Re-read before mutation, and retry if another queue is now involved.
      -- The exception subtransaction releases this attempt's locks, so retry
      -- never acquires a lower key while retaining a higher one.
      SELECT COALESCE(array_agg(id), ARRAY[]::text[]) INTO v_ids
        FROM (
          SELECT id FROM job WHERE queue = p_queue ORDER BY id LIMIT p_count
        ) AS batch;
      IF EXISTS (
        SELECT 1 FROM job
         WHERE queue = p_queue AND id = ANY(v_ids)
           AND parent_queue IS NOT NULL
           AND NOT (hashtext(parent_queue) = ANY(v_keys))
      ) THEN
        RAISE EXCEPTION 'obliterate batch parents changed' USING ERRCODE = 'BM002';
      END IF;
      EXIT;
    EXCEPTION WHEN SQLSTATE 'BM002' THEN
      -- Internal retry only; no changes have been made.
    END;
  END LOOP;

  IF NOT EXISTS (
    SELECT 1 FROM meta
     WHERE queue = p_queue AND field = 'paused' AND value = '1'
  ) THEN
    RETURN -1;
  END IF;

  IF NOT p_force AND EXISTS (
    SELECT 1 FROM job WHERE queue = p_queue AND state = 'active'
  ) THEN
    RETURN -2;
  END IF;

  v_final := cardinality(v_ids) < p_count;

  -- Retain processed/ignored/failed results, like Redis's hard-removal path.
  -- Same-queue parents are themselves being obliterated; do not release them.
  -- Count only rows actually removed, so retries cannot decrement twice.
  FOR r IN
    WITH removed AS (
      DELETE FROM job_dependency d USING job j
       WHERE j.queue = p_queue AND j.id = ANY(v_ids)
         AND d.parent_queue = j.parent_queue AND d.parent_id = j.parent_id
         AND d.child_queue = j.queue AND d.child_id = j.id
         AND d.parent_queue <> p_queue AND d.status = 'pending'
      RETURNING d.parent_queue, d.parent_id
    )
    SELECT parent_queue, parent_id, count(*)::integer AS removed_count
      FROM removed GROUP BY parent_queue, parent_id
      ORDER BY parent_queue, parent_id
  LOOP
    UPDATE job SET pending_deps = GREATEST(pending_deps - r.removed_count, 0)
     WHERE queue = r.parent_queue AND id = r.parent_id
    RETURNING pending_deps INTO v_remaining;
    IF v_remaining = 0 THEN
      UPDATE job SET state = 'waiting', seq = nextval('job_seq')
       WHERE queue = r.parent_queue AND id = r.parent_id
         AND state = 'waiting-children';
      IF FOUND THEN
        -- Wake workers, but do not publish a parent lifecycle event on hard
        -- removal. A paused parent queue remains paused via its meta flag.
        PERFORM pg_notify('bullmq_jobs', r.parent_queue);
      END IF;
    END IF;
  END LOOP;

  IF v_final THEN
    PERFORM dedup_id FROM dedup
     WHERE queue = p_queue ORDER BY dedup_id FOR UPDATE;
  ELSE
    PERFORM dedup_id FROM dedup
     WHERE queue = p_queue AND job_id = ANY(v_ids)
     ORDER BY dedup_id FOR UPDATE;
  END IF;

  DELETE FROM job WHERE queue = p_queue AND id = ANY(v_ids);

  IF NOT v_final THEN
    RETURN 1;
  END IF;

  DELETE FROM scheduler  WHERE queue = p_queue;
  DELETE FROM rate_limit WHERE queue = p_queue;
  DELETE FROM event      WHERE queue = p_queue;
  DELETE FROM metrics    WHERE queue = p_queue;
  DELETE FROM dedup      WHERE queue = p_queue;
  DELETE FROM dedup_next WHERE queue = p_queue;
  DELETE FROM meta       WHERE queue = p_queue;
  EXECUTE format('DROP SEQUENCE IF EXISTS %I', job_id_seq_name(p_queue));
  RETURN 0;
END;
$$;
