defmodule BullMQ.FlowProducer do
  @moduledoc """
  Create job flows with parent-child dependencies.

  The FlowProducer allows you to create complex job hierarchies where parent
  jobs wait for their children to complete before being processed.

  All flow operations are atomic - either all jobs in a flow are added, or none are.
  This is achieved using Redis MULTI/EXEC transactions.

  ## Usage

      # Create a flow with parent and children
      {:ok, flow} = BullMQ.FlowProducer.add(%{
        name: "process_order",
        queue_name: "orders",
        data: %{order_id: 123},
        children: [
          %{name: "validate", queue_name: "validation", data: %{order_id: 123}},
          %{name: "check_inventory", queue_name: "inventory", data: %{order_id: 123}},
          %{name: "process_payment", queue_name: "payments", data: %{order_id: 123}}
        ]
      }, connection: :redis)

      # The parent job will be processed only after all children complete

  ## Flow Structure

  A flow is defined as a tree of jobs:

      %{
        name: "parent_job",
        queue_name: "main_queue",
        data: %{...},
        opts: %{...},
        children: [
          %{name: "child1", queue_name: "queue1", data: %{...}},
          %{
            name: "child2",
            queue_name: "queue2",
            data: %{...},
            children: [
              %{name: "grandchild", queue_name: "queue3", data: %{...}}
            ]
          }
        ]
      }

  ## Accessing Child Results

  When a parent job is processed, use methods on `BullMQ.Job` to access children:

      def process(%Job{} = job) do
        # Get children results
        {:ok, children_values} = BullMQ.Job.get_children_values(job)

        # Get ignored failures (when using ignore_dependency_on_failure)
        {:ok, ignored} = BullMQ.Job.get_ignored_children_failures(job)

        # Get pending dependencies
        {:ok, deps} = BullMQ.Job.get_dependencies(job)

        {:ok, process_with_children(job.data, children_values)}
      end

  ## Failure Handling

  By default, if a child fails, the parent will also fail. You can control
  this behavior with options:

    * `:fail_parent_on_failure` - A failed child fails the parent
    * `:continue_parent_on_failure` - A failed child lets the parent be processed
    * `:ignore_dependency_on_failure` - Ignore the failed child (recorded in
      `BullMQ.Job.get_ignored_children_failures/1`) and continue
    * `:remove_dependency_on_failure` - Remove the failed child from the
      parent's dependencies and continue

  ## Reading a Flow

  Use `get_flow/2` to read a job and its children back as a tree.

  """

  alias BullMQ.{Backend, Job, Keys}

  require Logger

  @type flow_node :: %{
          required(:name) => String.t(),
          required(:queue_name) => String.t(),
          optional(:data) => term(),
          optional(:opts) => map(),
          optional(:children) => [flow_node()]
        }

  @type flow_result :: %{
          job: Job.t(),
          children: [flow_result()]
        }

  @doc """
  Adds a job flow to the queue atomically.

  Creates the entire job hierarchy, with children being processed before
  their parent. The entire flow is added atomically using Redis MULTI/EXEC -
  either all jobs are added or none are.

  ## Parameters

    * `flow` - Flow definition (see module docs)
    * `opts` - Connection and other options

  ## Options

    * `:connection` - Redis connection (required)
    * `:prefix` - Queue prefix (default: "bull")

  ## Returns

  Returns `{:ok, flow_result}` with the created job hierarchy. Every job in
  the tree carries its `:add_status` (`:added`, `:deduplicated` or
  `:duplicated`, see `t:BullMQ.Job.add_status/0`).
  """
  @spec add(flow_node(), keyword()) :: {:ok, flow_result()} | {:error, term()}
  def add(flow, opts \\ []) do
    conn = Keyword.fetch!(opts, :connection)
    prefix = Keyword.get(opts, :prefix, "bull")

    backend =
      Backend.create("",
        connection: conn,
        prefix: prefix,
        backend: Keyword.get(opts, :backend)
      )

    # Build all commands and job tree structure without executing
    case build_flow_commands(flow, nil, prefix, [], backend) do
      {:ok, commands, job_tree, release_commands, job_count} ->
        # Execute the whole flow atomically through the backend.
        # Release checks are appended after all insert commands so they run only
        # once the entire flow is already present in Redis.
        release_commands = deduplicate_release_commands(release_commands)

        case Backend.add_flow(backend, commands ++ release_commands) do
          {:ok, results} ->
            job_results = Enum.take(results, job_count)
            errors = Enum.filter(results, &match?({:error, _}, &1))

            if Enum.empty?(errors) do
              # Extract job IDs from results and populate the job tree
              job_ids = Enum.map(job_results, &add_result_to_id_status/1)
              populated_tree = populate_job_ids(job_tree, job_ids, conn, prefix, backend.__struct__)
              {:ok, populated_tree}
            else
              {:error, {:transaction_failed, errors}}
            end

          {:error, reason} ->
            {:error, reason}
        end

      {:error, _} = error ->
        error
    end
  end

  @doc """
  Adds multiple job flows atomically.

  All flows are added in a single transaction - either all succeed or none do.
  This matches the Node.js FlowProducer.addBulk behavior.

  ## Examples

      flows = [
        %{name: "job1", queue_name: "q1", data: %{}, children: [...]},
        %{name: "job2", queue_name: "q2", data: %{}, children: [...]}
      ]

      {:ok, results} = BullMQ.FlowProducer.add_bulk(flows, connection: :redis)
  """
  @spec add_bulk([flow_node()], keyword()) :: {:ok, [flow_result()]} | {:error, term()}
  def add_bulk(flows, opts \\ []) do
    conn = Keyword.fetch!(opts, :connection)
    prefix = Keyword.get(opts, :prefix, "bull")

    backend =
      Backend.create("",
        connection: conn,
        prefix: prefix,
        backend: Keyword.get(opts, :backend)
      )

    # Build all commands for all flows. Release checks are appended at the end
    # of the complete batch so the result list keeps job ids in the same order as
    # the sequencing used by the Node.js FlowProducer.addBulk path.
    {all_commands, all_release_commands, queued, errors, _running_index} =
      Enum.reduce(flows, {[], [], [], [], 0}, fn flow,
                                                 {cmds_acc, release_acc, queued_acc, errs_acc,
                                                  idx_acc} ->
        case build_flow_commands(flow, nil, prefix, [], backend) do
          {:ok, commands, job_tree, release_commands, job_count} ->
            {cmds_acc ++ commands, release_acc ++ release_commands,
             queued_acc ++ [{job_tree, idx_acc, job_count}], errs_acc, idx_acc + job_count}

          {:error, _} = error ->
            {cmds_acc, release_acc, queued_acc, errs_acc ++ [error], idx_acc}
        end
      end)

    all_commands = all_commands ++ deduplicate_release_commands(all_release_commands)

    if not Enum.empty?(errors) do
      {:error, {:build_failed, errors}}
    else
      # Execute all commands atomically through the backend
      case Backend.add_flow(backend, all_commands) do
        {:ok, results} ->
          errors = Enum.filter(results, &match?({:error, _}, &1))

          if Enum.empty?(errors) do
            populated_trees =
              Enum.reduce(queued, {[], results}, fn {tree, root_index, job_count},
                                                    {acc, remaining_results} ->
                root_results = Enum.take(Enum.drop(remaining_results, root_index), job_count)
                job_ids = Enum.map(root_results, &add_result_to_id_status/1)
                populated = populate_job_ids(tree, job_ids, conn, prefix, backend.__struct__)
                {acc ++ [populated], remaining_results}
              end)
              |> elem(0)

            {:ok, populated_trees}
          else
            {:error, {:transaction_failed, errors}}
          end

        {:error, reason} ->
          {:error, reason}
      end
    end
  end

  @doc """
  Gets a flow tree: a job and, recursively, its children.

  This is the Elixir version of Node.js `flowProducer.getFlow(opts)`. It reads
  the root job and its dependencies (processed, pending, failed and ignored
  children) and walks down the tree, returning the same structure as `add/2`:

      %{job: %BullMQ.Job{}, children: [%{job: %BullMQ.Job{}, children: [...]}, ...]}

  Children are ordered as in Node.js: processed first, then pending
  (unprocessed), failed and ignored ones. Children whose job no longer exists
  are left out.

  ## Node options

  The first argument identifies the root node (map or keyword list):

    * `:id` - Root job id (required)
    * `:queue_name` - Root job queue name (required)
    * `:prefix` - Root job prefix (defaults to the `:prefix` option, then `"bull"`)
    * `:depth` - Maximum number of levels to visit (default: `10`). A depth of
      `1` returns only the root job.
    * `:max_children` - Maximum children fetched **per dependency type**
      (processed, unprocessed, failed, ignored) on every node (default: `20`).
      As in Node.js this is the `COUNT` hint given to `HSCAN`/`SSCAN`, so
      Redis may occasionally return a few more.

  ## Options

    * `:connection` - Redis connection (required)
    * `:prefix` - Default prefix (default: `"bull"`)
    * `:backend` - Backend module (defaults to the configured backend)

  ## Returns

    * `{:ok, flow_result}` - The job tree
    * `{:ok, nil}` - The root job does not exist
    * `{:error, reason}` - A datastore error

  ## Examples

      {:ok, tree} =
        BullMQ.FlowProducer.get_flow(%{id: parent.id, queue_name: "orders"},
          connection: :redis
        )

      tree.job.name
      #=> "process_order"
      Enum.map(tree.children, & &1.job.name)
      #=> ["validate", "check_inventory", "process_payment"]

      # Only the root and its direct children, at most 5 of each type
      {:ok, tree} =
        BullMQ.FlowProducer.get_flow(
          %{id: parent.id, queue_name: "orders", depth: 2, max_children: 5},
          connection: :redis
        )
  """
  @spec get_flow(map() | keyword(), keyword()) :: {:ok, flow_result() | nil} | {:error, term()}
  def get_flow(node, opts \\ []) do
    node = Map.new(node)
    conn = Keyword.fetch!(opts, :connection)

    id = Map.get(node, :id) || raise ArgumentError, "get_flow/2 requires an :id"

    queue_name =
      Map.get(node, :queue_name) || Map.get(node, :queue) ||
        raise ArgumentError, "get_flow/2 requires a :queue_name"

    prefix = Map.get(node, :prefix) || Keyword.get(opts, :prefix, "bull")
    depth = Map.get(node, :depth, 10)
    max_children = Map.get(node, :max_children, 20)

    backend =
      Backend.create(queue_name,
        connection: conn,
        prefix: prefix,
        backend: Keyword.get(opts, :backend),
        owns_connection: false
      )

    get_node(backend, to_string(id), queue_name, prefix, depth, max_children)
  catch
    {:get_flow_error, reason} -> {:error, reason}
  end

  # Mirrors `getNode` in the Node.js FlowProducer.
  defp get_node(backend, id, queue_name, prefix, depth, max_children) do
    node_backend = Backend.for_queue(backend, queue_name, prefix)

    case Backend.get_job_data(node_backend, id) do
      {:ok, data} when is_map(data) and map_size(data) > 0 ->
        job =
          Job.from_redis(id, queue_name, data,
            prefix: prefix,
            connection: node_backend.connection,
            backend: node_backend.__struct__
          )

        new_depth = depth - 1

        children =
          if new_depth > 0 do
            node_backend
            |> children_keys(id, max_children)
            |> Enum.map(fn key ->
              %{prefix: child_prefix, queue_name: child_queue, id: child_id} =
                Backend.parse_node_key(node_backend, key)

              child_prefix = if child_prefix == "", do: prefix, else: child_prefix

              {:ok, child} =
                get_node(backend, child_id, child_queue, child_prefix, new_depth, max_children)

              child
            end)
            |> Enum.reject(&is_nil/1)
          else
            []
          end

        {:ok, %{job: job, children: children}}

      {:ok, _} ->
        {:ok, nil}

      {:error, reason} ->
        throw({:get_flow_error, reason})
    end
  end

  # Child keys in the same order as Node.js:
  # processed, unprocessed, failed, ignored.
  defp children_keys(backend, id, max_children) do
    case Backend.get_dependencies_page(backend, id, max_children) do
      {:ok, deps} ->
        Enum.map(deps.processed, &elem(&1, 0)) ++
          deps.unprocessed ++ deps.failed ++ Enum.map(deps.ignored, &elem(&1, 0))

      {:error, reason} ->
        throw({:get_flow_error, reason})
    end
  end

  # Private functions - Command Building Phase

  # Builds all commands for a flow without executing them.
  # Returns {:ok, commands, job_tree_template} where job_tree_template
  # has placeholder IDs that will be populated after execution.
  defp build_flow_commands(flow, parent_info, prefix, commands_acc, backend) do
    # Support both queue_name (preferred) and queue (for backward compat)
    queue_name = Map.get(flow, :queue_name) || Map.get(flow, :queue)

    unless queue_name do
      throw({:error, {:missing_queue, "Flow node must have :queue_name or :queue"}})
    end

    name = Map.get(flow, :name)

    unless name do
      throw({:error, {:missing_name, "Flow node must have :name"}})
    end

    data = Map.get(flow, :data, %{})
    opts = Map.get(flow, :opts, %{}) |> normalize_opts()
    children = Map.get(flow, :children, [])
    validate_deferred_child_deduplication!(opts, parent_info)

    # Generate job ID (like Node.js uses UUID)
    job_id = Map.get(opts, :job_id) || generate_id()

    ctx = Keys.new(queue_name, prefix: prefix)
    timestamp = System.system_time(:millisecond)

    # Build the queue key for this job
    queue_key = "#{prefix}:#{queue_name}"

    if Enum.empty?(children) do
      # Leaf node - add as standard job
      case build_leaf_node_command(
             ctx,
             queue_name,
             name,
             data,
             opts,
             job_id,
             timestamp,
             parent_info,
             prefix,
             commands_acc,
             backend
           ) do
        {:ok, cmd_list, job_template} ->
          {:ok, cmd_list, job_template, [], 1}
      end
    else
      # Parent node - add parent first, then children, then validate the parent
      # once the whole subtree is present.
      case build_parent_node_commands(
             ctx,
             queue_name,
             queue_key,
             name,
             data,
             opts,
             job_id,
             timestamp,
             parent_info,
             prefix,
             children,
             commands_acc,
             backend
           ) do
        {:ok, cmd_list, job_template, release_commands, job_count} ->
          {:ok, cmd_list, job_template, release_commands, job_count}
      end
    end
  catch
    {:error, _} = error -> error
  end

  defp build_leaf_node_command(
         ctx,
         queue_name,
         name,
         data,
         opts,
         job_id,
         timestamp,
         parent_info,
         prefix,
         commands_acc,
         backend
       ) do
    job = build_job_map(job_id, name, data, queue_name, opts, timestamp, parent_info)
    encoded_opts = Job.encode_add_opts(opts) |> Map.put(:defer_parent_release, true)

    node_backend = Backend.for_queue(backend, ctx.name, ctx.prefix)
    {:ok, cmd} = Backend.build_add_standard_command(node_backend, job, encoded_opts)

    job_template = %{
      # Will be populated after execution
      id: nil,
      name: name,
      data: data,
      queue_name: queue_name,
      opts: opts,
      prefix: prefix,
      timestamp: timestamp,
      parent: build_parent_from_info(parent_info),
      parent_key: build_parent_key_from_info(parent_info),
      children: []
    }

    {:ok, commands_acc ++ [cmd], job_template}
  end

  defp build_parent_node_commands(
         ctx,
         queue_name,
         queue_key,
         name,
         data,
         opts,
         job_id,
         timestamp,
         parent_info,
         prefix,
         children,
         commands_acc,
         backend
       ) do
    job = build_job_map(job_id, name, data, queue_name, opts, timestamp, parent_info)
    encoded_opts = Job.encode_add_opts(opts) |> Map.put(:defer_parent_release, true)

    node_backend = Backend.for_queue(backend, ctx.name, ctx.prefix)
    {:ok, cmd} = Backend.build_add_parent_command(node_backend, job, encoded_opts)

    # Build parent info for children
    parent_key = "#{queue_key}:#{job_id}"

    parent_info_for_children = %{
      id: job_id,
      queue: queue_name,
      queue_key: queue_key,
      key: parent_key,
      prefix: prefix
    }

    # Build commands for all children recursively.
    {children_commands, children_templates, child_release_commands, child_count} =
      Enum.reduce(children, {[], [], [], 0}, fn child, {cmds, templates, release_cmds, count_acc} ->
        case build_flow_commands(child, parent_info_for_children, prefix, [], backend) do
          {:ok, child_cmds, child_template, child_release_cmds, child_count} ->
            {cmds ++ child_cmds, templates ++ [child_template], release_cmds ++ child_release_cmds,
             count_acc + child_count}

          {:error, _} = error ->
            throw(error)
        end
      end)

    job_template = %{
      # Will be populated after execution
      id: nil,
      name: name,
      data: data,
      queue_name: queue_name,
      opts: opts,
      prefix: prefix,
      timestamp: timestamp,
      parent: build_parent_from_info(parent_info),
      parent_key: build_parent_key_from_info(parent_info),
      children: children_templates
    }

    # Parent command comes first, then all children commands. The final
    # validation step is Redis-specific: PostgreSQL handles the parent release
    # within its `add_flow` SQL function once the whole tree has been inserted.
    release_commands =
      if redis_backend?(backend) do
        {:ok, release_cmd} =
          BullMQ.Scripts.build_release_parent_if_no_pending_dependencies_command(
            parent_key,
            queue_key,
            job_id
          )

        child_release_commands ++ [release_cmd]
      else
        child_release_commands
      end

    {:ok, commands_acc ++ [cmd] ++ children_commands, job_template, release_commands,
     1 + child_count}
  end

  defp redis_backend?(%{__struct__: BullMQ.Backends.Redis}), do: true
  defp redis_backend?(_), do: false

  defp deduplicate_release_commands(commands) do
    Enum.uniq_by(commands, &Enum.at(&1, 3))
  end

  defp validate_deferred_child_deduplication!(opts, parent_info) do
    deduplication = Map.get(opts, :deduplication) || Map.get(opts, :de) || %{}

    keep_last_if_active =
      Map.get(deduplication, :keep_last_if_active) ||
        Map.get(deduplication, :keepLastIfActive) ||
        Map.get(deduplication, "keepLastIfActive")

    if (parent_info || Map.get(opts, :parent)) && keep_last_if_active do
      throw(
        {:error,
         {:unsupported_option,
          "keepLastIfActive deduplication is not supported for flow nodes with a parent"}}
      )
    end
  end

  defp build_job_map(job_id, name, data, queue_name, opts, timestamp, parent_info) do
    %{
      id: job_id,
      name: name,
      data: data,
      queue_name: queue_name,
      opts: opts,
      timestamp: timestamp,
      parent: build_parent_from_info(parent_info)
    }
  end

  # Populates job IDs in the tree template after transaction execution
  defp populate_job_ids(tree_template, job_ids, conn, prefix, backend_module) do
    {populated, _remaining_ids} =
      do_populate_job_ids(tree_template, job_ids, conn, prefix, backend_module)

    populated
  end

  defp do_populate_job_ids(template, [{job_id, status} | rest_ids], conn, prefix, backend_module) do
    job = %Job{
      id: job_id,
      add_status: status,
      name: template.name,
      data: template.data,
      queue_name: template.queue_name,
      opts: template.opts,
      prefix: prefix,
      timestamp: template.timestamp,
      connection: conn,
      backend: backend_module,
      parent: template.parent,
      parent_key: template.parent_key
    }

    # Populate children recursively
    {populated_children, remaining_ids} =
      Enum.reduce(template.children, {[], rest_ids}, fn child_template, {acc, ids} ->
        {populated_child, new_ids} =
          do_populate_job_ids(child_template, ids, conn, prefix, backend_module)

        {acc ++ [populated_child], new_ids}
      end)

    result = %{job: job, children: populated_children}
    {result, remaining_ids}
  end

  # Helper functions

  defp add_result_to_id_status({:ok, {id, status}}), do: {to_string(id), status}
  defp add_result_to_id_status({:ok, id}), do: {to_string(id), nil}

  defp build_parent_from_info(nil), do: nil

  defp build_parent_from_info(parent_info) do
    %{
      id: Map.get(parent_info, :id),
      queue: Map.get(parent_info, :queue),
      queue_key: Map.get(parent_info, :queue_key)
    }
  end

  defp build_parent_key_from_info(nil), do: nil

  defp build_parent_key_from_info(parent_info) do
    Map.get(parent_info, :key)
  end

  defp normalize_opts(opts) when is_list(opts), do: Map.new(opts)
  defp normalize_opts(opts) when is_map(opts), do: opts
  defp normalize_opts(_), do: %{}

  defp generate_id do
    Base.encode16(:crypto.strong_rand_bytes(12), case: :lower)
  end
end
