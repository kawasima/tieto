# tieto - Development Instructions

## Project Overview

Repository implementations externalized as PostgreSQL Functions. Java side has only interfaces; persistence logic lives in the database. See README.md for the concept.

## Module Structure

```
tieto-core/         Core library: proxy, JSONB mapping, function invocation
tieto-spring/       Spring Boot integration (@EnableTietoRepositories, @Transactional)
tieto-generator/    CLI: generates PostgreSQL Functions from Repository interfaces via AI
examples/vanilla/   Standalone example (plain Java, no framework)
examples/spring/    Spring Boot example (@Transactional, auto-wired repositories)
```

Examples are standalone Maven projects (not submodules of the parent).

## Build

- Java 21, Maven multi-module
- `mvn install -DskipTests` to build all
- `mvn test` runs the fast unit tests only — no Docker required, green on any box
- `mvn verify` additionally runs the `*IntegrationTest` classes (Testcontainers/PostgreSQL) under failsafe; they need Docker and are skipped automatically when Docker is unavailable
- `mvn -pl tieto-core test` to unit-test a single module (`verify` for its integration tests)

## Running the Examples

Docker starts PostgreSQL and loads everything in `src/main/resources/db` through `/docker-entrypoint-initdb.d`: the schema (`01_schema.sql`), the test data (`02_testdata.sql`) and the committed functions (`order_repository.sql`). The examples run as committed, with no generation step.

```bash
mvn install -DskipTests

# Vanilla (plain Java)
cd examples/vanilla && docker compose up -d && mvn exec:java && docker compose down && cd ../..

# Spring Boot
cd examples/spring && docker compose up -d && mvn spring-boot:run
docker compose down && cd ../..
```

Because the compose database already holds the functions, it cannot show that the committed SQL works on its own. To check that, run `tieto verify` against a database holding only `01_schema.sql`, as CI does. To regenerate the functions, follow the example's README (`generate --force`, then `tieto verify`, then the example's `mvn verify`).

Docker PostgreSQL: `localhost:5432`, db=`tieto_example`, user=`tieto`, password=`tieto`

## Code Conventions

### Style
- **Records** for all immutable data (domain models, specs, metadata)
- **Sealed interfaces** for type-safe variants (see `ReturnTypeHandler`)
- **`final` classes** for core implementations — prevent unintended extension
- No Lombok. No annotation-heavy frameworks in core.

### Naming
- Package: `net.unit8.tieto.{module}`
- PostgreSQL function names: `{repository_name}_{method_name}_v{N}` in snake_case
  - `OrderRepository.findById()` (v1) → `order_repository_find_by_id_v1`
  - The name carries no parameter-type discriminator, so overloaded methods at the same version collide; the generator rejects them at generation time (`FunctionNaming.checkNoCollisions`). Disambiguate with distinct `@FunctionVersion` values.

### JSONB Mapping
- Jackson `ObjectMapper` with `JavaTimeModule`, `FAIL_ON_UNKNOWN_PROPERTIES=false`, dates as ISO strings
- Domain objects bound as JSONB via `PGobject(type="jsonb")`
- Simple types (primitives, String, UUID, java.time, enums) bound directly as SQL parameters
- Convention-based auto-mapping by default; explicit `DomainMapper<T>` only for exceptions

### Function Invocation
- `SELECT * FROM function_name(?, ...)` — not CallableStatement
- Return types: `RETURNS JSONB` for single/Optional, `RETURNS SETOF JSONB` for List, `RETURNS VOID` for void

### Testing
- JUnit 6 (Jupiter) + AssertJ
- Testcontainers for PostgreSQL integration tests
- Test-local records/interfaces defined inside test classes

### Key Design Decisions
- Domain models have **zero dependency on tieto**; Repository interfaces depend only on tieto-core annotations — `@FunctionVersion` (optional) and, when discovered by Spring package scanning, the `@TietoRepository` marker (not needed for explicit `createRepository()` registration)
- Transaction-awareness lives in the DataSource: tieto-core only does `try (Connection c = dataSource.getConnection()) { ... }`, and `close()` decides whether to physically close or hand the connection back to a transaction. Standalone uses `TietoDataSource.inTransaction(...)`; Spring wraps the DataSource in `TransactionAwareDataSourceProxy`.
- Method metadata is cached in `ConcurrentHashMap` per proxy instance
