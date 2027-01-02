# BullMQ Java Documentation

This directory contains maintainer and operator documentation for the Java implementation of
BullMQ. For installation, quick-start examples and the full API reference, start with
[`../README.md`](../README.md).

## Documentation map

| Document | Audience | Contents |
|----------|----------|----------|
| [Architecture](architecture.md) | Maintainers, contributors | Module layout, Redis protocol, Lua scripts, serialization, worker execution model, flows, events and Spring Boot internals |
| [Operations](operations.md) | Operators, application developers | Connection modes, worker and queue tuning, retries, rate limiting, shutdown, observability, production checklist and known limitations |
| [Development and testing](development.md) | Contributors, CI maintainers | Build commands, test layers, Testcontainers, cross-runtime parity harness, quality gates, golden fixtures and troubleshooting |
| [`../README.md`](../README.md) | Users and contributors | Installation, modules, BOM, quick start, core API guide, Spring Boot configuration, metrics and tracing examples |

## Compatibility scope

- **Runtime:** JDK 17 or newer (enforced by Maven Enforcer). Virtual threads are used
  automatically when the JVM supports them; otherwise fixed thread pools are used.
- **Wire protocol:** shares the Lua scripts from the repository-root `src/commands` directory,
  the Redis key layout, and the MessagePack/JSON job-option encoding used by the Node.js and C#
  BullMQ runtimes.
- **Redis:** tested against `redis:7.2-alpine` with AOF enabled through Testcontainers. Sentinel and
  Cluster configuration paths exist but are not covered by live-topology integration tests.
- **Spring Boot:** the starter targets Spring Boot 3.x (validated on 3.2.5 in tests).

## Documentation conventions

- Code examples use Java 17 syntax.
- Maven commands are shown from the repository root and use `-f java/pom.xml`; the `-o` flag is
  included for offline builds and can be omitted when dependencies must be downloaded.
- Known gaps are recorded in [Operations: known limitations](operations.md#known-limitations) and in
  the top-level [Limitations and follow-ups](../README.md#limitations-and-follow-ups) section.
