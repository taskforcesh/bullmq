package redisbackend

import (
	"errors"
	"testing"

	bullmq "github.com/taskforcesh/bullmq-go"
)

func TestParseAddReplyTreatsStringRepliesAsJobIDs(t *testing.T) {
	a := redisAdd{scriptName: "addStandardJob"}

	for _, id := range []string{"1", "custom", "-01", "-1", "0"} {
		got, err := a.parseReply([]any{id, "added"})
		if err != nil {
			t.Errorf("parseReply(%q) returned error: %v", id, err)
			continue
		}
		if got.ID != id || got.Status != bullmq.AddJobStatusAdded {
			t.Errorf("parseReply(%q) = %+v, want the same id, added", id, got)
		}
	}

	got, err := a.parseReply([]any{[]byte("-01"), []byte("added")})
	if err != nil || got.ID != "-01" {
		t.Errorf("parseReply([]byte(\"-01\")) = %+v, %v; want \"-01\", nil", got, err)
	}
}

func TestParseAddReplyReadsTheStatus(t *testing.T) {
	a := redisAdd{scriptName: "addStandardJob"}
	for _, status := range []bullmq.AddJobStatus{
		bullmq.AddJobStatusAdded, bullmq.AddJobStatusDeduplicated, bullmq.AddJobStatusDuplicated,
	} {
		got, err := a.parseReply([]any{"7", string(status)})
		if err != nil || got != (bullmq.AddJobResult{ID: "7", Status: status}) {
			t.Errorf("parseReply(7, %s) = %+v, %v", status, got, err)
		}
	}
}

func TestParseAddReplyTreatsNegativeIntegersAsStatusCodes(t *testing.T) {
	a := redisAdd{scriptName: "addStandardJob"}

	_, err := a.parseReply(int64(bullmq.ErrCodeJobNotExist))
	if !errors.Is(err, bullmq.ErrJobNotFound) {
		t.Errorf("parseReply(%d) error = %v, want ErrJobNotFound", bullmq.ErrCodeJobNotExist, err)
	}

	_, err = a.parseReply(int64(bullmq.ErrCodeParentJobNotExist))
	if !errors.Is(err, bullmq.ErrParentJobNotExist) {
		t.Errorf("parseReply(%d) error = %v, want ErrParentJobNotExist", bullmq.ErrCodeParentJobNotExist, err)
	}
}

func TestParseAddReplyRejectsUnexpectedReplies(t *testing.T) {
	a := redisAdd{scriptName: "addStandardJob"}
	for _, reply := range []any{nil, "1", []any{"1"}, []any{"1", "unknown"}, []any{"1", nil}} {
		if _, err := a.parseReply(reply); err == nil {
			t.Errorf("parseReply(%#v) succeeded, want an error", reply)
		}
	}
}
