package bullmq

import (
	"context"
	"errors"
	"sync"
	"testing"
	"time"
)

type lockManagerHarness struct {
	m *lockManager

	mu     sync.Mutex
	events []Event
	errs   []error
}

func newLockManagerHarness(extend func(ctx context.Context, locks []JobLock) ([]string, error)) *lockManagerHarness {
	h := &lockManagerHarness{}
	h.m = newLockManager(time.Second, extend, func(ev Event) {
		h.mu.Lock()
		defer h.mu.Unlock()
		h.events = append(h.events, ev)
	}, func(err error) {
		h.mu.Lock()
		defer h.mu.Unlock()
		h.errs = append(h.errs, err)
	})
	return h
}

func (h *lockManagerHarness) eventsOf(typ EventType) []Event {
	h.mu.Lock()
	defer h.mu.Unlock()
	var out []Event
	for _, ev := range h.events {
		if ev.Type == typ {
			out = append(out, ev)
		}
	}
	return out
}

// trackRun registers a run of job id with token and returns its handle and the
// context of the run.
func trackRun(m *lockManager, id, token string) (*trackedJob, context.Context) {
	ctx, cancel := context.WithCancelCause(context.Background())
	return m.track(&Job{ID: id, token: token}, cancel), ctx
}

func TestLockManagerUntrackKeepsNewerRunOfTheSameJob(t *testing.T) {
	h := newLockManagerHarness(nil)

	first, firstCtx := trackRun(h.m, "1", "w:1")
	second, secondCtx := trackRun(h.m, "1", "w:2")
	if got := h.m.count(); got != 1 {
		t.Fatalf("count = %d, want 1: a job id has one tracked run", got)
	}

	// The first run finishing must not untrack the second.
	h.m.untrack(first)
	if got := h.m.count(); got != 1 {
		t.Fatalf("count = %d after the first run untracked itself, want 1", got)
	}

	// Cancelling by id reaches the tracked (newer) run only.
	if !h.m.cancelJob("1", ErrJobCancelled) {
		t.Fatal("cancelJob reported the job as not tracked")
	}
	if firstCtx.Err() != nil {
		t.Error("the replaced run was cancelled")
	}
	if secondCtx.Err() == nil {
		t.Error("the tracked run was not cancelled")
	}

	h.m.untrack(second)
	if got := h.m.count(); got != 0 {
		t.Fatalf("count = %d after the second run untracked itself, want 0", got)
	}
	if h.m.cancelJob("1", ErrJobCancelled) {
		t.Error("cancelJob reported an untracked job as tracked")
	}
}

func TestLockManagerCancelAll(t *testing.T) {
	h := newLockManagerHarness(nil)
	_, ctxA := trackRun(h.m, "a", "w:1")
	_, ctxB := trackRun(h.m, "b", "w:2")

	h.m.cancelAll(ErrJobCancelled)

	for name, ctx := range map[string]context.Context{"a": ctxA, "b": ctxB} {
		if !errors.Is(context.Cause(ctx), ErrJobCancelled) {
			t.Errorf("job %s: cause = %v, want ErrJobCancelled", name, context.Cause(ctx))
		}
	}
}

func TestLockManagerRenewReportsRenewedAndLostJobs(t *testing.T) {
	var calls [][]JobLock
	h := newLockManagerHarness(func(_ context.Context, locks []JobLock) ([]string, error) {
		calls = append(calls, locks)
		return []string{"lost"}, nil
	})
	_, keptCtx := trackRun(h.m, "kept", "w:1")
	_, lostCtx := trackRun(h.m, "lost", "w:2")
	// A job without a token holds no lock to renew.
	trackRun(h.m, "manual", "")

	h.m.renew(context.Background())

	if len(calls) != 1 || len(calls[0]) != 2 {
		t.Fatalf("extend calls = %v, want one call for the two jobs with a token", calls)
	}
	if keptCtx.Err() != nil {
		t.Error("the renewed job was cancelled")
	}
	if !errors.Is(context.Cause(lostCtx), ErrLockLost) {
		t.Errorf("lost job cause = %v, want ErrLockLost", context.Cause(lostCtx))
	}

	failed := h.eventsOf(EventLockRenewalFailed)
	if len(failed) != 1 || len(failed[0].JobIDs) != 1 || failed[0].JobIDs[0] != "lost" {
		t.Errorf("EventLockRenewalFailed = %+v, want [lost]", failed)
	}
	renewed := h.eventsOf(EventLocksRenewed)
	if len(renewed) != 1 || len(renewed[0].JobIDs) != 1 || renewed[0].JobIDs[0] != "kept" {
		t.Errorf("EventLocksRenewed = %+v, want [kept]", renewed)
	}
	if len(h.errs) != 1 || !errors.Is(h.errs[0], ErrLockLost) {
		t.Errorf("errors = %v, want one wrapping ErrLockLost", h.errs)
	}

	// A lost job is not renewed, nor reported, again.
	h.m.renew(context.Background())
	if len(calls) != 2 || len(calls[1]) != 1 || calls[1][0].JobID != "kept" {
		t.Fatalf("second extend call = %v, want only the job that is not lost", calls)
	}
	if got := len(h.eventsOf(EventLockRenewalFailed)); got != 1 {
		t.Errorf("EventLockRenewalFailed emitted %d times, want 1", got)
	}
}

