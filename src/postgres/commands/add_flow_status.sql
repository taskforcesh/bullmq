-- Insert a flow (tree) of jobs atomically. Param: $1 entries (jsonb array,
-- ordered roots-first). Returns one [id, status] pair per entry in input order
-- (status is NULL when id is a negative error code).
SELECT result FROM add_flow_status($1::jsonb) AS t(result);
