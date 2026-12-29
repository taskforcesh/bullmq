package postgresbackend

import (
	"context"
	"encoding/json"
	"fmt"
	"math"
	"strconv"

	"github.com/jackc/pgx/v5"
	bullmq "github.com/taskforcesh/bullmq-go"
)

// batchEntry is one element of the JSON array consumed by the
// add_jobs_bulk_status and add_flow_status commands, in the shape the Node.js backend sends.
type batchEntry struct {
	Queue string `json:"queue"`
	ID    string `json:"id"`
	Name  string `json:"name"`
	// Data is the JSON encoded payload as a string: the SQL reads it with
	// `->>` and casts it to jsonb.
	Data                 string          `json:"data"`
	Opts                 json.RawMessage `json:"opts"`
	Priority             int64           `json:"priority"`
	Delay                int64           `json:"delay"`
	Timestamp            int64           `json:"timestamp"`
	Attempts             int64           `json:"attempts"`
	ParentQueue          *string         `json:"parentQueue"`
	ParentID             *string         `json:"parentId"`
	ParentKey            *string         `json:"parentKey"`
	DedupID              *string         `json:"dedupId"`
	SchedulerID          *string         `json:"schedulerId"`
	LIFO                 bool            `json:"lifo"`
	AddToWaitingChildren bool            `json:"addToWaitingChildren"`
}

// prepareAdd computes everything stored for job.
func (b *Backend) prepareAdd(job bullmq.NewJob) (batchEntry, error) {
	opts := job.Opts
	if opts == nil {
		opts = &bullmq.JobOptions{}
	}
	encodedOpts, err := encodeOpts(opts)
	if err != nil {
		return batchEntry{}, err
	}
	data := string(job.Data)
	if data == "" {
		data = "{}"
	}
	e := batchEntry{
		Queue:     b.name,
		ID:        opts.JobID,
		Name:      job.Name,
		Data:      data,
		Opts:      encodedOpts,
		Priority:  int64Val(opts.Priority),
		Delay:     max(int64Val(opts.Delay), 0),
		Timestamp: opts.Timestamp,
		Attempts:  int64Val(opts.Attempts),
		LIFO:      opts.LIFO != nil && *opts.LIFO,
	}
	if e.Attempts <= 0 {
		e.Attempts = 1
	}
	e.Attempts = min(e.Attempts, math.MaxInt32)
	if e.Timestamp == 0 {
		e.Timestamp = nowMillis()
	}
	if opts.Parent != nil {
		ref, key, err := b.ResolveParent(opts.Parent)
		if err != nil {
			return batchEntry{}, err
		}
		e.ParentQueue = &ref.QueueKey
		e.ParentID = &ref.ID
		e.ParentKey = &key
	}
	if opts.Deduplication != nil && opts.Deduplication.ID != "" {
		id := opts.Deduplication.ID
		e.DedupID = &id
	}
	return e, nil
}

// AddJob adds a single job with add_job_status and returns its id, or the id
// of the job that a live deduplication key points at, with the add status.
func (b *Backend) AddJob(ctx context.Context, job bullmq.NewJob) (bullmq.AddJobResult, error) {
	e, err := b.prepareAdd(job)
	if err != nil {
		return bullmq.AddJobResult{}, err
	}
	var row []*string
	err = b.runAs(ctx, "add_job_status", "add_job", func(ctx context.Context, sql string) error {
		return b.pool.QueryRow(ctx, sql,
			e.Queue, e.ID, e.Name, e.Data, string(e.Opts),
			e.Priority, e.Delay, e.Timestamp, e.Attempts,
			e.ParentQueue, e.ParentID, e.ParentKey, e.DedupID, e.SchedulerID,
			e.LIFO,
		).Scan(&row)
	})
	if err != nil {
		return bullmq.AddJobResult{}, err
	}
	res, code, err := parseStatusRow("add_job", row)
	if err != nil {
		return bullmq.AddJobResult{}, err
	}
	if code != 0 {
		return bullmq.AddJobResult{}, codeError("add_job", code)
	}
	return res, nil
}

