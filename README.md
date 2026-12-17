# tieto

[![CI](https://github.com/kawasima/tieto/actions/workflows/ci.yml/badge.svg)](https://github.com/kawasima/tieto/actions/workflows/ci.yml)
[![License: Apache 2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

## Free your domain models from the gravity of database design

Domain models bend under the gravitational pull of database schema. Even with ORMs, table structures bleed into domain objects until models become mere mirrors of tables.

One root cause: persistence and domain logic live side by side in the same codebase.

**tieto** takes a different approach — Repository *implementations* are externalized entirely as PostgreSQL Functions/Procedures. Your Java code contains only the interface. The database holds the implementation. And generative AI writes the plpgsql you'd rather not.

```text
┌─────────────────────────────────┐
│  Application                    │
│                                 │
│  ┌───────────────────────────┐  │
│  │ Domain Layer              │  │
│  │  Order, OrderLine, ...   │  │  ← Pure domain models
│  │  OrderRepository (IF)     │  │  ← Interface only
│  └───────────────────────────┘  │
│               │                 │
│  ┌────────────┴──────────────┐  │
│  │ tieto-core (Proxy)        │  │  ← JSONB conversion + function call
│  └────────────┬──────────────┘  │
└───────────────┼─────────────────┘
                │ SELECT * FROM order_repository_find_by_id_v1(?)
                ▼
┌─────────────────────────────────┐
│  PostgreSQL                     │
│  ┌───────────────────────────┐  │
│  │ Functions (Repository impl)│  │  ← Written by AI
│  │  order_repository_find_... │  │
│  │  order_repository_save ... │  │
│  └───────────────────────────┘  │
│  ┌───────────────────────────┐  │
│  │ Tables (DDL)              │  │  ← Managed by humans
│  │  orders, order_lines, ... │  │
│  └───────────────────────────┘  │
└─────────────────────────────────┘
```

### Key ideas

- **Minimal dependency in domain models** — only `@FunctionVersion` annotation (optional) from tieto-core. Your domain models themselves know nothing about tieto.
- **Repositories are interfaces only** — no implementation code on the Java side.
- **AI writes the Functions** — plpgsql is tedious for humans but well-suited for generative AI given a schema and a spec.
- **Plain JDBC, no ORM** — domain objects travel as JSONB between Java and PostgreSQL.

## Usage

### 1. Define your domain model (no tieto dependency)

```java
public record Order(
    Long id,
    String customerId,
    List<OrderLine> lines,
    OrderStatus status,
    LocalDateTime createdAt
) {}
```

### 2. Define a Repository interface

Write query/update specs as Javadoc in natural language. This becomes the prompt for AI generation. Use `@FunctionVersion` to version each function.

```java
import net.unit8.tieto.core.annotation.FunctionVersion;

public interface OrderRepository {

    /** Join orders with order_lines and return the aggregate as nested JSON. */
    @FunctionVersion(1)
    Optional<Order> findById(Long id);

    /** Find all orders for a customer, ordered by creation date descending. */
    @FunctionVersion(1)
    List<Order> findByCustomerId(String customerId);

    /** Insert into orders and order_lines. Auto-generate the order ID. */
    @FunctionVersion(1)
    void save(Order order);
}
```

`@FunctionVersion` is optional — defaults to v1 if omitted. Bump the version number when you change the function spec, and tieto-generator will generate a new version while the old one remains deployed.

### 3. Write the Repository tests — the acceptance criteria

Write the acceptance tests before you generate the SQL. The Repository interface describes the intended behaviour; the tests turn it into concrete criteria. The generated SQL is a candidate implementation, not the authority on what the Repository should do, so the criteria must be set independently of it and stay under your control. Whether you type every assertion yourself or let an assistant draft them matters less than that: the expected values come from the specification, not from running the candidate, and you approve them.

tieto's split makes this practical. The Java side is a plain interface, so the tests drive the Repository through the real tieto proxy against PostgreSQL, and any function body that passes them is acceptable — whether an AI or a person wrote it.

Two fixtures are yours to author; tieto never generates them:

- **The table DDL.** In tieto's split, tables are the human's side. Keep them in your normal versioned migrations.
- **The seed data.** Plain `INSERT` SQL — in the examples, `db/02_testdata.sql`, which docker-compose also loads into the local dev database. A seed for acceptance tests has to do more than look representative: it has to make a plausible wrong implementation fail. If the newest order of a customer also has the highest id, `ORDER BY created_at DESC` and `ORDER BY id DESC` return the same rows and the test cannot tell them apart. So choose values that separate the candidates you can foresee: insertion order that differs from the expected order, an order with no lines (an `INNER JOIN` would drop it), a row exactly at a `findBy(spec)` threshold (`>=` vs `>`), two rows that share one condition but not the other (an `And` that ignores a leaf).

```java
@Test
void findByCustomerIdReturnsOrdersNewestFirst() {
    // seed: CUST-001 has orders 1 (06-10), 2 (06-15) and 4 (06-01, no lines).
    // created_at DESC is 2, 1, 4 — not id ASC (1, 2, 4), id DESC (4, 2, 1) or created_at ASC (4, 1, 2).
    assertThat(repo.findByCustomerId("CUST-001")).extracting(Order::id).containsExactly(2L, 1L, 4L);
}
```

Not every test depends on the seed. A pure read (`findById`, `findByCustomerId`, a `findBy(spec)`) needs the rows it asserts on to exist already. A write-then-read round trip (`save`, then read it back) inserts the rows it asserts on, though it may still need reference rows that foreign keys point at. If no test needs pre-existing rows, you need no seed file at all (`--no-seed` below). A round trip has one blind spot: if `save` and the finder make the same mistake (both scale `unit_price` by 100, say), the Java values still match while the stored rows are wrong. Where the stored form matters, also assert the rows with plain SQL — the tables are yours, so their shape is part of what you specify.

Each test must also start from the fixture it assumes. Rebuild or reset the data before every test so that one test's writes never reach another's reads; the examples reload the seed in `@BeforeEach`.

You can scaffold the test class before any SQL exists — it needs neither a database nor an AI:

```bash
tieto scaffold-test \
  --source-dir src/main/java \
  --repository net.unit8.tieto.example.domain.OrderRepository \
  --output-dir src/main/resources/db     # where the committed SQL file will be
```

This writes `<Repo>AcceptanceTest.java`: the Testcontainers wiring, a `@BeforeEach` that rebuilds the database (drops and recreates the `public` schema, then loads your schema, your seed and the committed functions), the proxy setup, and one stub per method. Finders with simple arguments get a smoke assertion to replace with real ones; a `save` paired with a finder that reads back by one of the saved object's fields gets a round-trip assertion; everything else is a `@Disabled` stub with a `// TODO`. You write the assertions. Point it at your fixtures with `--schema-sql` and `--seed-sql` (classpath resources), or pass `--no-seed`; place the source with `--test-output-dir`. The test needs Docker and, being named `*Test`, runs under `mvn test`; rename it to `*IT` and configure failsafe if you keep Docker tests out of the unit phase.

`scaffold-test` also records which file is the committed SQL in `.tieto/<repository>.properties` in the module root. From then on that record answers for every command: `generate` writes that file, `verify` checks it, and the test loads it, so you no longer pass `--output-dir` or `--output-file`. Naming a different file to `generate` or `verify` is an error, not an override, so a forgotten or mistyped option cannot make them look at a different file than the test. To move the SQL (into a Flyway migration, say), move the file and run `scaffold-test --output-file <new path>`; it refuses while the old file still holds functions and the new one does not exist. Commit `.tieto/` with the test. Once the test source exists, no command overwrites it. Delete the test if you want a fresh scaffold.

If the module has a test from an earlier tieto-generator that loads `src/test/resources/tieto/<repository>_functions.sql`, every command stops until it is migrated, because that copy goes stale. Move the old test out of `src/test/java`, delete the copy, run `scaffold-test`, port the assertions into the new test and delete the old one. The check looks only at the default locations and that resource name, so also check any other test of your own that loads SQL.

Writing the tests first is the recommended order, but not what makes them independent. You can also generate first and write the assertions afterwards; what matters is that the expected values come from the specification and the fixture, never from what the candidate SQL returned.

The examples' `OrderRepositoryIntegrationTest` (vanilla) and `OrderServiceIntegrationTest` (Spring, which also proves `@Transactional` rollback) are complete versions of these tests, and their seed is built as described above.

### 4. Generate PostgreSQL Functions with tieto-generator

```bash
# Default: write reviewable SQL to a file (no --yes needed). Accept it in step 5 before committing.
tieto generate \
  --source-dir src/main/java \
  --repository net.unit8.tieto.example.domain.OrderRepository \
  --db-url jdbc:postgresql://localhost:5432/tieto_example \
  --db-user tieto --db-password tieto \
  --ai-provider claude-cli   # writes the file .tieto/ records, else sql/order_repository.sql

# Direct deploy to the database (local/dev iteration): --yes selects and confirms deploy mode
tieto generate ... --ai-provider claude-cli --yes

# Using a custom CLI command
tieto generate ... --ai-command "ollama run codellama"

# Using API directly
tieto generate ... --ai-provider claude --ai-api-key $ANTHROPIC_API_KEY
```

Secrets — the DB password and the AI API key — are better supplied as environment
variables (`TIETO_DB_PASSWORD`, `TIETO_AI_API_KEY`) than on the command line, where
they would land in the process list, shell history, and CI logs. You can also pass
`--db-password` / `--ai-api-key` with no value to be prompted (no echo):

```bash
export TIETO_DB_PASSWORD=...   # picked up automatically; nothing on argv
tieto generate ... --db-user tieto --ai-provider claude   # prompts for the key, or reads TIETO_AI_API_KEY
```

The AI reads the Repository interface Javadoc + the live database schema and produces PostgreSQL Functions. **By default `generate` writes the SQL to a file** (`--output-mode file`) so you review it, commit it, and apply it deliberately — the production workflow. Deploying straight to the database is the exception: pass `--yes` (which selects `deploy` mode and confirms it), reserved for local/dev iteration. An explicit `--output-mode` always wins; with none, `--yes` means `deploy` and its absence means `file`.

A function version that already exists is skipped: in `file` mode one that has a block in the committed SQL file, in `deploy` mode one already in the database. `--force` regenerates every current version anyway. It only selects what is regenerated: each regenerated function replaces its own block in the SQL file, and other blocks (a superseded `…_v1` kept for a rolling deploy, for instance) stay.

#### The committed SQL file

The generator manages one SQL file per repository, `<output-dir>/<repository>.sql` or the `--output-file` you name. Each function, together with its `_spec_to_sql` helper if it has one, sits in its own block:

```sql
-- tieto:begin order_repository_find_by_id_v1
CREATE OR REPLACE FUNCTION order_repository_find_by_id_v1(p_id BIGINT) ...;
COMMENT ON FUNCTION order_repository_find_by_id_v1 IS 'tieto:generated ...';
-- tieto:end order_repository_find_by_id_v1
```

A regeneration replaces only the blocks it regenerates and keeps every other block as it is, including your review edits. Blocks are written in name order, so diffs stay small and a Flyway checksum changes only when a function does. The generator never drops content it cannot account for, so the format is strict. Only comments may come before the first block, and only blank lines may sit between or after blocks. Every block must be closed by its own end marker, and every name must be unique. If a file breaks any of these rules, `generate` refuses it before calling the AI, lists the offending lines and leaves the file untouched. A file without markers (written by hand, or by an earlier tieto-generator) is converted once by wrapping each function in its block. A `GRANT` or other statement belongs in your own migrations; a note can be a comment inside the function's block.

#### Verifying generated functions

The generator does not deploy *arbitrary* AI output blindly. In `deploy` mode every function is created and verified inside a single transaction, and the deploy is committed only if every check passes — any failure rolls the whole batch back, so the database is never left with an unverified function:

- **Signature check** — the function's SETOF-ness (a `List<T>` method must be `RETURNS SETOF`), void-ness (a `void` method must be `RETURNS VOID`), and argument count must match the Java method. These are the parts unambiguous from the method shape, so the check never false-rejects a correct function; the exact return base type and per-argument types are left to the behavioral checks below, since the generator and tieto-core classify enums, generics, and scalars differently.
- **Read smoke** — read methods with simple arguments are called once with synthesized values. PostgreSQL resolves a plpgsql body's table/column references only on first call, so this surfaces a body that references a missing column or wrong table — errors that survive `CREATE`. Only a broken body (a SQLSTATE class-42 error) fails the deploy; an error from the synthesized value itself (no row for `INTO STRICT`, a value that isn't a valid enum/number) is tolerated. Writes and methods taking a domain/Specification argument are not smoked (synthetic data cannot be guaranteed to satisfy constraints).
- **Injection probe** — Specification functions are called with a single-quote leaf value to prove leaf values are bound, not concatenated.
- **`SECURITY DEFINER` rejected** — a function declared `SECURITY DEFINER` is rejected before deploy, so generated functions always run with the privileges of the role that *calls* them, never the deploy role's.

The smoke and injection-probe calls exercise the function body, so they run inside a savepoint that is always rolled back — only the `CREATE`s are committed. A read-shaped body that mutates data (a `DELETE`/`DROP` inside `$$ … $$`) therefore cannot persist that change at deploy time; its effects are undone with the savepoint even when the deploy succeeds.

**`file` mode verifies too, and writes nothing on failure.** `file` mode runs the same checks by default (`--verify`) on the whole file as it will be committed: the functions generated now merged with every block already in the file, or, when nothing needs generating, the file as it is. It applies the file's exact text as one script, in the file's order, as Flyway or `psql` would, to the database as it is, inside a transaction that is **always rolled back**. It refuses to write the file if any check fails (exit 2). The rollback undoes every transactional change, but not what PostgreSQL never rolls back, such as a sequence advanced by `nextval` in a smoked body, so point `--db-url` at a dev/CI database meant for verification, with `CREATE FUNCTION` rights.

What the check proves depends on that database, and the generator does not change it to suit. Against a database holding only your schema, it shows the file builds a fresh environment by itself: nothing already deployed can stand in for a function the file lacks. Against a database holding the previously released functions, it shows the file can be applied over them, which a fresh database cannot show: `CREATE OR REPLACE FUNCTION` refuses to rename a parameter or change a return type, so a regeneration that does either fails only there. Check both when you release with a repeatable migration; CI here does the first. Skip it with `--no-verify` (not recommended for SQL you intend to commit). This is a *structural* gate (allowlisted statements only, no `SECURITY DEFINER`, created, references resolve, Specification values bind). Behavioural correctness is your Repository tests' job (step 3).

**Re-verify after a hand edit.** `--verify` checks the file when `generate` writes it. If you edit the SQL during review, run the same checks on the file as committed, without regenerating anything:

```bash
tieto verify --source-dir src/main/java --repository ...OrderRepository \
  --db-url ... --db-user ...
```

It reads the file `.tieto/` records (or the one `--output-dir`/`--output-file` names, when there is no record), and also confirms that every current method has a block and that every `_spec_to_sql` helper a block calls is defined in the file. Run it in CI next to your tests, against a database holding only your schema.

**What these checks do not guarantee.** They constrain the *shape* of the SQL (allowlisted statement type, expected function name, signature) and exercise read and Specification functions, but they do not validate the *logic* inside a function body. A body that is `CREATE OR REPLACE FUNCTION …` of the expected name but contains `DELETE FROM orders` or `DROP TABLE …` inside its `$$ … $$` passes the allowlist. The injection probe runs only for Specification methods — a plain finder like `findByName(String)` that builds dynamic SQL by string concatenation is not injection-probed. Writes and methods taking a domain or Specification argument are not behaviorally smoked at all (synthetic arguments can't be guaranteed to satisfy constraints). Treat the AI provider endpoint as part of your trust boundary, and read the generated SQL before it runs in production.

**Recommended production posture.** Review is the real guard here: use `--output-mode file` to write the SQL out, review it, and apply it deliberately; reserve direct deploy (`--yes`) for local/dev iteration. As defense-in-depth, run with **least-privilege database roles** — the generator rejects `SECURITY DEFINER`, so these functions execute with the privileges of the role that *calls* them, not the role that deployed them. Restricting the deploy role alone does not stop a destructive body: it would run on the first real call with the application's runtime privileges (a smoked read *does* exercise the body at deploy time, but inside a savepoint that is always rolled back, so its side effects never persist). Scope both roles — the deploy role to `CREATE FUNCTION` in the target schema (not `DROP`/`TRUNCATE` of unrelated objects), and the application's runtime role to only what the legitimate repository functions need — so a destructive body's blast radius is limited to objects that role can already touch.

The `tieto` command is built as a [Really Executable JAR](https://picocli.info/#_really_executable_jar):

```bash
mvn package -pl tieto-generator -am -DskipTests
cp tieto-generator/target/tieto /usr/local/bin/
```

#### Applying the committed SQL (migration tools)

The generated SQL is **idempotent** — every function is `CREATE OR REPLACE FUNCTION`, and bumping `@FunctionVersion` adds a new `…_vN` name while the old one stays — so the committed file behaves like a database migration you can re-apply safely. Keep the table DDL in your normal *versioned* migrations (they run first) and treat the repository functions as an artifact that is re-applied whenever it changes.

**Flyway** — a *repeatable* migration is the natural fit. Record the migration file itself as the committed SQL:

```bash
tieto scaffold-test ... --output-file src/main/resources/db/migration/R__order_repository_functions.sql
tieto generate ...    # writes that file; no location option needed from now on
```

`generate`, `verify` and the test all use the recorded file. To move an existing file there, `git mv` it first, then run the `scaffold-test` line.

Flyway re-runs an `R__` migration whenever its checksum changes and always *after* the versioned `V__` migrations that create the tables — so the functions land after the schema they reference, and a regeneration re-applies automatically. Coexisting `…_v1`, `…_v2` versions live side by side in the one file. (Because tieto's merge-write emits functions in a stable, name-sorted order, an unchanged regeneration leaves the checksum untouched.)

**Liquibase** — reference the file from a changeSet marked `runOnChange:"true"` (re-applied when the file changes), or `includeAll` the generated SQL directory.

**Plain psql** — `psql -f order_repository.sql` is safe to re-run; it's what docker-compose does when it loads the file from `/docker-entrypoint-initdb.d`.

**Removing old versions.** A repeatable migration has no "down", so it can never drop a superseded `…_vN` — those accumulate. `tieto functions list --source-dir … --repository … --db-url …` classifies a repository's deployed functions as **current** (match a declared method at its `@FunctionVersion`), **superseded** (an old version of a still-declared method), or **orphaned** (no matching method — removed/renamed). `tieto functions prune …` drops them — **dry-run by default** (it prints what it would drop), superseded-only, `--yes` to execute, `--keep-last N` to retain the newest N per method as a rollback cushion, and `--include-orphaned` to also drop orphans (off by default, since an orphan may belong to a sibling repository). It never touches current functions, and drops in a single transaction. Crucially, prune only removes functions it can prove it generated: `generate` stamps each function with an ownership marker (`COMMENT ON FUNCTION … IS 'tieto:generated …'`), and prune skips anything unmarked — a hand-written function that happens to match the `…_vN` naming shape is left alone (use `--include-unmanaged` to override, e.g. to clean up a deployment that predates the marker). Only run it once no deployed code still calls the old version (during a rolling deploy, old instances may still call `…_v{N-1}`), so it is a deliberate operational step, never wired into `generate`.

### 5. Validate and accept the generated SQL

`tieto generate` succeeding does not mean the SQL is accepted. Generation stops at the structural checks; it does not run your Repository tests. Accept the SQL only when all three checks below pass. Each one answers a different question, so none of them can stand in for another.

| Check | What it decides | Who runs it |
|---|---|---|
| Structural verification | Only the expected functions, no `SECURITY DEFINER`, created, signatures match the methods, references resolve, Specification values are bound | tieto-generator: `--verify` during `generate`, `tieto verify` on the file as committed |
| Behavioural acceptance | The Repository does what it is meant to do | Your tests from step 3, e.g. `mvn verify` |
| Implementation review | Side effects, safety, performance and maintainability are acceptable | A reviewer reading the SQL diff |

Run every check against the SQL file you are about to commit, not against a copy: the examples load `db/order_repository.sql` into the test container, the scaffolded test reads the file its pointer names, and `tieto verify` reads the file itself. If a check fails, the candidate is rejected. Fix the interface Javadoc or the schema and regenerate (`--force`), or edit the SQL by hand. Then run the checks again — after a hand edit that means `tieto verify` as well as the tests. Commit the SQL only after all three checks have passed.

### 6. Use the Repository from your application

**Standalone (plain Java):**

```java
TietoClient tieto = TietoClient.builder(dataSource).build();
OrderRepository repo = tieto.createRepository(OrderRepository.class);

Optional<Order> order = repo.findById(1L);
```

**Spring Boot:**

Mark each repository interface with `@TietoRepository` so package scanning registers
it (and only it — unrelated interfaces in the same package are left alone). **Upgrading:**
scanning now requires this marker, so add `@TietoRepository` to every repository
interface you previously relied on being auto-registered.

```java
import net.unit8.tieto.core.annotation.TietoRepository;

@TietoRepository
public interface OrderRepository { ... }
```

```java
@SpringBootApplication
@EnableTietoRepositories("com.example.domain")
public class MyApp { ... }

@Service
public class OrderService {
    private final OrderRepository orderRepository; // auto-wired

    @Transactional
    public void placeOrder(Order order) {
        orderRepository.save(order);
    }
}
```

`@EnableTietoRepositories` accepts `value`/`basePackages` (string packages) or
`basePackageClasses` (type-safe); with no package given it scans the annotated
class's own package. Alternatively, skip the annotation and list packages in
configuration:

```yaml
tieto:
  base-packages: com.example.domain
```

`createRepository()` (standalone) or scanning (Spring) creates a JDK Dynamic Proxy. Each method call translates to a PostgreSQL function invocation like `SELECT * FROM order_repository_find_by_id_v1(?)`. Repositories registered explicitly via `createRepository()` do not need `@TietoRepository`.

> **`@Transactional` and JPA.** The auto-configuration wraps the application `DataSource` in a
> `TransactionAwareDataSourceProxy` so tieto's per-call connection joins the surrounding
> `@Transactional` boundary. That join only happens when the active transaction manager binds a
> JDBC connection to *that* `DataSource` — which `DataSourceTransactionManager` does, but Spring
> Boot's auto-configured `JpaTransactionManager` (a Spring Data JPA application) does not: it
> leaves its `dataSource` unset. To make JPA and tieto share the transaction's connection, tieto
> **links** a `JpaTransactionManager` that has no `dataSource` of its own to the single application
> `DataSource` at startup (the standard Spring recipe for mixing JDBC access with JPA). This is on
> by default and acts only when the DataSource is unambiguous; disable it with
> `tieto.link-jpa-transaction-manager=false`, in which case set the `DataSource` on your
> `JpaTransactionManager` yourself (or use a `DataSourceTransactionManager`). If tieto is still not
> participating in the active transaction — a manager bound to a different `DataSource`, a JTA
> setup — it logs a prominent startup `WARN` rather than silently losing writes.
>
> Outside any transaction, tieto commits each call itself only on the standalone `TietoDataSource`;
> on the Spring path it uses the pool's connection as-is, so a call made outside a `@Transactional`
> boundary relies on the pool being in autocommit mode (the Spring Boot / HikariCP default). If you
> set the pool to `auto-commit=false`, run tieto calls inside a `@Transactional` boundary.

## Composable Specifications

Query conditions can be modeled as a composable Specification — a domain model in its own right. Define a sealed hierarchy of `And`/`Or`/`Not` composites plus domain-named leaf predicates, then pass the tree as a Repository argument:

```java
public sealed interface OrderSpec
    permits OrderSpec.And, OrderSpec.Or, OrderSpec.Not,
            OrderSpec.ForCustomer, OrderSpec.HasStatus,
            OrderSpec.CreatedAfter, OrderSpec.HighValue {

    record And(List<OrderSpec> specs) implements OrderSpec {}
    record Or(List<OrderSpec> specs)  implements OrderSpec {}
    record Not(OrderSpec spec)        implements OrderSpec {}

    record ForCustomer(String customerId)   implements OrderSpec {}
    record HasStatus(OrderStatus status)    implements OrderSpec {}
    record CreatedAfter(LocalDateTime t)    implements OrderSpec {}
    record HighValue(BigDecimal min)        implements OrderSpec {}
}
```

```java
// Find high-value orders for CUST-001 that are not still pending
List<Order> orders = repo.findBy(new OrderSpec.And(List.of(
    new OrderSpec.ForCustomer("CUST-001"),
    new OrderSpec.HighValue(new BigDecimal("1000")),
    new OrderSpec.Not(new OrderSpec.HasStatus(OrderStatus.PENDING))
)));
```

The leaves carry no SQL. Unlike a Rails named scope — where the developer writes the `WHERE` fragment — tieto leaves the condition to the AI: given the leaf's name, its fields, and the schema, the generator produces the SQL. For example, with no `total` column in the schema, `HighValue` is mapped to `SUM(quantity * unit_price)` over the order lines.

The Specification tree travels to PostgreSQL as a single JSONB argument. Each node carries a `"kind"` discriminator (the camelCase simple class name); the remaining keys are the record components:

```json
{ "kind": "and", "specs": [
  { "kind": "forCustomer", "customerId": "CUST-001" },
  { "kind": "highValue", "min": 1000 }
]}
```

This `"kind"` tag is added by convention during serialization — the Specification records themselves stay free of any annotation. tieto-generator emits a recursive function (`<function>_spec_to_sql`) that walks the tree into a `WHERE` clause, so arbitrarily nested `And`/`Or`/`Not` compositions work. See `examples/vanilla` for a runnable end-to-end example.

## Logging

tieto-core logs through the [SLF4J](https://www.slf4j.org/) API only; the host application supplies the binding (Logback, Log4j2, …). Enable `DEBUG` for `net.unit8.tieto` to see, per call, the resolved function name and its argument *shapes* (parameter types and cardinality — never the values), connection acquisition, and transaction begin/join/commit/rollback. A failed call logs at `WARN` with the elapsed time and the PostgreSQL `SQLSTATE`. Calls slower than 1000 ms log at `WARN`; tune or disable that with `-Dtieto.slow-call-threshold-ms=<ms>` (`0` disables it).

## Tuning invocation

Each function call is bounded by a **query timeout** so a hung function (lock wait, runaway plpgsql) cannot pin the calling thread and its pooled connection indefinitely — the driver cancels the statement and the call fails. The default is 30 seconds. A **fetch size** for `SETOF` (`List<T>`) reads can also be set so a large result set is read in batches rather than materialized at once (pgjdbc fetches by cursor only inside a transaction).

Both default from system properties and can be overridden per client on the builder:

```java
TietoClient tieto = TietoClient.builder(dataSource)
    .queryTimeoutSeconds(10)   // 0 disables the timeout
    .fetchSize(500)            // 0 keeps the driver default
    .build();
```

| Property | Default | Effect |
|----------|---------|--------|
| `-Dtieto.query-timeout-seconds=<s>` | `30` | Per-statement query timeout; `0` disables it |
| `-Dtieto.fetch-size=<n>` | `0` | JDBC fetch size for `SETOF` reads; `0` = driver default |

> **Upgrade note.** The non-zero default query timeout is a behavioral change: earlier versions ran each call unbounded. A repository call whose function legitimately runs longer than 30 seconds (a heavy report, a bulk write) will now be cancelled and surface as a `FunctionCallException` (PostgreSQL `SQLSTATE 57014`). Raise `queryTimeoutSeconds` for those calls, or set it to `0` to restore the old unbounded behavior.

## Modules

| Module | Role |
|--------|------|
| **tieto-core** | Repository proxy, JSONB mapping, function invocation |
| **tieto-spring** | Spring Boot integration (`@EnableTietoRepositories`, `@Transactional` support) |
| **tieto-generator** | CLI that generates PostgreSQL Functions from Repository interfaces + DB schema |

## Examples

| Directory | Description |
|-----------|-------------|
| `examples/vanilla/` | Plain Java — no framework |
| `examples/spring/` | Spring Boot — `@Transactional`, auto-wired repositories |

## Build and run

```bash
# Build the library and the tieto CLI
mvn install -DskipTests
mvn package -pl tieto-generator -am -DskipTests

# Run the vanilla example
cd examples/vanilla && docker compose up -d && cd ../..
# Generate Functions (schema + test data are loaded by Docker automatically)
tieto-generator/target/tieto generate \
  --source-dir examples/vanilla/src/main/java \
  --repository net.unit8.tieto.example.domain.OrderRepository \
  --db-url jdbc:postgresql://localhost:5432/tieto_example \
  --db-user tieto --db-password tieto \
  --ai-provider claude-cli
mvn exec:java -pl examples/vanilla
cd examples/vanilla && docker compose down && cd ../..

# Run the Spring Boot example
cd examples/spring && docker compose up -d && cd ../..
tieto-generator/target/tieto generate \
  --source-dir examples/spring/src/main/java \
  --repository net.unit8.tieto.example.domain.OrderRepository \
  --db-url jdbc:postgresql://localhost:5432/tieto_example \
  --db-user tieto --db-password tieto \
  --ai-provider claude-cli
cd examples/spring && mvn spring-boot:run
docker compose down && cd ../..
```

## Why Functions/Procedures?

- **Domain model freedom** — no 1:1 table mapping constraint. Aggregates travel as JSONB.
- **Physical separation of persistence** — not a single `INSERT INTO` in your Java code.
- **Optimization stays in the database** — JOINs, indexes, and query plans are encapsulated inside Functions.
- **Great fit for generative AI** — plpgsql follows repetitive patterns; given schema information, AI generates it accurately.

## Requirements

- Java 21+
- PostgreSQL 16+
- Maven 3.9+
