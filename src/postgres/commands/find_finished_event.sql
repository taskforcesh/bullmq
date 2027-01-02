-- Most recent lifecycle event for a job strictly after a stream cursor.
-- Used by Job#waitUntilFinished when isFinished reports a missing job row
-- (e.g. removeOnComplete / removeOnFail) to reconcile with in-flight events.
-- Including 'removed' and 'added' ensures a reused custom jobId cannot match
-- a terminal event from an earlier incarnation.
-- Params: $1 queue, $2 cursor (exclusive), $3 jobId.
SELECT event, data
  FROM event
 WHERE queue = $1
   AND id > $2
   AND event IN ('completed', 'failed', 'removed', 'added')
   AND data ->> 'jobId' = $3
 ORDER BY id DESC
 LIMIT 1;
