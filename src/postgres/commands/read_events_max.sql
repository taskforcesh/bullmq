-- The current max event id for a queue, held below the read horizon (used to
-- resolve the '$' cursor). Param: $1 queue.
SELECT read_events_max($1) AS max;
