package bullmq

import "testing"

func TestIsReservedJobID(t *testing.T) {
	cases := map[string]bool{
		"wait":                              true,
		"active":                            true,
		"priority":                          true,
		"metrics:completed:data":            true,
		"de:some:id":                        true,
		"dn:some:id":                        true,
		"repeat:tenant:task":                true,
		"repeat:scheduler-id:1700000000000": false,
		"user-wait":                         false,
		"WAIT":                              false,
		"some:other:id":                     false,
	}
	for id, want := range cases {
		if got := isReservedJobID(id); got != want {
			t.Errorf("isReservedJobID(%q) = %v, want %v", id, got, want)
		}
	}
}
