package bullmq

import (
	"context"
	"strings"
	"sync"
)

// flowStubBackend is a Backend for FlowProducer unit tests: it records the
// flows handed to AddFlow instead of storing them. The methods it does not
// override panic through the nil embedded interface.
type flowStubBackend struct {
	Backend
	name  string
	state *flowStubState
}

type flowStubState struct {
	mu     sync.Mutex
	flows  [][]FlowEntry
	closed []string
	// results, when set, replaces the results AddFlow returns.
	results func(entries []FlowEntry) []AddJobResult
}

const flowStubPrefix = "stub:"

func newFlowStubFactory(state *flowStubState) BackendFactory {
	return func(name string, _ BackendOptions) (Backend, error) {
		return &flowStubBackend{name: name, state: state}, nil
	}
}

func (b *flowStubBackend) QueueName() string { return b.name }

func (b *flowStubBackend) QualifiedName() string { return flowStubPrefix + b.name }

func (b *flowStubBackend) ResolveParent(parent *ParentOptions) (*ParentKeys, string, error) {
	queueKey := flowStubPrefix + strings.TrimPrefix(parent.Queue, flowStubPrefix)
	return &ParentKeys{ID: parent.ID, QueueKey: queueKey}, queueKey + ":" + parent.ID, nil
}

func (b *flowStubBackend) ForQueue(name string) (Backend, error) {
	return &flowStubBackend{name: strings.TrimPrefix(name, flowStubPrefix), state: b.state}, nil
}

func (b *flowStubBackend) AddFlow(_ context.Context, entries []FlowEntry) ([]AddJobResult, error) {
	b.state.mu.Lock()
	defer b.state.mu.Unlock()
	b.state.flows = append(b.state.flows, entries)
	if b.state.results != nil {
		return b.state.results(entries), nil
	}
	results := make([]AddJobResult, len(entries))
	for i, e := range entries {
		results[i] = AddJobResult{ID: e.JobID, Status: AddJobStatusAdded}
	}
	return results, nil
}

func (b *flowStubBackend) Close() error {
	b.state.mu.Lock()
	defer b.state.mu.Unlock()
	b.state.closed = append(b.state.closed, b.name)
	return nil
}
