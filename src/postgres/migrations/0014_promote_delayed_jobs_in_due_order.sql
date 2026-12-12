-- Queue promoted delayed jobs like Redis, schema version 14.
--
-- On Redis, promoteDelayedJobs reads due jobs in due-time order and LPUSHes
-- each one onto the wait list (or gives it a fresh priority score), so a
-- promoted job is claimed after every job that was already waiting, and due
-- jobs keep their due order. 0002 flipped due jobs to 'waiting' but kept the
-- seq they got when added, so a long-delayed job or a backoff retry jumped
-- ahead of the whole backlog, and due jobs ran in insertion order.
--
-- Promotion now assigns each due job a new seq in (process_at_ms, seq)
-- order, as promote() already does. Every other step of move_to_active is
-- unchanged from 0002.
--
-- promote_jobs (Queue.promoteJobs) had the same problem in a different form:
-- it took nextval inside a single UPDATE, which hands out values in scan
-- order instead of due order, and it published no events. Redis
-- moveJobsToWait LPUSHes the jobs in due order and emits 'waiting' with
-- prev 'delayed' for each one, so promote_jobs now does the same.
CREATE OR REPLACE FUNCTION move_to_active(
  p_queue            text,
  p_token            text,
  p_lock_ms          bigint,
  p_now              bigint,
  p_name             text,
  p_limiter_max      integer,
  p_limiter_duration bigint
) RETURNS SETOF job
LANGUAGE plpgsql
SET search_path FROM CURRENT
AS $$
DECLARE
  v_id       text;
  v_job      job;
  v_meta_max integer;
  v_max      integer;
  v_duration bigint;
  v_concurrency integer;
BEGIN
  -- Promote due delayed jobs first, regardless of pause (see 0002). The row
  -- loop takes nextval in due order, which a single UPDATE does not guarantee.
  FOR v_id IN
    SELECT id
      FROM job
     WHERE queue = p_queue
       AND state = 'delayed'
       AND process_at_ms <= p_now
     ORDER BY process_at_ms, abs(seq)
       FOR UPDATE
  LOOP
    UPDATE job
       SET state = 'waiting', delay_ms = 0, seq = nextval('job_seq')
     WHERE queue = p_queue AND id = v_id;
    PERFORM publish_event(p_queue, 'waiting',
      jsonb_build_object('jobId', v_id, 'prev', 'delayed'));
  END LOOP;

  IF EXISTS (
    SELECT 1 FROM meta
     WHERE queue = p_queue AND field = 'paused' AND value = '1'
  ) THEN
    RETURN;
  END IF;

  SELECT value::integer INTO v_concurrency
    FROM meta WHERE queue = p_queue AND field = 'concurrency';
  IF v_concurrency IS NOT NULL THEN
    PERFORM pg_advisory_xact_lock(hashtext('bullmq:concurrency:' || p_queue));
    IF (
      SELECT count(*) FROM job
       WHERE queue = p_queue AND state = 'active'
    ) >= v_concurrency THEN
      RETURN;
    END IF;
  END IF;

  SELECT value::integer INTO v_meta_max
    FROM meta WHERE queue = p_queue AND field = 'max';
  v_max := COALESCE(v_meta_max, p_limiter_max);

  IF v_max IS NOT NULL THEN
    PERFORM pg_advisory_xact_lock(hashtext('bullmq:limiter:' || p_queue));
    IF rate_limit_effective(p_queue, p_limiter_max, p_now) > 0 THEN
      RETURN;
    END IF;
  END IF;

  SELECT id INTO v_id
    FROM job
   WHERE queue = p_queue AND state = 'waiting'
   ORDER BY priority, seq
   FOR UPDATE SKIP LOCKED
   LIMIT 1;

  IF v_id IS NULL THEN
    RETURN;
  END IF;

  IF v_max IS NOT NULL THEN
    SELECT value::bigint INTO v_duration
      FROM meta WHERE queue = p_queue AND field = 'duration';
    v_duration := COALESCE(p_limiter_duration, v_duration);
    IF v_duration IS NOT NULL THEN
      PERFORM rate_limit_consume(p_queue, v_duration, p_now);
    END IF;
  END IF;

  UPDATE job
     SET state = 'active',
         lock_token = p_token,
         locked_until_ms = p_now + p_lock_ms,
         processed_at_ms = p_now,
         processed_by = p_name,
         attempts_started = attempts_started + 1
   WHERE queue = p_queue AND id = v_id
  RETURNING * INTO v_job;

  PERFORM publish_event(p_queue, 'active',
    jsonb_build_object('jobId', v_id, 'prev', 'waiting'));

  RETURN NEXT v_job;
END;
$$;

CREATE OR REPLACE FUNCTION promote_jobs(p_queue text, p_count integer)
RETURNS integer
LANGUAGE plpgsql
SET search_path FROM CURRENT
AS $$
DECLARE
  v_id    text;
  v_moved integer := 0;
BEGIN
  FOR v_id IN
    SELECT id
      FROM job
     WHERE queue = p_queue AND state = 'delayed'
     ORDER BY process_at_ms, abs(seq)
     LIMIT p_count
       FOR UPDATE
  LOOP
    UPDATE job
       SET state = 'waiting', process_at_ms = NULL, seq = nextval('job_seq')
     WHERE queue = p_queue AND id = v_id;
    PERFORM publish_event(p_queue, 'waiting',
      jsonb_build_object('jobId', v_id, 'prev', 'delayed'));
    v_moved := v_moved + 1;
  END LOOP;

  IF v_moved > 0 THEN
    PERFORM pg_notify('bullmq_jobs', p_queue);
  END IF;
  RETURN v_moved;
END;
$$;
