# BullMQ Java cross-runtime harness

Node.js scripts used by the Java integration tests in
`bullmq-core/src/test/java/io/github/taskforcesh/bullmq/crossruntime/` to verify
wire-format and queue-behavior parity between Node.js BullMQ and BullMQ Java.

## Install

```bash
npm install --prefix java/cross-runtime
```

`node_modules/` is git-ignored and must not be committed. The integration tests
skip automatically when `node` is not on `PATH` or `node_modules/` is missing.
When the Maven build runs with `-Pcross-runtime`, missing prerequisites fail the
build instead (`bullmq.crossruntime.required=true`).

## Scripts

All scripts read Redis/queue configuration from environment variables and print
a single JSON line to stdout.

### `producer-node.js`

Adds `COUNT` jobs using the Node.js `bullmq` `Queue` and prints the created job
ids as a JSON array.

| Variable         | Default                            |
| ---------------- | ---------------------------------- |
| `REDIS_HOST`     | `localhost`                        |
| `REDIS_PORT`     | `6379`                             |
| `REDIS_PASSWORD` | unset                              |
| `QUEUE_NAME`     | `bullmq-cross-runtime-node-producer` |
| `PREFIX`         | `bull`                             |
| `COUNT`          | `4`                                |
| `JOB_NAME`       | `node-produced`                    |

Jobs are added with `{ source: "node", index }` data and options
`attempts: 3`, `backoff: { type: "fixed", delay: 50 }`, `priority: 10 + index`.

### `worker-node.js`

Processes `COUNT` jobs with a Node.js `bullmq` `Worker`, returns
`node-ok:<token>:<job.name>:<job.id>`, closes the worker, optionally writes a
completion marker key to Redis, and prints a JSON summary before exiting `0`.

| Variable         | Default                            |
| ---------------- | ---------------------------------- |
| `REDIS_HOST`     | `localhost`                        |
| `REDIS_PORT`     | `6379`                             |
| `REDIS_PASSWORD` | unset                              |
| `QUEUE_NAME`     | `bullmq-cross-runtime-node-worker` |
| `PREFIX`         | `bull`                             |
| `COUNT`          | `1`                                |
| `JOB_NAME`       | unset (accept any job name)        |
| `TOKEN`          | `node`                             |
| `DONE_KEY`       | unset                              |
| `TIMEOUT_MS`     | `30000`                            |

If `JOB_NAME` is set, jobs with a different name fail.

### `events-node.js`

Adds `COUNT` normal jobs, one delayed job, and one failing job, then runs a
Node.js `Worker` until the expected completed/failed counts are reached. Emits
`added`, `delayed`, `waiting`, `active`, `completed`, and `failed` events for
Java `QueueEvents` to consume.

| Variable           | Default                         |
| ------------------ | ------------------------------- |
| `REDIS_HOST`       | `localhost`                     |
| `REDIS_PORT`       | `6379`                          |
| `REDIS_PASSWORD`   | unset                           |
| `QUEUE_NAME`       | `bullmq-cross-runtime-events`   |
| `PREFIX`           | `bull`                          |
| `COUNT`            | `2`                             |
| `DELAY_MS`         | `300`                           |
| `JOB_NAME`         | `node-event-job`                |
| `DELAYED_JOB_NAME` | `node-delayed-job`              |
| `FAIL_JOB_NAME`    | `node-fail-job`                 |
| `TIMEOUT_MS`       | `30000`                         |

## Running the integration tests

```bash
npm install --prefix java/cross-runtime
mvn -o -f java/pom.xml -pl bullmq-core -am verify \
  -DskipITs=false -Pcross-runtime \
  -Dit.test='NodeProducerJavaWorkerIT,JavaProducerNodeWorkerIT,JavaQueueEventsForeignEventsIT'
```