func TestLockManagerRenewIgnoresFailureOfAReplacedRun(t *testing.T) {
	var h *lockManagerHarness
	var second *trackedJob
	var secondCtx context.Context
	h = newLockManagerHarness(func(_ context.Context, locks []JobLock) ([]string, error) {
		// While the renewal of the first run is in flight, the job is
		// picked up again and a second run is tracked; the first run's
		// renewal then fails.
		second, secondCtx = trackRun(h.m, "1", "w:2")
		return []string{"1"}, nil
	})
	first, firstCtx := trackRun(h.m, "1", "w:1")

	h.m.renew(context.Background())

	if secondCtx.Err() != nil {
		t.Errorf("the second run was cancelled: %v", context.Cause(secondCtx))
	}
	if firstCtx.Err() != nil {
		t.Errorf("the replaced first run was cancelled: %v", context.Cause(firstCtx))
	}
	if got := len(h.eventsOf(EventLockRenewalFailed)); got != 0 {
		t.Errorf("EventLockRenewalFailed emitted %d times for a replaced run, want 0", got)
	}
	if len(h.errs) != 0 {
		t.Errorf("errors = %v, want none", h.errs)
	}

	// The second run is still tracked, and renewed on the next tick.
	h.m.untrack(first)
	if got := h.m.count(); got != 1 {
		t.Fatalf("count = %d, want the second run to stay tracked", got)
	}
	h.m.untrack(second)
}

func TestLockManagerRenewKeepsJobsOnTransientError(t *testing.T) {
	boom := errors.New("boom")
	h := newLockManagerHarness(func(context.Context, []JobLock) ([]string, error) {
		return nil, boom
	})
	_, ctx := trackRun(h.m, "1", "w:1")

	if !h.m.renew(context.Background()) {
		t.Fatal("renew reported the context as done")
	}

	if ctx.Err() != nil {
		t.Errorf("the job was cancelled on a transient error: %v", context.Cause(ctx))
	}
	if len(h.errs) != 1 || !errors.Is(h.errs[0], boom) {
		t.Errorf("errors = %v, want [boom]", h.errs)
	}
	if got := len(h.eventsOf(EventLockRenewalFailed)); got != 0 {
		t.Errorf("EventLockRenewalFailed emitted %d times, want 0", got)
	}
}

func TestLockManagerRunRenewsEveryInterval(t *testing.T) {
	renewals := make(chan []JobLock, 8)
	h := newLockManagerHarness(func(_ context.Context, locks []JobLock) ([]string, error) {
		renewals <- locks
		return nil, nil
	})
	h.m.renewTime = 10 * time.Millisecond
	trackRun(h.m, "1", "w:1")

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		h.m.run(ctx)
	}()

	for i := 0; i < 2; i++ {
		select {
		case locks := <-renewals:
			if len(locks) != 1 || locks[0] != (JobLock{JobID: "1", Token: "w:1"}) {
				t.Fatalf("locks = %v, want the tracked run's job id and token", locks)
			}
		case <-time.After(2 * time.Second):
			t.Fatal("no renewal after 2s")
		}
	}

	cancel()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("run did not return once its context was cancelled")
	}
}
