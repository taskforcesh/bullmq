-- Finish an active job successfully; returns the finished-at timestamp.
-- Params: $1 queue, $2 id, $3 token, $4 return_value (jsonb), $5 finished_on,
--         $6 remove_all, $7 keep_age (s), $8 keep_count.
-- $9 is the maximum number of age-expired jobs to remove.
SELECT move_to_completed($1, $2, $3, $4::jsonb, $5, $6, $7, $8, $9) AS finished_on;
