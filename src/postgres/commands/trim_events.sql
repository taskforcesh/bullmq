-- Trim the event stream to its newest events; returns the number removed.
-- Params: $1 queue, $2 max length.
SELECT trim_events($1, $2) AS n;
