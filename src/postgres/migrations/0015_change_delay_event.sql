-- Publish a 'delayed' event from change_delay, schema version 15.
--
-- changeDelay-4.lua appends a 'delayed' event carrying the job id and the new
-- absolute timestamp, so QueueEvents listeners see a job being rescheduled.
-- 0002 only updated the row and woke the workers, so on PostgreSQL the
-- reschedule was never announced. The event now uses the same payload as the
-- 'delayed' event published by add_job and add_flow: the job id and the
-- timestamp the job is scheduled for (p_now + p_delay).
--
-- The job row is locked while its state is read, so a job removed or moved by a
-- concurrent transaction cannot be updated and announced after the check. The
-- signature and return codes are unchanged.
CREATE OR REPLACE FUNCTION change_delay(
  p_queue text, p_id text, p_delay bigint, p_now bigint
) RETURNS integer
LANGUAGE plpgsql
SET search_path FROM CURRENT
AS $$
DECLARE
  v_state job_state;
BEGIN
  SELECT state INTO v_state FROM job WHERE queue = p_queue AND id = p_id FOR UPDATE;
  IF NOT FOUND THEN
    RETURN -1;
  END IF;
  IF v_state <> 'delayed' THEN
    RETURN -3;
  END IF;

  UPDATE job
     SET delay_ms = p_delay,
         process_at_ms = p_now + p_delay
   WHERE queue = p_queue AND id = p_id;

  -- Wake any worker blocked on an older (longer) delay so it recomputes.
  PERFORM pg_notify('bullmq_jobs', p_queue);
  PERFORM publish_event(p_queue, 'delayed',
    jsonb_build_object('jobId', p_id, 'delay', p_now + p_delay));
  RETURN 0;
END;
$$;