// AddJobs adds every job atomically, so they become visible together, or
// none of them: set-based add_jobs_bulk_status when the jobs are independent,
// the row-by-row add_flow_status (see addFlow) when some have a parent or a
// deduplication id.
func (b *Backend) AddJobs(ctx context.Context, jobs []bullmq.NewJob) ([]bullmq.AddJobResult, error) {
	if len(jobs) == 0 {
		return nil, nil
	}
	entries := make([]batchEntry, len(jobs))
	independent := true
	for i, job := range jobs {
		e, err := b.prepareAdd(job)
		if err != nil {
			return nil, err
		}
		entries[i] = e
		if e.ParentID != nil || e.DedupID != nil {
			independent = false
		}
	}
	payload, err := json.Marshal(entries)
	if err != nil {
		return nil, err
	}
	if !independent {
		results, _, err := b.addFlow(ctx, string(payload))
		return results, err
	}
	var rows [][]*string
	err = b.runAs(ctx, "add_jobs_bulk_status", "add_jobs_bulk", func(ctx context.Context, sql string) error {
		r, err := b.pool.Query(ctx, sql, b.name, string(payload))
		if err != nil {
			return err
		}
		rows, err = pgx.CollectRows(r, pgx.RowTo[[]*string])
		return err
	})
	if err != nil {
		return nil, err
	}
	results := make([]bullmq.AddJobResult, len(rows))
	for i, row := range rows {
		res, code, err := parseStatusRow("add_jobs_bulk", row)
		if err != nil {
			return nil, err
		}
		if code != 0 {
			return nil, codeError("add_jobs_bulk", code)
		}
		results[i] = res
	}
	return results, nil
}

// addFlow runs add_flow_status on the entries of payload in a transaction,
// which it rolls back when an id is an error code, and then returns the
// index of that entry. add_flow_status returns a code for a job it cannot
// add (-5 for a missing parent) and goes on with the others, so the
// transaction is what keeps a failed batch from leaving the other jobs
// committed.
func (b *Backend) addFlow(ctx context.Context, payload string) (results []bullmq.AddJobResult, failed int, err error) {
	failed = -1
	err = b.runAs(ctx, "add_flow_status", "add_flow", func(ctx context.Context, sql string) error {
		return pgx.BeginFunc(ctx, b.pool, func(tx pgx.Tx) error {
			rows, err := tx.Query(ctx, sql, payload)
			if err != nil {
				return err
			}
			raw, err := pgx.CollectRows(rows, pgx.RowTo[[]*string])
			if err != nil {
				return err
			}
			results = make([]bullmq.AddJobResult, len(raw))
			for i, row := range raw {
				res, code, err := parseStatusRow("add_flow", row)
				if err != nil {
					return err
				}
				if code != 0 {
					failed = i
					return codeError("add_flow", code)
				}
				results[i] = res
			}
			return nil
		})
	})
	if err != nil {
		return nil, failed, err
	}
	return results, -1, nil
}

// runAs runs the command cmd, reporting its errors as label: the *_status
// commands keep the error labels of the commands they replace.
func (b *Backend) runAs(ctx context.Context, cmd, label string, fn func(ctx context.Context, sql string) error) error {
	sql, err := command(cmd)
	if err != nil {
		return err
	}
	return b.runSQL(ctx, label, sql, fn)
}

// parseStatusRow decodes an [id, status] pair returned by the *_status
// commands. When the id is a negative error code (status NULL), it returns
// that code instead.
func parseStatusRow(cmd string, row []*string) (bullmq.AddJobResult, int64, error) {
	if len(row) != 2 || row[0] == nil {
		return bullmq.AddJobResult{}, 0, fmt.Errorf("bullmq: unexpected result from %s", cmd)
	}
	id := *row[0]
	if row[1] == nil {
		if code, ok := negativeCode(id); ok {
			return bullmq.AddJobResult{}, code, nil
		}
		return bullmq.AddJobResult{}, 0, fmt.Errorf("bullmq: missing status for job %s from %s", id, cmd)
	}
	switch status := bullmq.AddJobStatus(*row[1]); status {
	case bullmq.AddJobStatusAdded, bullmq.AddJobStatusDeduplicated, bullmq.AddJobStatusDuplicated:
		return bullmq.AddJobResult{ID: id, Status: status}, 0, nil
	default:
		return bullmq.AddJobResult{}, 0, fmt.Errorf("bullmq: unexpected status %q from %s", status, cmd)
	}
}

// negativeCode reports whether an id returned by add_flow_status is an
// error code.
// Custom ids cannot be integers, so a negative integer is always a code.
func negativeCode(id string) (int64, bool) {
	n, err := strconv.ParseInt(id, 10, 64)
	if err != nil || n >= 0 || strconv.FormatInt(n, 10) != id {
		return 0, false
	}
	return n, true
}

func int64Val(p *int64) int64 {
	if p == nil {
		return 0
	}
	return *p
}
