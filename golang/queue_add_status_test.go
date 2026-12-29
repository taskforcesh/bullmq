package bullmq_test

import (
	"testing"

	bullmq "github.com/taskforcesh/bullmq-go"
)

func requireAddStatus(t *testing.T, what string, job *bullmq.Job, id string, status bullmq.AddJobStatus) {
	t.Helper()
	if job.AddStatus != status || (id != "" && job.ID != id) {
		t.Fatalf("%s = %q %q, want %q %q", what, job.ID, job.AddStatus, id, status)
	}
}

func TestAddReportsTheAddStatus(t *testing.T) {
	forEachBackend(t, func(t *testing.T, be testBackend) {
		ctx := testContext(t)
		q := newTestQueue(t, be, nil)

		added, err := q.Add(ctx, "n", map[string]int{"n": 1}, nil)
		if err != nil {
			t.Fatalf("Add: %v", err)
		}
		requireAddStatus(t, "Add", added, "", bullmq.AddJobStatusAdded)
		if added.ID == "" {
			t.Fatal("Add returned no job id")
		}

		de := &bullmq.DeduplicationOptions{ID: "status-dedup"}
		first := addDeduped(t, ctx, q, "first", de, nil)
		requireAddStatus(t, "first deduplicated Add", first, "", bullmq.AddJobStatusAdded)
		second := addDeduped(t, ctx, q, "second", de, nil)
		requireAddStatus(t, "second deduplicated Add", second, first.ID, bullmq.AddJobStatusDeduplicated)
		requireStoredData(t, ctx, q, first.ID, `"first"`)

		custom, err := q.Add(ctx, "n", 1, &bullmq.JobOptions{JobID: "status-custom"})
		if err != nil {
			t.Fatalf("Add with a custom id: %v", err)
		}
		requireAddStatus(t, "Add with a custom id", custom, "status-custom", bullmq.AddJobStatusAdded)
		again, err := q.Add(ctx, "n", 2, &bullmq.JobOptions{JobID: "status-custom"})
		if err != nil {
			t.Fatalf("re-Add with the same custom id: %v", err)
		}
		requireAddStatus(t, "re-Add with the same custom id", again, "status-custom", bullmq.AddJobStatusDuplicated)
		requireStoredData(t, ctx, q, "status-custom", `1`)
	})
}

func TestAddBulkReportsTheAddStatuses(t *testing.T) {
	forEachBackend(t, func(t *testing.T, be testBackend) {
		ctx := testContext(t)
		q := newTestQueue(t, be, nil)
		if _, err := q.Add(ctx, "n", 0, &bullmq.JobOptions{JobID: "bulk-existing"}); err != nil {
			t.Fatalf("Add: %v", err)
		}

		// Independent jobs (the set-based bulk path on PostgreSQL).
		jobs, err := q.AddBulk(ctx, []bullmq.JobSpec{
			{Name: "a", Data: 1},
			{Name: "b", Data: 2, Opts: &bullmq.JobOptions{JobID: "bulk-existing"}},
		})
		if err != nil {
			t.Fatalf("AddBulk: %v", err)
		}
		requireAddStatus(t, "new bulk job", jobs[0], "", bullmq.AddJobStatusAdded)
		requireAddStatus(t, "bulk job with an existing id", jobs[1], "bulk-existing", bullmq.AddJobStatusDuplicated)

		// Deduplicated jobs (the row-by-row path on PostgreSQL).
		de := &bullmq.DeduplicationOptions{ID: "bulk-dedup"}
		jobs, err = q.AddBulk(ctx, []bullmq.JobSpec{
			{Name: "c", Data: 3, Opts: &bullmq.JobOptions{Deduplication: de}},
			{Name: "d", Data: 4, Opts: &bullmq.JobOptions{Deduplication: de}},
		})
		if err != nil {
			t.Fatalf("AddBulk with deduplication: %v", err)
		}
		requireAddStatus(t, "first deduplicated bulk job", jobs[0], "", bullmq.AddJobStatusAdded)
		requireAddStatus(t, "second deduplicated bulk job", jobs[1], jobs[0].ID, bullmq.AddJobStatusDeduplicated)
	})
}

func TestFlowAddReportsTheAddStatuses(t *testing.T) {
	forEachBackend(t, func(t *testing.T, be testBackend) {
		ctx := testContext(t)
		q := newTestQueue(t, be, nil)
		fp := newTestFlowProducer(t, be)

		tree, err := fp.Add(ctx, bullmq.FlowJob{
			Name: "parent", QueueName: q.Name(),
			Children: []bullmq.FlowJob{{Name: "child", QueueName: q.Name()}},
		}, nil)
		if err != nil {
			t.Fatalf("FlowProducer.Add: %v", err)
		}
		requireAddStatus(t, "flow parent", tree.Job, "", bullmq.AddJobStatusAdded)
		requireAddStatus(t, "flow child", tree.Children[0].Job, "", bullmq.AddJobStatusAdded)

		de := &bullmq.DeduplicationOptions{ID: "flow-dedup"}
		first, err := fp.Add(ctx, bullmq.FlowJob{Name: "root", QueueName: q.Name(), Opts: &bullmq.JobOptions{Deduplication: de}}, nil)
		if err != nil {
			t.Fatalf("FlowProducer.Add: %v", err)
		}
		requireAddStatus(t, "first deduplicated root", first.Job, "", bullmq.AddJobStatusAdded)
		second, err := fp.Add(ctx, bullmq.FlowJob{Name: "root", QueueName: q.Name(), Opts: &bullmq.JobOptions{Deduplication: de}}, nil)
		if err != nil {
			t.Fatalf("FlowProducer.Add: %v", err)
		}
		requireAddStatus(t, "second deduplicated root", second.Job, first.Job.ID, bullmq.AddJobStatusDeduplicated)
	})
}
