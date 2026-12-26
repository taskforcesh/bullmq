# Development and Testing

## Requirements

- JDK 17+ (Maven Enforcer fails the build on older versions).
- Maven 3.9+.
- Docker daemon for Testcontainers integration tests (`redis:7.2-alpine` with AOF).
- Node.js and `java/cross-runtime/node_modules` when running cross-runtime parity tests; use the
  `cross-runtime` Maven profile in CI to require these prerequisites instead of skipping.

## Build and test commands

Run from the repository root. Offline mode (`-o`) assumes dependencies are already cached locally.

```bash
# Compile all modules
mvn -o -f java/pom.xml clean compile

# Unit tests (Surefire)
mvn -o -f java/pom.xml test

# Unit + Redis integration tests (Failsafe)
mvn -o -f java/pom.xml verify -DskipITs=false

# Single module with dependencies
mvn -o -f java/pom.xml -pl bullmq-core -am verify -DskipITs=false

# Single unit or integration test
mvn -o -f java/pom.xml -pl bullmq-core -am test \
  -Dtest=RepeatStrategyTest -Dsurefire.failIfNoSpecifiedTests=false

mvn -o -f java/pom.xml -pl bullmq-core -am verify -DskipITs=false \
  -Dtest=NoSuchUnitTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dfailsafe.failIfNoSpecifiedTests=false -Dit.test=FlowProducerIntegrationTest
```

Surefire runs `*Test`/`*Tests` and excludes `*IT`/`*IntegrationTest`. Failsafe runs `*IT` and
`*IntegrationTest` during `verify`; passing `-DskipITs=false` enables them (the `integration-tests`
profile also enables them).

## Test layers

| Layer | Examples | Purpose |
|-------|----------|---------|
| Unit tests | `RepeatStrategyTest`, `MessagePackTest`, `QueueKeysTest`, `OptionsCoverageTest`, `LuaScriptRegistryTest` | Pure Java logic, serialization, option modeling, script loading and edge cases |
| Integration tests | `QueueIntegrationTest`, `WorkerIntegrationTest`, `FlowProducerIntegrationTest`, `JobSchedulerIntegrationTest`, `QueueEventsIntegrationTest`, `LockRenewalIntegrationTest`, `StalledRecoveryIntegrationTest` | Real Redis via Testcontainers and shared Lua scripts |
| Stress test | `StressIntegrationTest` | 10,000 jobs with 50 workers (concurrency 4), reporting throughput and latency percentiles |
| Cross-runtime tests | `NodeProducerJavaWorkerIT`, `JavaProducerNodeWorkerIT`, `JavaQueueEventsForeignEventsIT` | Node.js producer/consumer interoperability against the same Redis instance |
| Spring integration tests | `BullMQAutoConfigurationIntegrationTest`, `BullMQTracingIntegrationTest`, `GracefulShutdownIntegrationTest`, annotation processor tests | Auto-configuration, annotations, metrics, tracing and shutdown |
| Fixture tests | `TestFixturesIntegrationTest` | Verifies the test-fixtures helpers |

Unit and integration test classes are named without milestone prefixes; keep new tests in the same
naming style.

## Testcontainers

`bullmq-test-support` provides `RedisTestContainer` and `RedisTestBase`. The container uses
`redis:7.2-alpine` with AOF enabled and is reused across tests where possible. Tests that use
Testcontainers require a Docker daemon; they fail rather than silently skipping if Redis cannot be
started.

For Spring tests, reuse `BullMQAutoConfigurationIntegrationTest` patterns or start a container
directly and point `bullmq.redis.host`/`bullmq.redis.port` at it.

## Cross-runtime parity harness

The harness lives under `java/cross-runtime/` and depends on the Node.js `bullmq` package pinned in
its `package.json`.

