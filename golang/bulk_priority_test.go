package bullmq_test

import (
	"context"
	"testing"

	bullmq "github.com/taskforcesh/bullmq-go"
)

func TestQueuePromoteJobsKeepsPriority(t *testing.T) {
	forEachBackend(t, testQueuePromoteJobsKeepsPriority)
}

func testQueuePromoteJobsKeepsPriority(t *testing.T, be testBackend) {
	ctx := context.Background()
	q := newTestQueue(t, be, nil)

	delay, priority := int64(60_000), int64(10)
	prioritized, err := q.Add(ctx, "prioritized", nil, &bullmq.JobOptions{Delay: &delay, Priority: &priority})
	if err != nil {
		t.Fatalf("Add: %v", err)
	}
	standard, err := q.Add(ctx, "standard", nil, &bullmq.JobOptions{Delay: &delay})
	if err != nil {
		t.Fatalf("Add: %v", err)
	}

	if err := q.PromoteJobs(ctx, 100); err != nil {
		t.Fatalf("PromoteJobs: %v", err)
	}
	requireState(t, ctx, q, prioritized.ID, bullmq.StatePrioritized)
	requireState(t, ctx, q, standard.ID, bullmq.StateWaiting)
}
