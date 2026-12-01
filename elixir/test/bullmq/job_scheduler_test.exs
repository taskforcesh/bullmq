defmodule BullMQ.JobSchedulerTest do
  use ExUnit.Case, async: false

  alias BullMQ.JobScheduler

  defmodule CustomBackend do
    defstruct [:name]
    def new(name, _opts), do: %__MODULE__{name: name}
    def add_job_scheduler(_b, _id, _next, _opts), do: {:ok, %{custom: 1}}
  end

  defmodule ErrorBackend do
    defstruct [:name]
    def new(name, _opts), do: %__MODULE__{name: name}
    def add_job_scheduler(_b, _id, _next, _opts), do: {:error, :boom}
  end

  defmodule KnownShapeBackend do
    defstruct [:name]
    def new(name, _opts), do: %__MODULE__{name: name}
    def add_job_scheduler(_b, _id, _next, _opts), do: {:ok, ["job_123", "100"]}
  end

  defp with_backend(mod, fun) do
    Application.put_env(:bullmq, :backend, mod)
    on_exit(fn -> Application.delete_env(:bullmq, :backend) end)
    fun.()
  end

  test "custom backend success shape passes through unwrapped" do
    with_backend(CustomBackend, fn ->
      assert {:ok, %{custom: 1}} =
               JobScheduler.upsert(nil, "q", "sched-1", %{every: 60_000}, "job", %{},
                 prefix: "t"
               )
    end)
  end

  test "backend error passes through unwrapped" do
    with_backend(ErrorBackend, fn ->
      assert {:error, :boom} =
               JobScheduler.upsert(nil, "q", "sched-1", %{every: 60_000}, "job", %{},
                 prefix: "t"
               )
    end)
  end

  test "known [job_id, delay] shape still maps to a Job struct" do
    with_backend(KnownShapeBackend, fn ->
      assert {:ok, %BullMQ.Job{id: "job_123", delay: 100}} =
               JobScheduler.upsert(nil, "q", "sched-1", %{every: 60_000}, "job", %{},
                 prefix: "t"
               )
    end)
  end
end
