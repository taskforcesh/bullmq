-- A page of events newer than a cursor, oldest first, without ids of
-- transactions still in flight.
-- Params: $1 queue, $2 cursor (exclusive), $3 limit.
SELECT id, event, data FROM read_events_page($1, $2, $3);
