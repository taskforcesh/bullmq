-- Fast set-based bulk insert of INDEPENDENT jobs (no parents, no dedup).
-- Param: $1 queue, $2 entries (jsonb array). Returns one [id, status] pair per
-- entry in input order.
SELECT result FROM add_jobs_bulk_status($1, $2::jsonb) AS t(result);
