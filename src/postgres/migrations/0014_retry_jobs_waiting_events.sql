CREATE OR REPLACE FUNCTION retry_jobs(
  p_queue text, p_state text, p_count integer, p_timestamp bigint
) RETURNS integer
LANGUAGE plpgsql
SET search_path FROM CURRENT
AS $$
DECLARE
  v_moved integer := 0;
  v_id text;
BEGIN
  FOR v_id IN
    WITH batch AS (
      SELECT id FROM job
       WHERE queue = p_queue
         AND state = p_state::job_state
         AND (p_timestamp IS NULL OR finished_at_ms <= p_timestamp)
       ORDER BY finished_at_ms
       LIMIT p_count
    )
    UPDATE job j
       SET state = 'waiting',
           seq = nextval('job_seq'),
           finished_at_ms = NULL,
           processed_at_ms = NULL,
           return_value = NULL,
           failed_reason = NULL,
           stacktrace = NULL,
           attempts_made = 0,
           attempts_started = 0,
           lock_token = NULL,
           locked_until_ms = NULL
      FROM batch
     WHERE j.queue = p_queue AND j.id = batch.id AND j.state = p_state::job_state
     RETURNING j.id
  LOOP
    PERFORM publish_event(p_queue, 'waiting',
      jsonb_build_object('jobId', v_id, 'prev', p_state));
    v_moved := v_moved + 1;
  END LOOP;
  IF v_moved > 0 THEN
    PERFORM pg_notify('bullmq_jobs', p_queue);
  END IF;
  RETURN v_moved;
END;
$$;
