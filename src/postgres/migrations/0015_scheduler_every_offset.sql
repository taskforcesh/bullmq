-- BullMQ PostgreSQL backend: limit the scheduler offset to the interval
-- (schema version 15).
--
-- The stored offset is kept when an upsert changes `every`, so it can be larger
-- than the new interval. After a missed iteration scheduler_every_next_millis
-- added it in full to the current slot: going from one day to one minute could
-- put the next run almost a day away. Only its remainder is added now, as
-- getJobSchedulerEveryNextMillis.lua does on Redis.
--
-- Same signature as before; function-body change only.

CREATE OR REPLACE FUNCTION scheduler_every_next_millis(
  p_prev bigint, p_every bigint, p_now bigint, p_offset bigint, p_start bigint
) RETURNS bigint[]
LANGUAGE plpgsql
IMMUTABLE
AS $$
DECLARE
  v_next   bigint;
  v_offset bigint := p_offset;
BEGIN
  IF p_prev IS NULL THEN
    IF p_start IS NOT NULL THEN
      v_next := GREATEST(p_start, p_now);
    ELSE
      v_next := p_now;
      IF p_offset IS NOT NULL AND p_offset > 0 THEN
        v_next := (p_now / p_every) * p_every + p_offset;
        IF v_next <= p_now THEN
          v_next := v_next + p_every;
        END IF;
      END IF;
    END IF;
  ELSE
    v_next := p_prev + p_every;
    IF v_next < p_now THEN
      -- A stored offset can be larger than the interval if it was set for a
      -- previous, longer one.
      v_next := (p_now / p_every) * p_every + p_every
                + COALESCE(p_offset, 0) % p_every;
    END IF;
  END IF;

  IF v_offset IS NULL OR v_offset = 0 THEN
    v_offset := v_next - (v_next / p_every) * p_every;
  END IF;

  RETURN ARRAY[v_next, v_offset];
END;
$$;
