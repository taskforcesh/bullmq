# BullMQ Java

Java port of BullMQ - a robust, fast, and reliable queue system built on Redis.

## Modules

| Module | Description |
|--------|-------------|
| `bullmq-core` | Core library with Redis backend, serialization, and job queue implementation |
| `bullmq-spring-boot-starter` | Spring Boot auto-configuration and integration |
| `bullmq-test-support` | Test utilities including Testcontainers-based Redis container |
| `bullmq-bom` | Bill of Materials for dependency management |

## Requirements

- Java 17+
- Maven 3.9+
- Docker (for integration tests with Testcontainers)

## Building

### Compile all modules
```bash
mvn -f java/pom.xml clean compile
```

### Run unit tests
```bash
mvn -f java/pom.xml test
```

### Run integration tests
```bash
mvn -f java/pom.xml verify -DskipITs=false
```

### Full build with all checks
```bash
mvn -f java/pom.xml clean verify
```

## Code Quality

### Checkstyle
```bash
mvn -f java/pom.xml checkstyle:check
```

### Spotless (formatting)
```bash
# Check formatting
mvn -f java/pom.xml spotless:check

# Apply formatting
mvn -f java/pom.xml spotless:apply
```

## IDE Setup

### IntelliJ IDEA
1. Import as Maven project: File → Open → select `java/pom.xml`
2. Enable annotation processing: Settings → Build → Compiler → Annotation Processors → Enable annotation processing
3. Set JDK 17 for the project: File → Project Structure → Project → SDK 17

### Eclipse
1. Import → Maven → Existing Maven Projects → select `java/` directory
2. Ensure Java 17 is configured in Preferences → Java → Installed JREs

### VS Code
1. Install "Extension Pack for Java"
2. Open `java/` folder
3. Maven will auto-detect the multi-module project

## Lua Scripts

Lua scripts are copied from `src/commands` (at repository root) to `bullmq-core/target/classes/lua/` during the `generate-resources` phase.

## Running with Testcontainers

Integration tests use Testcontainers with Redis 7.2 Alpine. Ensure Docker is running:

```bash
# Start Docker daemon if not running
sudo systemctl start docker

# Run integration tests
mvn -f java/pom.xml verify -DskipITs=false
```

## Dependency Management

Use the BOM in your project's `dependencyManagement`:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>io.github.taskforcesh.bullmq</groupId>
            <artifactId>bullmq-bom</artifactId>
            <version>1.0.0-SNAPSHOT</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

Then add dependencies without versions:

```xml
<dependencies>
    <dependency>
        <groupId>io.github.taskforcesh.bullmq</groupId>
        <artifactId>bullmq-core</artifactId>
    </dependency>
    <dependency>
        <groupId>io.github.taskforcesh.bullmq</groupId>
        <artifactId>bullmq-spring-boot-starter</artifactId>
    </dependency>
</dependencies>
```

## Spring Boot Integration

Add the starter to your Spring Boot application:

```xml
<dependency>
    <groupId>io.github.taskforcesh.bullmq</groupId>
    <artifactId>bullmq-spring-boot-starter</artifactId>
</dependency>
```

Enable BullMQ in your configuration:

```yaml
bullmq:
  redis:
    host: localhost
    port: 6379
  queues:
    my-queue:
      default-job-options:
        attempts: 3
        backoff:
          type: exponential
          delay: 1000
```

## License

MIT License - see LICENSE file for details.