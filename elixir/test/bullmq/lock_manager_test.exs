defmodule BullMQ.LockManagerTest do
  use ExUnit.Case, async: true

  alias BullMQ.LockManager

  # A long lock duration keeps the renewal timer from firing, so these tests
  # exercise the tracking state without touching Redis.
  defp start_manager do
    {:ok, manager} =
      LockManager.start_link(
        connection: :unused,
        keys: %{name: "lock-manager-test", prefix: "bull"},
        lock_duration: 600_000
      )

    on_exit(fn -> LockManager.stop(manager) end)
    manager
  end

  describe "untrack_job/3" do
    test "removes a tracked job when called without a token" do
      manager = start_manager()

      LockManager.track_job(manager, "job-1", "token-1")
      assert LockManager.get_active_job_count(manager) == 1

      LockManager.untrack_job(manager, "job-1")
      assert LockManager.get_active_job_count(manager) == 0
    end

    test "keeps a newer run of the same job when an earlier run untracks with its own token" do
      manager = start_manager()

      LockManager.track_job(manager, "job-1", "token-1")
      LockManager.track_job(manager, "job-1", "token-2")
      assert LockManager.get_active_job_count(manager) == 1

      LockManager.untrack_job(manager, "job-1", "token-1")
      assert LockManager.is_tracked?(manager, "job-1")
      assert LockManager.get_active_job_count(manager) == 1

      LockManager.untrack_job(manager, "job-1", "token-2")
      refute LockManager.is_tracked?(manager, "job-1")
    end

    test "ignores jobs that are not tracked" do
      manager = start_manager()

      LockManager.untrack_job(manager, "unknown", "token-1")
      assert LockManager.get_active_job_count(manager) == 0
    end
  end
end
