defmodule BullMQ.RedisConnection do
  @moduledoc """
  Redis connection management for BullMQ.

  This module provides a supervised Redis connection pool using NimblePool.
  It handles connection lifecycle, reconnection, and provides a clean API
  for executing Redis commands.

  ## Connection Behavior

  This module follows the same philosophy as Redix:

    * **Supervised connections** - Connections are started under a supervisor and
      automatically reconnect when the TCP connection drops.

    * **Fail-fast** - Commands fail immediately with `{:error, reason}` if the
      connection is unavailable. No hidden retries are performed.

    * **Caller handles retries** - It's the caller's responsibility to decide
      whether to retry failed commands. BullMQ's Worker handles retries for
      job processing automatically.

  This design follows Erlang/OTP principles: let the connection supervision
  handle reconnection, and let callers decide retry policy based on their
  specific needs.

  ## Error Handling

  Commands return `{:error, reason}` on failure. Common errors include:

    * `%Redix.ConnectionError{reason: :closed}` - Connection is down
    * `%Redix.ConnectionError{reason: :timeout}` - Command timed out
    * `%Redix.Error{}` - Redis returned an error (e.g., wrong type)

  Example handling:

      case BullMQ.RedisConnection.command(conn, ["GET", "key"]) do
        {:ok, value} -> value
        {:error, %Redix.ConnectionError{}} -> :connection_error
        {:error, %Redix.Error{message: msg}} -> {:redis_error, msg}
        {:error, reason} -> {:error, reason}
      end

  ## Usage

  Add to your supervision tree:

      children = [
        {BullMQ.RedisConnection,
          name: :bullmq_redis,
          url: "redis://localhost:6379",
          pool_size: 10}
      ]

  Then use it with queues and workers:

      BullMQ.Queue.add("my_queue", "job", %{}, connection: :bullmq_redis)

  ## Lua Script Loading

  BullMQ uses Lua scripts for atomic Redis operations. Scripts execute with
  `EVALSHA` and lazily fall back to `EVAL` on `NOSCRIPT`, matching the Node.js
  ports. For pipelined or transactional paths where that fallback is not
  available, BullMQ loads only the specific scripts needed just before use.

  ## Options

    * `:name` - The name to register the connection pool (required)
    * `:url` - Redis URL (e.g., "redis://localhost:6379")
    * `:host` - Redis host (default: "localhost")
    * `:port` - Redis port (default: 6379)
    * `:username` - Redis username (optional, requires Redis 6+ ACL support)
    * `:password` - Redis password (optional)
    * `:database` - Redis database number (default: 0)
    * `:pool_size` - Number of connections in the pool (default: 10)
    * `:ssl` - Enable SSL (default: false)
    * `:socket_opts` - Additional socket options
    * `:timeout` - Connection timeout in ms (default: 5000)
  """

  use Supervisor

  require Logger

  alias BullMQ.RedisConnection.Pool

  @default_pool_size 10
  @default_timeout 5000
  @minimum_redis_version {5, 0, 0}
  @recommended_minimum_redis_version {6, 2, 0}

  @typedoc """
  Redis connection reference.

  Use an atom for a named pooled connection started via `start_link/1`.
  Use a bare `pid()` or `{:dedicated, pid()}` for a direct Redix process.
  """
  @type connection :: atom() | pid() | {:dedicated, pid()}
  @type command :: [binary() | integer()]
  @type pipeline :: [command()]

  @doc """
  Starts the Redis connection pool.
  """
  @spec start_link(keyword()) :: Supervisor.on_start()
  def start_link(opts) do
    name = Keyword.fetch!(opts, :name)

    case Supervisor.start_link(__MODULE__, opts, name: Pool.supervisor_name(name)) do
      {:ok, pid} ->
        # Check Redis version before the connection is used
        check_redis_version!(name)
        {:ok, pid}

      error ->
        error
    end
  end

  @impl true
  def init(opts) do
    name = Keyword.fetch!(opts, :name)
    pool_size = Keyword.get(opts, :pool_size, @default_pool_size)
    redis_opts = build_redis_opts(opts)

    # Store redis_opts in persistent_term for later retrieval (dedicated connections)
    :persistent_term.put({__MODULE__, :redis_opts, name}, redis_opts)

    children = [
      # Main connection pool for commands
      {NimblePool,
       worker: {Pool.Worker, redis_opts}, pool_size: pool_size, name: Pool.pool_name(name)},

      # Registry for tracking blocking connections
      {Registry, keys: :unique, name: Pool.registry_name(name)}
    ]

    Supervisor.init(children, strategy: :one_for_one)
  end

  @doc """
  Whether the connected Redis server supports fractional `BZPOPMIN` timeouts
  (Redis 6.0+). Servers below that version require an integer timeout, so
  callers must round up (e.g. via `ceil/1`) before blocking.
  """
  @spec can_double_timeout?(connection()) :: boolean()
  def can_double_timeout?(conn) do
    :persistent_term.get({__MODULE__, :can_double_timeout, conn}, false)
  end

  @doc """
  Whether the connected Redis server handles a 1ms blocking timeout safely
  (Redis 7.0.8+). Older servers can block forever on it, so callers must use
  at least 2ms. Defaults to `true` when the version is unknown.
  """
  @spec can_block_for_1ms?(connection()) :: boolean()
  def can_block_for_1ms?(conn) do
    :persistent_term.get({__MODULE__, :can_block_for_1ms, conn}, true)
  end

  @doc """
  Whether the connected Redis server supports `LPOS` (Redis 6.0.6+), which
  lets scripts such as `getStateV2` skip scanning whole lists. Defaults to
  `false` when the version is unknown.
  """
  @spec can_lpos?(connection()) :: boolean()
  def can_lpos?(conn) do
    :persistent_term.get({__MODULE__, :can_lpos, conn}, false)
  end

  @doc """
  Closes the Redis connection pool.
  """
  @spec close(connection(), timeout()) :: :ok
  def close(conn, timeout \\ 5000) do
    # Clean up persistent_term entries
    :persistent_term.erase({__MODULE__, :redis_opts, conn})
    :persistent_term.erase({__MODULE__, :can_double_timeout, conn})
    :persistent_term.erase({__MODULE__, :can_block_for_1ms, conn})
    :persistent_term.erase({__MODULE__, :can_lpos, conn})

    # Stop the supervisor
    sup_name = Pool.supervisor_name(conn)

    try do
      Supervisor.stop(sup_name, :normal, timeout)
    catch
      :exit, _ -> :ok
    end

    :ok
  end

  # Checks that Redis version meets minimum requirements, and warns if below
  # the recommended version, matching the Node.js port's behavior.
  defp check_redis_version!(conn) do
    case command(conn, ["INFO", "server"]) do
      {:ok, info} ->
        version = parse_redis_version(info)

        if version_lt?(version, @minimum_redis_version) do
          {min_major, min_minor, min_patch} = @minimum_redis_version
          {major, minor, patch} = version

          raise ArgumentError,
                "BullMQ requires Redis version #{min_major}.#{min_minor}.#{min_patch} or higher. " <>
                  "Current version: #{major}.#{minor}.#{patch}"
        end

        if version_lt?(version, @recommended_minimum_redis_version) do
          {rec_major, rec_minor, rec_patch} = @recommended_minimum_redis_version
          {major, minor, patch} = version

          Logger.warning(
            "It is highly recommended to use a minimum Redis version of " <>
              "#{rec_major}.#{rec_minor}.#{rec_patch}. Current: #{major}.#{minor}.#{patch}"
          )
        end

        :persistent_term.put(
          {__MODULE__, :can_double_timeout, conn},
          not version_lt?(version, {6, 0, 0})
        )

        :persistent_term.put(
          {__MODULE__, :can_block_for_1ms, conn},
          not version_lt?(version, {7, 0, 8})
        )

        :persistent_term.put(
          {__MODULE__, :can_lpos, conn},
          not version_lt?(version, {6, 0, 6})
        )

        :ok

      {:error, reason} ->
        Logger.warning(
          "BullMQ: Could not check Redis version for #{inspect(conn)}: #{inspect(reason)}. " <>
            "Proceeding without version check."
        )

        :ok
    end
  end

  # Parses Redis version from INFO server output
  defp parse_redis_version(info) when is_binary(info) do
    case Regex.run(~r/redis_version:([\d.]+)/, info) do
      [_, version_str] ->
        parts =
          version_str
          |> String.split(".")
          |> Enum.take(3)
          |> Enum.map(&String.to_integer/1)

        case parts do
          [major, minor, patch] -> {major, minor, patch}
          [major, minor] -> {major, minor, 0}
          [major] -> {major, 0, 0}
          _ -> {0, 0, 0}
        end

      _ ->
        {0, 0, 0}
    end
  end

  defp parse_redis_version(_), do: {0, 0, 0}

  # Compares two version tuples, returns true if v1 < v2
  defp version_lt?({maj1, min1, patch1}, {maj2, min2, patch2}) do
    cond do
      maj1 < maj2 -> true
      maj1 > maj2 -> false
      min1 < min2 -> true
      min1 > min2 -> false
      patch1 < patch2 -> true
      true -> false
    end
  end

  @doc """
  Executes a Redis command.

  ## Examples

      BullMQ.RedisConnection.command(:my_redis, ["SET", "key", "value"])
      #=> {:ok, "OK"}

      BullMQ.RedisConnection.command(:my_redis, ["GET", "key"])
      #=> {:ok, "value"}
  """
  @spec command(connection(), command(), keyword()) :: {:ok, term()} | {:error, term()}
  def command(conn, command, opts \\ [])

  def command({:dedicated, redix_pid}, command, opts) do
    direct_command(redix_pid, command, opts)
  end

  def command(redix_pid, command, opts) when is_pid(redix_pid) do
    direct_command(redix_pid, command, opts)
  end

  def command(conn, command, opts) when is_atom(conn) do
    timeout = Keyword.get(opts, :timeout, @default_timeout)

    NimblePool.checkout!(
      Pool.pool_name(conn),
      :checkout,
      fn _from, redix ->
        result = Redix.command(redix, command, timeout: timeout)
        {result, redix}
      end,
      timeout
    )
  rescue
    e -> {:error, e}
  catch
    :exit, reason -> {:error, {:exit, reason}}
  end

  @doc """
  Executes a Redis command, raising on error.
  """
  @spec command!(connection(), command(), keyword()) :: term()
  def command!(conn, command, opts \\ []) do
    case command(conn, command, opts) do
      {:ok, result} -> result
      {:error, error} -> raise error
    end
  end

  @doc """
  Executes a pipeline of Redis commands.

  ## Examples

      BullMQ.RedisConnection.pipeline(:my_redis, [
        ["SET", "key1", "value1"],
        ["SET", "key2", "value2"],
        ["GET", "key1"]
      ])
      #=> {:ok, ["OK", "OK", "value1"]}
  """
  @spec pipeline(connection(), pipeline(), keyword()) :: {:ok, [term()]} | {:error, term()}
  def pipeline(conn, commands, opts \\ [])

  def pipeline({:dedicated, redix_pid}, commands, opts) do
    direct_pipeline(redix_pid, commands, opts)
  rescue
    e -> {:error, e}
  end

  def pipeline(redix_pid, commands, opts) when is_pid(redix_pid) do
    direct_pipeline(redix_pid, commands, opts)
  rescue
    e -> {:error, e}
  end

  def pipeline(conn, commands, opts) when is_atom(conn) do
    timeout = Keyword.get(opts, :timeout, @default_timeout)

    NimblePool.checkout!(
      Pool.pool_name(conn),
      :checkout,
      fn _from, redix ->
        result = Redix.pipeline(redix, commands, timeout: timeout)
        {result, redix}
      end,
      timeout
    )
  rescue
    e -> {:error, e}
  catch
    :exit, reason -> {:error, {:exit, reason}}
  end

  @doc """
  Executes a pipeline, raising on error.
  """
  @spec pipeline!(connection(), pipeline(), keyword()) :: [term()]
  def pipeline!(conn, commands, opts \\ []) do
    case pipeline(conn, commands, opts) do
      {:ok, results} -> results
      {:error, error} -> raise error
    end
  end

  @doc """
  Executes multiple commands in a Redis transaction (MULTI/EXEC).

  All commands are executed atomically - either all succeed or none do.
  Returns `{:ok, results}` where results is a list of command results,
  or `{:error, reason}` if the transaction fails.

  ## Examples

      BullMQ.RedisConnection.transaction(:my_redis, [
        ["SET", "key1", "value1"],
        ["SET", "key2", "value2"],
        ["GET", "key1"]
      ])
      #=> {:ok, ["OK", "OK", "value1"]}
  """
  @spec transaction(connection(), pipeline(), keyword()) :: {:ok, [term()]} | {:error, term()}
  def transaction(conn, commands, opts \\ [])

  def transaction({:dedicated, redix_pid}, commands, opts) do
    direct_transaction(redix_pid, commands, opts)
  end

  def transaction(redix_pid, commands, opts) when is_pid(redix_pid) do
    direct_transaction(redix_pid, commands, opts)
  end

  def transaction(conn, commands, opts) when is_atom(conn) do
    timeout = Keyword.get(opts, :timeout, @default_timeout)

    # Wrap commands in MULTI/EXEC
    transaction_commands = [["MULTI"]] ++ commands ++ [["EXEC"]]

    NimblePool.checkout!(
      Pool.pool_name(conn),
      :checkout,
      fn _from, redix ->
        result = Redix.pipeline(redix, transaction_commands, timeout: timeout)
        {result, redix}
      end,
      timeout
    )
    |> normalize_transaction_result()
  rescue
    e -> {:error, e}
  catch
    :exit, reason -> {:error, {:exit, reason}}
  end

  @doc """
  Executes a Lua script.

  ## Examples

      BullMQ.RedisConnection.eval(:my_redis, "return KEYS[1]", ["mykey"], [])
      #=> {:ok, "mykey"}
  """
  @spec eval(connection(), String.t(), [String.t()], [term()], keyword()) ::
          {:ok, term()} | {:error, term()}
  def eval(conn, script, keys, args, opts \\ [])

  def eval({:dedicated, redix_pid}, script, keys, args, opts) do
    direct_eval(redix_pid, script, keys, args, opts)
  rescue
    e -> {:error, e}
  end

  def eval(redix_pid, script, keys, args, opts) when is_pid(redix_pid) do
    direct_eval(redix_pid, script, keys, args, opts)
  rescue
    e -> {:error, e}
  end

  def eval(conn, script, keys, args, opts) when is_atom(conn) do
    timeout = Keyword.get(opts, :timeout, @default_timeout)
    num_keys = length(keys)
    command = ["EVAL", script, num_keys | keys ++ stringify_args(args)]

    NimblePool.checkout!(
      Pool.pool_name(conn),
      :checkout,
      fn _from, redix ->
        result = Redix.command(redix, command, timeout: timeout)
        {result, redix}
      end,
      timeout
    )
  rescue
    e -> {:error, e}
  catch
    :exit, reason -> {:error, {:exit, reason}}
  end

  @doc """
  Executes a Lua script using EVALSHA (cached script).
  Falls back to EVAL if the script is not cached.
  """
  @spec evalsha(connection(), String.t(), String.t(), [String.t()], [term()], keyword()) ::
          {:ok, term()} | {:error, term()}
  def evalsha(conn, sha, script, keys, args, opts \\ [])

  def evalsha({:dedicated, redix_pid}, sha, script, keys, args, opts) do
    direct_evalsha(redix_pid, sha, script, keys, args, opts)
  rescue
    e -> {:error, e}
  end

  def evalsha(redix_pid, sha, script, keys, args, opts) when is_pid(redix_pid) do
    direct_evalsha(redix_pid, sha, script, keys, args, opts)
  rescue
    e -> {:error, e}
  end

  def evalsha(conn, sha, script, keys, args, opts) when is_atom(conn) do
    timeout = Keyword.get(opts, :timeout, @default_timeout)
    num_keys = length(keys)
    command = ["EVALSHA", sha, num_keys | keys ++ stringify_args(args)]

    NimblePool.checkout!(
      Pool.pool_name(conn),
      :checkout,
      fn _from, redix ->
        case Redix.command(redix, command, timeout: timeout) do
          {:error, %Redix.Error{message: "NOSCRIPT" <> _}} ->
            # Script not cached, use EVAL
            eval_command = ["EVAL", script, num_keys | keys ++ stringify_args(args)]
            result = Redix.command(redix, eval_command, timeout: timeout)
            {result, redix}

          result ->
            {result, redix}
        end
      end,
      timeout
    )
  rescue
    e -> {:error, e}
  catch
    :exit, reason -> {:error, {:exit, reason}}
  end

  @doc """
  Creates a dedicated blocking connection for operations like BRPOPLPUSH or BZPOPMIN.

  Returns a connection that can be used for blocking operations without
  affecting the main pool.
  """
  @spec blocking_connection(connection(), keyword()) :: {:ok, pid()} | {:error, term()}
  def blocking_connection(conn, opts \\ []) do
    redis_opts = get_redis_opts(conn)

    case Redix.start_link(redis_opts ++ opts) do
      {:ok, pid} ->
        # Register the blocking connection
        Registry.register(Pool.registry_name(conn), {:blocking, self()}, pid)
        {:ok, pid}

      {:error, _} = error ->
        error

      :ignore ->
        {:error, :ignore}
    end
  end

  @doc """
  Closes a blocking connection.
  """
  @spec close_blocking(connection(), pid()) :: :ok
  def close_blocking(conn, pid) do
    Registry.unregister(Pool.registry_name(conn), {:blocking, self()})

    # Safely stop the Redix connection
    if Process.alive?(pid) do
      try do
        Redix.stop(pid)
      catch
        :exit, _ -> :ok
      end
    end

    :ok
  rescue
    _ -> :ok
  end

  @doc """
  Disconnects a blocking connection for reconnection.
  """
  @spec disconnect_blocking(pid()) :: :ok
  def disconnect_blocking(pid) do
    # Send a command to interrupt blocking
    try do
      Redix.command(pid, ["CLIENT", "UNBLOCK", "self"], timeout: 100)
    rescue
      _ -> :ok
    end

    :ok
  end

  @doc """
  Sets the Redis client name on a connection or pid.
  """
  @spec set_client_name(connection() | pid(), String.t()) :: :ok | {:error, term()}
  def set_client_name(conn, name) when is_pid(conn) do
    case Redix.command(conn, ["CLIENT", "SETNAME", name]) do
      {:ok, _} -> :ok
      {:error, _} = error -> error
    end
  end

  def set_client_name(conn, name) do
    case command(conn, ["CLIENT", "SETNAME", name]) do
      {:ok, _} -> :ok
      {:error, _} = error -> error
    end
  end

  @doc """
  Gets the underlying redis options for creating new connections.
  """
  @spec get_redis_opts(connection()) :: keyword()
  def get_redis_opts(conn) do
    # Retrieve opts from persistent_term (stored during init)
    case :persistent_term.get({__MODULE__, :redis_opts, conn}, nil) do
      nil -> []
      opts -> opts
    end
  end

  # Private helpers

  defp direct_command(redix_pid, command, opts) do
    timeout = Keyword.get(opts, :timeout, @default_timeout)
    Redix.command(redix_pid, command, timeout: timeout)
  end

  defp direct_pipeline(redix_pid, commands, opts) do
    timeout = Keyword.get(opts, :timeout, @default_timeout)
    Redix.pipeline(redix_pid, commands, timeout: timeout)
  end

  defp direct_transaction(redix_pid, commands, opts) do
    # Wrap commands in MULTI/EXEC
    transaction_commands = [["MULTI"]] ++ commands ++ [["EXEC"]]

    redix_pid
    |> direct_pipeline(transaction_commands, opts)
    |> normalize_transaction_result()
  rescue
    e -> {:error, e}
  end

  defp direct_eval(redix_pid, script, keys, args, opts) do
    num_keys = length(keys)
    command = ["EVAL", script, num_keys | keys ++ stringify_args(args)]
    direct_command(redix_pid, command, opts)
  end

  defp direct_evalsha(redix_pid, sha, script, keys, args, opts) do
    timeout = Keyword.get(opts, :timeout, @default_timeout)
    num_keys = length(keys)
    command = ["EVALSHA", sha, num_keys | keys ++ stringify_args(args)]

    case Redix.command(redix_pid, command, timeout: timeout) do
      {:error, %Redix.Error{message: "NOSCRIPT" <> _}} ->
        eval_command = ["EVAL", script, num_keys | keys ++ stringify_args(args)]
        Redix.command(redix_pid, eval_command, timeout: timeout)

      result ->
        result
    end
  end

  defp normalize_transaction_result({:ok, results}) do
    case List.last(results) do
      nil ->
        {:error, :transaction_aborted}

      exec_results when is_list(exec_results) ->
        errors = Enum.filter(exec_results, &match?(%Redix.Error{}, &1))

        if Enum.empty?(errors) do
          {:ok, exec_results}
        else
          {:error, {:transaction_errors, exec_results}}
        end

      %Redix.Error{} = error ->
        {:error, error}
    end
  end

  defp normalize_transaction_result({:error, reason}), do: {:error, reason}

  defp build_redis_opts(opts) do
    base_opts =
      cond do
        Keyword.has_key?(opts, :url) ->
          parse_redis_url(Keyword.get(opts, :url))

        true ->
          [
            host: Keyword.get(opts, :host, "localhost"),
            port: Keyword.get(opts, :port, 6379),
            username: Keyword.get(opts, :username),
            password: Keyword.get(opts, :password),
            database: Keyword.get(opts, :database, 0)
          ]
      end

    base_opts
    |> Keyword.merge(
      ssl: Keyword.get(opts, :ssl, false),
      # Add reuseaddr to help with rapid connection cycling in tests
      socket_opts: [{:reuseaddr, true} | Keyword.get(opts, :socket_opts, [])],
      timeout: Keyword.get(opts, :timeout, @default_timeout),
      # Use sync_connect: true to ensure connection is established before returning.
      # This is required for reliable script loading and immediate command execution.
      sync_connect: true
    )
    |> Keyword.reject(fn {_k, v} -> is_nil(v) end)
  end

  defp parse_redis_url(url) when is_binary(url) do
    uri = URI.parse(url)

    # Parse host and port
    host = uri.host || "localhost"
    port = uri.port || 6379

    # Parse username/password from userinfo (format: user:password or just password)
    {username, password} =
      case uri.userinfo do
        nil ->
          {nil, nil}

        userinfo ->
          case String.split(userinfo, ":", parts: 2) do
            ["", pass] -> {nil, URI.decode(pass)}
            [user, pass] -> {URI.decode(user), URI.decode(pass)}
            [pass] -> {nil, URI.decode(pass)}
          end
      end

    # Parse database from path (e.g., /0 for database 0)
    database =
      case uri.path do
        nil ->
          0

        "" ->
          0

        "/" ->
          0

        "/" <> db_str ->
          case Integer.parse(db_str) do
            {db, _} -> db
            :error -> 0
          end
      end

    [host: host, port: port, username: username, password: password, database: database]
  end

  defp parse_redis_url(_), do: [host: "localhost", port: 6379]

  defp stringify_args(args) do
    Enum.map(args, fn
      arg when is_binary(arg) -> arg
      arg when is_integer(arg) -> Integer.to_string(arg)
      arg when is_float(arg) -> Float.to_string(arg)
      arg when is_atom(arg) -> Atom.to_string(arg)
      arg -> inspect(arg)
    end)
  end
end
