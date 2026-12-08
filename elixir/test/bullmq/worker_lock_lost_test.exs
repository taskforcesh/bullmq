defmodule BullMQ.WorkerLockLostTest do
  use ExUnit.Case, async: true

  alias BullMQ.{Job, Worker}

  # The test process stands in for the autonomous worker process that owns the
  # job, so the messages the coordinator sends to it can be asserted on.
  defp state_for(job_token, cancel_token) do
    job = %Job{id: "job-1", name: "test", data: %{}, queue_name: "q", token: job_token}

    %Worker{
      active_jobs: %{"job-1" => {job, self()}},
      cancellation_tokens: %{"job-1" => {cancel_token, self()}},
      max_stalled_count: 1
    }
  end

  describe "{:cancel_jobs_lock_lost, lost}" do
    test "cancels the run that lost its lock" do
      cancel_token = make_ref()
      state = state_for("slot:2", cancel_token)

      assert {:noreply, ^state} =
               Worker.handle_info({:cancel_jobs_lock_lost, [{"job-1", "slot:2"}]}, state)

      assert_received {:cancel, ^cancel_token, {:lock_lost, "job-1"}}
      assert_received {:job_lock_lost, "job-1"}
    end

    test "ignores a failed renewal from an earlier run that was replaced by a newer one" do
      state = state_for("slot:2", make_ref())

      assert {:noreply, ^state} =
               Worker.handle_info({:cancel_jobs_lock_lost, [{"job-1", "slot:1"}]}, state)

      refute_received {:cancel, _, _}
      refute_received {:job_lock_lost, _}
    end

    test "ignores a failed renewal for a job that is no longer active" do
      state = %Worker{max_stalled_count: 1}

      assert {:noreply, ^state} =
               Worker.handle_info({:cancel_jobs_lock_lost, [{"job-1", "slot:1"}]}, state)

      refute_received {:job_lock_lost, _}
    end

    test "still reports every failed renewal to on_lock_renewal_failed" do
      test_pid = self()
      state = %{state_for("slot:2", nil) | on_lock_renewal_failed: &send(test_pid, {:failed, &1})}

      Worker.handle_info({:cancel_jobs_lock_lost, [{"job-1", "slot:1"}]}, state)

      assert_received {:failed, ["job-1"]}
    end
  end
end
