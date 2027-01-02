package bullmq

import (
	"context"
	"testing"
)

// addStatusStub is a Backend that answers AddJob and AddJobs with canned
// results, to check that the queue hands them back on the jobs.
type addStatusStub struct {
	stubBackend
	results []AddJobResult
}

func (s *addStatusStub) AddJob(context.Context, NewJob) (AddJobResult, error) {
	return s.results[0], nil
}

func (s *addStatusStub) AddJobs(_ context.Context, jobs []NewJob) ([]AddJobResult, error) {
	return s.results[:len(jobs)], nil
}

func TestQueueAddReportsTheBackendAddStatus(t *testing.T) {
	ctx := context.Background()
	for _, want := range []AddJobResult{
		{ID: "1", Status: AddJobStatusAdded},
		{ID: "existing", Status: AddJobStatusDeduplicated},
		{ID: "custom", Status: AddJobStatusDuplicated},
	} {
		q := &Queue{backend: &addStatusStub{results: []AddJobResult{want}}}
		job, err := q.Add(ctx, "n", nil, nil)
		if err != nil {
			t.Fatalf("Add: %v", err)
		}
		if job.ID != want.ID || job.AddStatus != want.Status {
			t.Errorf("Add = %q %q, want %q %q", job.ID, job.AddStatus, want.ID, want.Status)
		}
	}
}

func TestQueueAddBulkReportsTheBackendAddStatuses(t *testing.T) {
	want := []AddJobResult{
		{ID: "1", Status: AddJobStatusAdded},
		{ID: "existing", Status: AddJobStatusDeduplicated},
		{ID: "custom", Status: AddJobStatusDuplicated},
	}
	q := &Queue{backend: &addStatusStub{results: want}}
	jobs, err := q.AddBulk(context.Background(), []JobSpec{{Name: "a"}, {Name: "b"}, {Name: "c"}})
	if err != nil {
		t.Fatalf("AddBulk: %v", err)
	}
	for i, job := range jobs {
		if job.ID != want[i].ID || job.AddStatus != want[i].Status {
			t.Errorf("job %d = %q %q, want %q %q", i, job.ID, job.AddStatus, want[i].ID, want[i].Status)
		}
	}
}
