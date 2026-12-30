-- Refresh multiple active-job locks in one round-trip; returns the ids whose
-- locks could not be renewed. Params: $1 queue, $2 ids (text[]), $3 tokens
-- (text[]), $4 lock_ms, $5 now_ms (unused: the lock uses the database clock,
-- but the parameter stays so callers need no change).
WITH input AS (
  SELECT ids.job_id, toks.token, ids.ord
    FROM unnest($2::text[]) WITH ORDINALITY AS ids(job_id, ord)
    JOIN unnest($3::text[]) WITH ORDINALITY AS toks(token, ord)
      USING (ord)
),
updated AS (
  UPDATE job
     SET locked_until_ms = lock_clock_ms() + $4::bigint
    FROM input
   WHERE queue = $1
     AND id = input.job_id
     AND state = 'active'
     AND lock_token = input.token
     AND $5::bigint IS NOT NULL
  RETURNING id
)
SELECT input.job_id AS id
  FROM input
  LEFT JOIN updated
    ON updated.id = input.job_id
 WHERE updated.id IS NULL
 ORDER BY input.ord;
