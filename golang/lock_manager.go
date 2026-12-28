package bullmq

import (
	"context"
	"fmt"
	"slices"
	"sync"
	"time"
)

// lockManager keeps track of the jobs a worker is processing and renews their
// locks, as the LockManager of the Node.js worker does. It also lets the
// worker cancel the jobs it tracks.
//
// A job id can have two runs on one worker: when a run loses its lock while
// its processor is still going, the stalled check moves the job back to wait
// and another slot picks it up. The manager tracks the newest run under the
// job id, and a run only ever untracks itself (see untrack), so an older run
// that finishes later cannot stop the renewal of the newer one.
type lockManager struct {
	// renewTime is the interval between two renewals.
	renewTime time.Duration
	// extend renews the given locks with one backend call and returns the
	// ids whose lock could not be renewed (missing or owned by another
	// token).
	extend    func(ctx context.Context, locks []JobLock) ([]string, error)
	emit      func(Event)
	emitError func(error)

	mu      sync.Mutex
	tracked map[string]*trackedJob
}

// trackedJob is one run of a job registered with a lockManager.
type trackedJob struct {
	job *Job
	// cancel cancels the job's context with a cause: ErrLockLost, or a
	// cancelledError for Worker.CancelJob.
	cancel context.CancelCauseFunc
	// lockLost is set once the job's lock could not be renewed. It is
	// guarded by lockManager.mu and keeps the run out of later renewal
	// snapshots, so a processor that is slow to honor cancellation cannot
	// produce a lock event on every tick.
	lockLost bool
}

func newLockManager(
	renewTime time.Duration,
	extend func(ctx context.Context, locks []JobLock) ([]string, error),
	emit func(Event),
	emitError func(error),
) *lockManager {
	return &lockManager{
		renewTime: renewTime,
		extend:    extend,
		emit:      emit,
		emitError: emitError,
		tracked:   make(map[string]*trackedJob),
	}
}

// track registers a run of job, replacing an earlier run of the same job, and
// returns the handle to pass to untrack once the run is over. cancel cancels
// the job's context.
func (m *lockManager) track(job *Job, cancel context.CancelCauseFunc) *trackedJob {
	t := &trackedJob{job: job, cancel: cancel}
	m.mu.Lock()
	m.tracked[job.ID] = t
	m.mu.Unlock()
	return t
}

// untrack stops tracking the run t. A newer run of the same job that replaced
// it stays tracked.
func (m *lockManager) untrack(t *trackedJob) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if current, ok := m.tracked[t.job.ID]; ok && current == t {
		delete(m.tracked, t.job.ID)
	}
}

// count returns how many jobs are tracked.
func (m *lockManager) count() int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return len(m.tracked)
}

// cancelJob cancels the context of the tracked run of jobID with cause. It
// reports whether the job was tracked.
func (m *lockManager) cancelJob(jobID string, cause error) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	t, ok := m.tracked[jobID]
	if ok {
		t.cancel(cause)
	}
	return ok
}

// cancelAll cancels the context of every tracked job with cause.
func (m *lockManager) cancelAll(cause error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, t := range m.tracked {
		t.cancel(cause)
	}
}

// run periodically extends the locks of all tracked jobs until ctx is done.
//
// All locks are renewed with a single extend call per tick, so the time spent
// renewing does not grow with the number of tracked jobs, and each call is
// bounded by the renewal interval so a slow Redis cannot delay the next tick
// past it.
func (m *lockManager) run(ctx context.Context) {
	ticker := time.NewTicker(m.renewTime)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		if !m.renew(ctx) {
			return
		}
	}
}

// renew extends the locks of the tracked jobs once and reports the outcome.
// It reports false when ctx is done.
func (m *lockManager) renew(ctx context.Context) bool {
	m.mu.Lock()
	snapshot := make([]*trackedJob, 0, len(m.tracked))
	for _, t := range m.tracked {
		// A job without a token holds no lock to renew, and one whose
		// lock was already lost has nothing left to renew either.
		if t.job.token != "" && !t.lockLost {
			snapshot = append(snapshot, t)
		}
	}
	m.mu.Unlock()

	if len(snapshot) == 0 {
		return true
	}

	locks := make([]JobLock, 0, len(snapshot))
	for _, t := range snapshot {
		locks = append(locks, JobLock{JobID: t.job.ID, Token: t.job.token})
	}
	callCtx, cancel := context.WithTimeout(ctx, m.renewTime)
	failed, err := m.extend(callCtx, locks)
	cancel()
	if err != nil {
		if ctx.Err() != nil {
			return false
		}
		// Transient error (e.g. network blip or timeout): keep the jobs
		// running and just report it; the next tick retries.
		m.emitError(err)
		return true
	}

	var lost []string
	for _, id := range failed {
		m.mu.Lock()
		current, ok := m.tracked[id]
		// Skip jobs that finished, or were replaced by a newer run, since the
		// snapshot, and those already reported as lock-lost: the failure
		// belongs to the run whose token was sent, not to its successor.
		if ok && current.lockLost {
			ok = false
		}
		if ok {
			ok = slices.Contains(snapshot, current)
		}
		if ok {
			current.lockLost = true
		}
		m.mu.Unlock()
		if !ok {
			continue
		}
		// The lock is gone: another worker may own the job now, so stop
		// processing it locally.
		current.cancel(ErrLockLost)
		lost = append(lost, id)
	}
	if len(lost) > 0 {
		m.emit(Event{Type: EventLockRenewalFailed, JobIDs: lost})
		for _, id := range lost {
			m.emitError(fmt.Errorf("bullmq: could not renew the lock of job %s: %w", id, ErrLockLost))
		}
	}
	if renewed := renewedIDs(snapshot, failed); len(renewed) > 0 {
		m.emit(Event{Type: EventLocksRenewed, JobIDs: renewed})
	}
	return true
}

// renewedIDs returns the ids of the snapshot jobs that are not in failed.
func renewedIDs(snapshot []*trackedJob, failed []string) []string {
	ids := make([]string, 0, len(snapshot))
	for _, t := range snapshot {
		if !slices.Contains(failed, t.job.ID) {
			ids = append(ids, t.job.ID)
		}
	}
	return ids
}