```bash
# Install harness dependencies (git-ignored)
npm install --prefix java/cross-runtime

# Run cross-runtime integration tests requiring prerequisites
mvn -o -f java/pom.xml -pl bullmq-core -am verify -DskipITs=false -Pcross-runtime \
  -Dit.test='NodeProducerJavaWorkerIT,JavaProducerNodeWorkerIT,JavaQueueEventsForeignEventsIT'

# Regenerate golden fixtures from the Node.js runtime
cd java/cross-runtime && npm run golden
```

Without `-Pcross-runtime`, cross-runtime tests run when `node` and the harness dependencies are
available and skip otherwise. The `cross-runtime` profile sets
`bullmq.crossruntime.required=true`, turning missing prerequisites into failures.

Golden fixtures for MessagePack/JSON job options live in
`bullmq-core/src/test/resources/parity/` and are checked by `GoldenFileParityTest` without requiring
Node.js.

## Quality gates

```bash
# Formatting check and apply
mvn -o -f java/pom.xml spotless:check
mvn -o -f java/pom.xml spotless:apply

# Checkstyle
mvn -o -f java/pom.xml checkstyle:check

# Full verification with integration tests and JaCoCo reports
mvn -o -f java/pom.xml clean verify -DskipITs=false
```

- **Spotless** formats Java with google-java-format and also checks XML, Markdown and YAML files.
- **Checkstyle** uses `java/checkstyle.xml` and reports zero violations as the target state.
- **JaCoCo** writes reports to `<module>/target/site/jacoco/index.html`. The configured minimums
  are 90% lines and 70% branches with `haltOnFailure=false`; `bullmq-core` and
  `bullmq-spring-boot-starter` currently meet them, while `bullmq-test-support` and
  `bullmq-test-fixtures` emit warnings.
- **Maven Enforcer** enforces the Java and Maven versions.
- **CI (`.github/workflows/java.yml`)** runs builds on Java 17 and 21, integration tests,
  cross-runtime parity, Checkstyle, Spotless and a non-blocking OWASP dependency check.

## Shared Lua scripts

Do not edit copies inside `java/`. The single source of truth is `src/commands/**/*.lua` at the
repository root; the core build copies them into `target/classes/lua/`. When adding or changing a
script:

1. Update the script and its filename key count if the key count changed.
2. Update `LuaScriptRegistry`'s fallback known-script list if you add a new script.
3. Update `RedisBackend` call sites and add/adjust parity or integration tests.
4. Run `LuaScriptRegistryTest` and the relevant integration tests.

## Adding a new option or API

1. Model immutable options in `io.github.taskforcesh.bullmq.opts` (builder, getters, serialization
   annotations). Keep wire-compatible names and JSON/MessagePack shape where the C#/Node APIs have
   equivalent fields.
2. Add backend methods/records under `io.github.taskforcesh.bullmq.backend` and implement them in
   `RedisBackend` through the shared Lua scripts.
3. Expose the operation on `Queue`/`Job`/`Worker` with Javadoc and `CompletionStage` return types.
4. Add Spring properties and factory mapping only if the starter should surface the option; cover
   binding and validation in `BullMQPropertiesTest`.
5. Add unit tests, integration tests and, when wire behavior changes, golden fixture coverage.

## Troubleshooting

- **Docker errors in integration tests:** confirm `docker info` works and the Testcontainers
  `ryuk` container can start.
- **Cross-runtime tests skip:** install Node.js and run `npm install --prefix java/cross-runtime`,
  or use `-Pcross-runtime` to fail loudly when prerequisites are missing.
- **Jobs left active after shutdown:** `close()` requeues a job fetched during graceful shutdown;
  `close(true)` leaves active jobs for stalled recovery. If a `RejectedExecutionException` is
  reported outside closing, inspect executor lifecycle handling rather than treating it as normal.
  See [Operations: shutdown semantics](operations.md#shutdown-semantics).
- **JaCoCo warnings from test-support/test-fixtures:** expected; those modules are below the
  informational coverage thresholds.
- **Formatting failures:** run `spotless:apply`, review the diff, then re-run `spotless:check`.
