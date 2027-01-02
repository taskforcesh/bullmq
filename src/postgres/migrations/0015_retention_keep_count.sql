-- Keep count retention without NOT IN, schema version 15.
--
-- PostgreSQL 19 can plan NOT IN (subquery) as an anti join. When the job table
-- has no fresh statistics the planner picks a nested loop, so the sorted
-- subquery runs again for every finished job each time a job finishes.
--
-- The newest job to remove is now looked up once, and every job at or before it
-- in the retention order is deleted. There is no join or list of ids left to
-- plan, so the cost does not depend on statistics or on how many jobs are
-- removed. The set of removed jobs is the same as before.

CREATE OR REPLACE FUNCTION apply_retention(
  p_queue       text,
  p_id          text,
  p_state       job_state,
  p_now         bigint,
  p_remove_all  boolean,
  p_keep_age    bigint,
  p_keep_count  integer
) RETURNS void
LANGUAGE plpgsql
SET search_path FROM CURRENT
AS $$
DECLARE
  v_pq        text;
  v_pid       text;
  v_remaining integer;
  v_cut_at    bigint;
  v_cut_seq   bigint;
BEGIN
  IF p_remove_all THEN
    -- If this job is a still-pending child (e.g. a default-failed child with
    -- removeOnFail), detach it and release its parent when it was the last
    -- pending dependency (mirrors removeParentDependencyKey on removal). A
    -- processed/failed dependency is left untouched so the parent keeps it.
    SELECT parent_queue, parent_id INTO v_pq, v_pid
      FROM job WHERE queue = p_queue AND id = p_id;
    IF v_pq IS NOT NULL AND v_pid IS NOT NULL THEN
      DELETE FROM job_dependency
       WHERE parent_queue = v_pq AND parent_id = v_pid
         AND child_key = p_queue || ':' || p_id
         AND status = 'pending';
      IF FOUND THEN
        UPDATE job SET pending_deps = GREATEST(pending_deps - 1, 0)
         WHERE queue = v_pq AND id = v_pid
        RETURNING pending_deps INTO v_remaining;
        IF v_remaining = 0 THEN
          PERFORM move_parent_to_wait(v_pq, v_pid, p_now);
        END IF;
      END IF;
    END IF;

    DELETE FROM job WHERE queue = p_queue AND id = p_id;
    RETURN;
  END IF;

  IF p_keep_age IS NOT NULL AND p_keep_age >= 0 THEN
    DELETE FROM job
     WHERE queue = p_queue
       AND state = p_state
       AND finished_at_ms <= p_now - p_keep_age * 1000;
  END IF;

  -- A negative keep-count is the "keep everything" sentinel (mirrors Redis,
  -- where -1 disables count-based trimming); skip it — a negative SQL OFFSET is
  -- a hard error.
  IF p_keep_count IS NOT NULL AND p_keep_count >= 0 THEN
    SELECT finished_at_ms, seq INTO v_cut_at, v_cut_seq
      FROM job
     WHERE queue = p_queue AND state = p_state
     ORDER BY finished_at_ms DESC, seq DESC
    OFFSET p_keep_count
     LIMIT 1;

    IF FOUND THEN
      DELETE FROM job
       WHERE queue = p_queue
         AND state = p_state
         AND (finished_at_ms, seq) <= (v_cut_at, v_cut_seq);
    END IF;
  END IF;
END;
$$;
