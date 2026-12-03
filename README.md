# GridBase Java client

A Java 17+ library for the **GridBase** Apps Script engine. Other projects add one
dependency and talk to Google Sheets through a typed, fluent API instead of hand-building JSON.

Looking for how to do something specific? See the **[cookbook](COOKBOOK.md)**, also online at <https://prasunmondal.github.io/GridBase/>.

```java
GridBase db = GridBase.builder()
        .endpoint("https://script.google.com/macros/s/<DEPLOYMENT_ID>/exec")
        .defaultSpreadsheetId("1C8rsAWa0XfpxfHSb-F-FALSvmCT1knQ5lBoegQ8Phwc")
        .timeZone(ZoneId.of("Asia/Kolkata"))   // the spreadsheet's time zone
        .build();

Worksheet orders = db.worksheet("Orders");

List<Row> open = orders.select()
        .where(eq("status", "OPEN"), gte("qty", 5))
        .orderBy("createdAt", Sort.Direction.DESC)
        .limit(20)
        .fetch();
```

Or configure everything about one entity — engine URL, spreadsheet, tab, retries, network hooks,
caching — in a single `SheetProperties` object the entity carries:

```java
public class Employee {
    public static final SheetProperties PROPERTIES = SheetProperties.builder()
            .scriptUrl("https://script.google.com/macros/s/<DEPLOYMENT_ID>/exec")
            .dbSheetUrl("https://docs.google.com/spreadsheets/d/<SPREADSHEET_ID>/edit")
            .tabName("Employees")
            .shallCache(true)
            .cacheExpiry(CacheExpiry.ttlMinutes(30))
            .build();

    public static Repository<Employee> repository() { return PROPERTIES.repository(Employee.class); }
    ...
}

Optional<Employee> e = Employee.repository().findById("E001");
```

Dependencies: `jackson-databind`, `jackson-datatype-jsr310` and `sqlite-jdbc` (for the response
cache). HTTP uses `java.net.HttpURLConnection` and logging uses `java.util.logging`, so the library
also runs on Android (API 26+); the build checks this with animal-sniffer.

### Android

- Make calls off the main thread (Android throws `NetworkOnMainThreadException`).
- For the response cache, add `gridbase-android` (see [Install](#install)). The default `CacheBackend.AUTO`
  then uses Android's own SQLite (`android.database.sqlite`) via `AndroidSqliteResponseCache`: nothing
  native is shipped, so there is no `dlopen failed: library "libsqlitejdbc.so" not found`, and no
  `Context` is needed. The database goes to `<app cache dir>/gridbase/cache.db`; to keep it out
  of the cache dir (which Android may clear under storage pressure), pass
  `.cacheFile(new File(context.getFilesDir(), "gridbase.db").toPath())`.
- Without `gridbase-android`, `AUTO` falls back to the pure-Java `JournalResponseCache`
  (`<cacheFile>.journal`), so caching still works.
- Android never needs `sqlite-jdbc`; drop it to save the native libraries:

  ```kotlin
  implementation("io.github.prasunmondal:gridbase:<version>") { exclude(group = "org.xerial", module = "sqlite-jdbc") }
  implementation("io.github.prasunmondal:gridbase-android:<version>")
  ```

- `gridbase-android` ships its own R8 keep rule. If you do choose `CacheBackend.SQLITE` on Android and
  minify with R8, keep the SQLite driver (its native code calls back into it by name):

  ```
  -keep class org.sqlite.** { *; }
  ```

- If the cache cannot be opened on a device, caching is disabled with a warning and every request
  still works.

---

## Migrating from `hibernatesheets`

GridBase used to be called hibernate.sheets. The Java API was renamed; the engine and its wire format did
not change, so existing engine deployments keep working without a redeploy. In your code:

| Before | After |
|---|---|
| `io.github.prasunmondal.hibernatesheets.*` (every subpackage) | `io.github.prasunmondal.gridbase.*` |
| `HibernateSheets` | `GridBase` |
| `HibernateSheetsException` | `GridBaseException` |
| logger `io.github.prasunmondal.hibernatesheets` | `io.github.prasunmondal.gridbase` |
| ProGuard/R8 rules naming `...hibernatesheets...` | `...gridbase...` |

The default cache file moved from `~/.hibernate-sheets/cache.db` (Android: `<app cache dir>/hibernate-sheets/`)
to `~/.gridbase/cache.db` (`<app cache dir>/gridbase/`). The old file is no longer read; the first reads
after upgrading go to the network, and you can delete the old file. Thread names are now
`gridbase-async` and `gridbase-queue`.

## Install

Two artifacts, same version:

| Artifact | What |
|---|---|
| `io.github.prasunmondal:gridbase` | The SDK (any JVM, Android API 26+). |
| `io.github.prasunmondal:gridbase-android` | Android only: response cache on the platform's SQLite. Depends on `gridbase`. |

Maven Central:

```kotlin
implementation("io.github.prasunmondal:gridbase:2.0.5")
implementation("io.github.prasunmondal:gridbase-android:2.0.5")   // Android apps
```

```xml
<dependency>
  <groupId>io.github.prasunmondal</groupId>
  <artifactId>gridbase</artifactId>
  <version>2.0.5</version>
</dependency>
```

[JitPack](https://jitpack.io) — since 0.2.0 the repository has two modules, so JitPack names each
artifact separately (**up to 0.1.x it was `com.github.prasunmondal:GridBase:<tag>`**):

```kotlin
implementation("com.github.prasunmondal.GridBase:gridbase:<tag>")
implementation("com.github.prasunmondal.GridBase:gridbase-android:<tag>")
```

Locally: `mvn install` (from the repository root) puts both into `~/.m2`; use `mavenLocal()` in Gradle.

---

## Architecture

```
your code
  │  Worksheet / Repository<T>          ← fluent API, entity mapping
  │  SelectSpec, InsertSpec, ...        ← builders; nothing is sent until execute()/fetch()
  ▼
Operation (immutable record)            ← transport-neutral description of one engine op
  │  RequestSerializer                  ← exact JSON contract of RequestParser.js
  ▼
GridBase.execute(List<Operation>)  ← one HTTP request, retry policy
  │  ResponseCache (optional)           ← reads served from / stored in SQLite, a journal or memory; writes invalidate
  │  RequestQueue (optional)            ← requests made close together → one HTTP call
  │  pre/post network-call actions      ← run around every HTTP attempt
  │  Transport (HttpTransport default)  ← POST /exec, follow Apps Script 302, auth header
  ▼
ResponseParser                          ← success → typed results; success:false → ServerException
```

`SheetProperties` sits on top: it holds all the settings for one entity/worksheet and builds the
`GridBase` client (and cache) from them.

| Package | Contents |
|---|---|
| `gridbase` | `GridBase` (client), `SheetProperties`, `Worksheet`, `Batch`/`Ref`/`BatchResult`, `RetryPolicy`, `NetworkCall`/`NetworkCallResult` |
| `.cache` | `ResponseCache` + `SqliteResponseCache` / `JournalResponseCache` / `InMemoryResponseCache`, `CacheBackend`, `CacheExpiry`, `CacheStrategy` |
| `.query` | `Filters` (static factory), `Filter`, `Sort` |
| `.spec` | Operation builders and the `Operation` record |
| `.result` | `Row`, `RowsResult`, `ColumnsResult`, `AddColumnsResult`, `ClearResult`, `WorksheetCreated` |
| `.mapping` | `@SheetTable`, `@SheetKey`, `@OptionalColumn`, `@IgnoreUnknownColumns`, `Repository<T>` |
| `.transport` | `Transport` interface, `HttpTransport` |
| `.exception` | `GridBaseException` → `ServerException`, `TransportException` |

---

## API tour

```java
import static io.github.prasunmondal.gridbase.query.Filters.*;

// SELECT
List<Row> rows      = orders.select().where(eq("customer", "C-7")).fetch();
List<Order> typed   = orders.select().where(in("status", "OPEN", "HOLD")).fetch(Order.class);
Optional<Row> first = orders.select("id", "qty").where(eq("id", "A1")).fetchFirst();

// INSERT (Map, POJO or record; one or many rows, one sheet write)
orders.insert(Map.of("id", "A9", "qty", 4)).execute();
orders.insertAll(listOfOrders).execute();

// UPDATE / DELETE — where(...) is mandatory unless you call all()
int changed = orders.update()
        .set("status", "SHIPPED")
        .append("log", " | shipped")
        .where(eq("id", "A9"))
        .execute().count();

orders.delete().where(eq("status", "CANCELLED")).orderBy("createdAt").limit(10).execute();

// UPSERT — key() adds both the filter and the value written on insert
orders.upsert().key("id", "A9").set("qty", 6).execute();

// CLONE matching rows with overrides
orders.cloneRows().where(eq("id", "A9")).set("id", "A10").execute();

// Worksheet / schema operations
db.worksheet("Archive").create().execute();
orders.addColumns("discount", "notes").skipExisting().execute();
List<String> headers = orders.columns().fetch();
orders.clear().execute();                      // keeps the header row
orders.replaceAllData(listOfOrders).execute(); // REPLACE_ALL_DATA: replace every data row, all-or-nothing
```

### Rows and types

`Row` exposes raw values plus typed getters (`getString`, `getInteger`, `getLong`, `getBigDecimal`,
`getBoolean`, `getInstant`, `getLocalDate`, `getLocalDateTime`) and `as(Class)`.

- Empty cells arrive as `""`; typed getters and entity mapping turn them into `null`.
- Date cells arrive as UTC instants (`JSON.stringify(Date)`). `getLocalDate` and `LocalDate`
  entity fields convert them in the configured `timeZone`, so a sheet date of 30 Sep in
  Asia/Kolkata stays 30 Sep instead of becoming 29 Sep UTC.
- `java.time` values you write are sent as ISO-8601 text.

### How filters compare

The SDK converts filter values so the engine's comparisons behave the way Java code expects:

| Filters | Engine evaluates | SDK sends |
|---|---|---|
| `eq`, `ne`, `contains`, `startsWith`, `endsWith` | `String(cell) === value` | value rendered like JS `String()` (`5.0` → `"5"`) |
| `gt`, `gte`, `lt`, `lte`, `between` | `Number(cell)` / relational | numbers as-is; `Instant`/`LocalDate`/… as epoch millis |
| `in` | strict `includes` | raw JSON values (numbers stay numbers) |
| `eq(col, null)` / `ne(col, null)` | — | rewritten to `isNull` / `isNotNull` |

Pass numbers as numbers: `eq("price", 12.5)` matches a numeric cell; `eq("price", "12.50")` never will.
All conditions in one operation are ANDed (the engine has no OR).

---

## Batches (one request, one commit)

```java
Batch batch = db.batch();
Ref<RowsResult> added   = batch.add(orders.insert(newOrder));
Ref<RowsResult> stock   = batch.add(inventory.update().set("reserved", 1).where(eq("sku", "P1")));
Ref<ColumnsResult> cols = batch.add(orders.columns());
batch.execute();

added.get().rows();  cols.get().columns();
```

What the engine guarantees, and therefore what a batch means:

- Row operations change an in-memory copy of each worksheet; everything is written after the last
  operation. **If any operation fails, no row changes are written.**
- Later operations see earlier ones (SELECT after INSERT returns the new row).
- `create`, `addColumns` and `clear` hit the sheet immediately and are **not** undone by a later failure.
- The final write itself is several Sheets calls; a crash midway (e.g. Apps Script timeout) can leave
  a partial write. It is batching, not a true transaction.

### Timing

```java
BatchResult result = batch.execute();
added.get().executionTimeMillis();   // engine time of this one operation
result.executionTimeMillis();        // engine time of the whole request
```

- Each `OperationResult` has `executionTimeMillis()`, the engine's time for that operation. That
  includes loading the worksheet if this operation touches it first, plus compiling and running it.
- `BatchResult.executionTimeMillis()` is the time for all operations plus the final write and flush.
- Neither includes the wait for the engine's write lock or the network. For the client-side round
  trip, use `NetworkCallResult.elapsed()` in a `postNetworkCall` hook.
- Requires a **redeployed engine**. An older engine sends no per-operation time, so
  `executionTimeMillis()` returns `OperationResult.UNKNOWN_TIME` (-1). Its request time covers only
  the last query's compile and run time, and is 0 when the batch has no query.
- Fast operations can report 0 ms. Apps Script times them in whole milliseconds.
- `BatchResult.commitTiming()` splits up the write-and-flush part: `prepareTimeMillis()` (sheet
  reads the commit needs), `writeTimeMillis()`, `flushTimeMillis()`, and per worksheet the rows
  inserted, updated and deleted with its write time. Apps Script buffers writes, so the spreadsheet
  applies them, and recalculates the formulas that depend on them, during the flush. A slow commit
  usually shows up as `flushTimeMillis()`, and the usual cause is heavy formulas (whole-column
  ranges, volatile functions, IMPORTRANGE) that read the written sheets. Empty on engines deployed
  before commit timing.

---

## Entities

```java
@SheetTable(worksheet = "Customers")          // spreadsheetId = "" → client default
public class Customer {
    @SheetKey @JsonProperty("customer_id") public String id;
    public String name;
    public Integer creditLimit;
}

Repository<Customer> customers = db.repository(Customer.class);
customers.insert(c);                    // append a row, no key check
customers.insertAll(list);              // append all rows in ONE request
customers.upsert(c);                    // UPSERT on customer_id: update that row, or insert it
customers.upsertAll(list);              // all upserts in ONE request (all-or-nothing)
customers.replaceAllData(c);            // REPLACE the sheet's rows with just c
customers.replaceAllData(list);         // REPLACE the sheet's rows with list (empty list → clear)
Optional<Customer> c = customers.findById("C-42");
List<Customer> vip  = customers.findWhere(gt("creditLimit", 10_000));
customers.deleteById("C-42");
```

| Method | Sends | Existing rows |
|---|---|---|
| `insert` / `insertAll` | one `INSERT` | kept; duplicate keys are possible |
| `upsert` / `upsertAll` | one `UPSERT` per entity, keyed on `@SheetKey` (key must be non-null) | row with the same key is updated, others kept |
| `replaceAllData` | one `REPLACE_ALL_DATA` (clear and insert in one step) | all deleted (header kept) |

`replaceAllData` is **all-or-nothing**: `REPLACE_ALL_DATA` is a row operation, so the engine clears
the sheet and writes the new rows in the same commit. If it fails (e.g. an unknown column) the sheet
is left as it was. `REPLACE_ALL_DATA` needs an engine deployed with it; an older one rejects it with
*Unsupported operation type: REPLACE_ALL_DATA*, so redeploy the engine.

Records work too (`public record Product(@SheetKey String sku, String title) {}`). Column names follow
Jackson property names; use `@JsonProperty("Header Text")` and `@JsonIgnore` as usual. The engine does
not enforce key uniqueness.

### Columns the sheet may not have: `@OptionalColumn`

Mark a property `@OptionalColumn` to write it only when the worksheet has that column. If the column
is missing, the value is dropped and the rest of the row is written, instead of the request failing
with *Unknown column*. It applies to every write (`insert`, `upsert`, `update().set(entity)`, `replaceAllData`,
`cloneRows().set(entity)`); filters, sorting and `select(...)` on the column still need it to exist.

```java
public class Customer {
    @SheetKey @JsonProperty("customer_id") public String id;
    public String name;
    @OptionalColumn @JsonProperty("Phone No") public String phone;   // skipped on sheets without "Phone No"
}

// Or make every property optional at once:
@IgnoreUnknownColumns
public class Lead { public String name; public String email; public String source; }

// Maps have no annotations; name the columns instead:
db.worksheet("Customers").insert(map).optionalColumns("Phone No").execute();
```

Requires a **redeployed engine**. An older engine ignores the hint: it still writes the column when it
exists and still fails with *Unknown column* when it does not.

Every repository method also exists as a not-yet-sent request — `customers.requests().findAll()` —
for sending several together with an [`APIRequestsQueue`](#request-queue-apirequestsqueue-send-when-you-say-so).

---

## Per-entity configuration: `SheetProperties`

`SheetProperties` puts every setting for one worksheet in one immutable object. An entity class
declares it as a constant, so the class itself says where its data lives and how it is fetched:

```java
public class Employee {

    public static final SheetProperties PROPERTIES = SheetProperties.builder()
            // where
            .scriptUrl("https://script.google.com/macros/s/<DEPLOYMENT_ID>/exec")
            .dbSheetUrl("https://docs.google.com/spreadsheets/d/<SPREADSHEET_ID>/edit")  // URL or bare id
            .tabName("Employees")
            .timeZone(ZoneId.of("Asia/Kolkata"))
            // how
            .retryPolicy(RetryPolicy.defaults())
            .connectTimeout(Duration.ofSeconds(10))
            .requestTimeout(Duration.ofSeconds(120))
            .accessToken(() -> credentials.getAccessToken())          // restricted deployments only
            // hooks
            .preNetworkCall(call -> log.debug("-> {} attempt {}", call.requestId(), call.attempt()))
            .postNetworkCall(result -> metrics.record("sheets.call", result.elapsed()))
            // caching (see "Response cache")
            .shallCache(true)
            .cacheStrategy(CacheStrategy.CACHE_FIRST)
            .cacheExpiry(CacheExpiry.ttlMinutes(30)
                    .or(CacheExpiry.dailyAt(LocalTime.of(1, 0), LocalTime.of(15, 0))))
            .build();

    public static Repository<Employee> repository() {
        return PROPERTIES.repository(Employee.class);
    }

    @SheetKey @JsonProperty("EmployeeId") public String employeeId;
    @JsonProperty("Name")                 public String name;
    ...
}
```

| Setting | Default | Notes |
|---|---|---|
| `scriptUrl` | — (required) | The engine's `/exec` URL. Or `transport(...)` to replace HTTP entirely (tests). |
| `dbSheetUrl` | — (required) | Full spreadsheet URL or just its id. |
| `tabName` | entity's `@SheetTable` / class name | Worksheet name. |
| `timeZone` | UTC | The spreadsheet's time zone, for date conversion. |
| `retryPolicy` | `RetryPolicy.defaults()` | See [Retries](#retries). |
| `connectTimeout` / `requestTimeout` | 10 s / 90 s | |
| `accessToken` | none | OAuth token supplier. |
| `preNetworkCall` / `postNetworkCall` / `onFailure` | none | Any number; see [Network hooks](#network-hooks). |
| `shallCache`, `cacheStrategy`, `cacheExpiry`, `cacheFile`, `cacheBackend`, `cacheStore` | off, `CACHE_FIRST`, 10 min, `~/.gridbase/cache.db`, `AUTO`, none | See [Response cache](#response-cache). |
| `clock` | system clock | Clock used to decide cache freshness; inject one in tests to control expiry. |
| `queueRequests`, `queueMaxOperations` | off, 50 | See [Automatic request queue](#automatic-request-queue-time-window). For sending on demand, see [`APIRequestsQueue`](#request-queue-apirequestsqueue-send-when-you-say-so). |

What you get from it:

```java
Employee.repository().findById("E001");            // Repository<T> on the configured tab
Employee.PROPERTIES.worksheet().select().fetch();  // the fluent Worksheet API
Employee.PROPERTIES.client();                      // the underlying GridBase client
```

To skip writing those accessors, extend `GridBaseTable<T>` with the properties and the entity class.
It provides `properties()`, `repository()` (built once, on first use) and `worksheet()`:

```kotlin
object Employees : GridBaseTable<Employee>(
    BASE.toBuilder().tabName("Employees").build(),
    Employee::class.java)

Employees.repository().findById("E001")
Employees.worksheet().select().request().forceRefresh().execute()
```

In Java: `final class Employees extends GridBaseTable<Employee>` with a constructor calling
`super(PROPERTIES, Employee.class)`, used through a `static final` instance.

The client is built on first use and shared by everything created from the same `SheetProperties`.
To share connection settings between entities, define a base and derive from it with `toBuilder()`
(the base is not modified):

```java
public static final SheetProperties BASE = SheetProperties.builder()
        .scriptUrl(ENDPOINT).dbSheetUrl(SPREADSHEET_ID).timeZone(ZONE).build();

// in Employee
public static final SheetProperties PROPERTIES = BASE.toBuilder().tabName("Employees").build();
// in Department
public static final SheetProperties PROPERTIES = BASE.toBuilder().tabName("Departments").build();
```

Properties derived with `toBuilder()` that change **only `tabName`** share the base's client — one
HTTP client, one cache connection, one request queue — so Employee and Department requests can be
sent together. Changing any other setting (hooks, cache, retry, …) gives the derived properties a
client of their own.

`@SheetTable` + `db.repository(Entity.class)` keep working; `SheetProperties` is the alternative for
when each entity needs its own settings.

---

## Network hooks

Pre- and post-network-call actions run around **every HTTP attempt**, retries included, in the order
they were registered. Use them for logging, metrics, tracing or refreshing state before a call.

```java
SheetProperties.builder()
        ...
        .preNetworkCall(call -> {
            // NetworkCall: requestId(), requestBody(), attempt() (1-based; > 1 on retries)
            log.info("sending {} (attempt {})", call.requestId(), call.attempt());
        })
        .postNetworkCall(result -> {
            // NetworkCallResult: call(), responseBody(), failure(), elapsed(), succeeded()
            if (!result.succeeded()) {
                log.warn("{} failed after {} ms", result.call().requestId(), result.elapsed().toMillis(),
                        result.failure());
            }
        })
        .build();
```

- Post actions run whether the attempt succeeded or failed; exactly one of `responseBody()` /
  `failure()` is set.
- A retried request keeps its `requestId`; only `attempt()` changes.
- Reads served from the cache make no network call, so the hooks do not run for them.
- The same hooks are available on `GridBase.builder()` as `preNetworkCall` / `postNetworkCall`.

### Failure hook

`onFailure` runs **once per request that fails for good**: after the retry policy has given up, and
for errors the engine reports (`ServerException`) as well as transport errors. Use it for crash
reporting or alerting.

```java
SheetProperties.builder()
        ...
        .onFailure(f -> {
            // RequestFailure: requestId(), requestBody(), readOnly(), attempts(), failure(), elapsed()
            crashReporter.log("GridBase " + f.requestId() + " failed after " + f.attempts() + " attempt(s)",
                    f.failure());
        })
        .build();
```

- It runs on the thread that sent the request (the async pool for `executeAsync`), before the
  exception reaches your code. The exception is still thrown.
- If the action throws, that exception is logged and ignored; the request's own exception is kept.
- A `NETWORK_FIRST` read that falls back to a stale cached reply still triggers it, because the
  network request did fail.
- A queued window is sent as one request, so one failure triggers it once.

#### Per-call failure actions

A single call can have its own `onFailure`, in addition to the client's. It runs **if and only if
that call fails** (its `execute()` throws, its future completes exceptionally, or its `Queued`
handle fails), after the client's actions, with the same `RequestFailure`:

```java
Employees.worksheet().select().where(eq("dept", "Ops"))
        .onFailure(f -> showToast("Could not load Ops: " + f.failure().getMessage()))
        .fetch();

Employee.repository().requests().findAll()
        .onFailure(f -> retryLater())
        .execute();                                  // also executeAsync() and queue(reqQ)

db.batch().onFailure(f -> rollbackUi()) ... .execute();
```

- Available on every spec (`select()`, `insert(...)`, `update()`, ...), on `SheetRequest` and on
  `Batch`. A spec added to a `Batch` uses the batch's actions, not its own.
- `SheetRequest.onFailure` returns a new request; the original is unchanged.
- It also sees failures without a network request, such as an exception while mapping the reply; then
  `requestId()` and `requestBody()` are `null` and `attempts()` is 0.
- A `NETWORK_FIRST` read served from a stale cached reply succeeded, so a per-call action does not run
  (the client's action does).
- Repository shortcuts such as `findById(...)` have no per-call hook; use `requests().findById(...)`.

### Log every network call

`logNetworkCalls()` writes one line per HTTP request and one per reply, retries included. With a
response cache, every read also logs one line saying whether it was served from the cache (a hit
makes no HTTP call, so it has no `>>` / `<<` lines).

```java
SheetProperties.builder()
        ...
        .logNetworkCalls()                                   // or GridBase.builder().logNetworkCalls()
        .build();
```

```
GridBase >> e3357ec5 attempt 1 | 1 op: SELECT Customers | spreadsheet 1C8rsAWa... | 244 chars | body={"requestId":...}
GridBase << e3357ec5 OK in 1840 ms | 5.2 KB
GridBase == CACHE HIT | 1 op: SELECT Customers
GridBase == CACHE MISS (expired) | 1 op: SELECT Customers
```

A miss says why: `not cached`, `expired`, `refresh` (forced) or `network first`. A `NETWORK_FIRST`
read that falls back to a cached reply after a network failure logs `CACHE HIT (stale, network failed)`.
Cache hits are logged at `INFO` (green in Logcat) and misses at the logger's level (red by default);
with `.ansiColor(true)` hits are ANSI green and misses ANSI red.

Lines go to the `java.util.logging` logger `GridBaseNetwork` at `SEVERE`, so they show **red**: on
Android as `Log.e` (filter Logcat with `tag:GridBaseNetwork`), on the desktop on stderr (red in IntelliJ /
Android Studio consoles). A failed attempt reads `FAILED in … ms: TransportException: …`, and a reply
with `success:false` reads `ENGINE ERROR … : <engine message>`. Tune it with `NetworkLogger`:

```java
.logNetworkCalls(NetworkLogger.defaults()
        .maxBodyChars(500)                 // 0 = summary only; default 2000
        .maxResponseChars(1000)            // print replies too; default 0
        .level(Level.INFO)                 // not red, if you prefer
        .ansiColor(true)                   // ANSI red (cache hits green) for terminals (not for Logcat / files)
        .to(line -> Log.e("Sheets", line)))  // or any sink instead of java.util.logging
```

Request bodies contain the data you read and write (never the access token). Turn this on for
debugging builds rather than in production.

---

## Response cache

Replies to read-only requests can be cached locally and reused, so repeated
queries don't go to Apps Script (which is slow and quota-limited).

```java
SheetProperties.builder()
        ...
        .shallCache(true)
        .cacheStrategy(CacheStrategy.CACHE_FIRST)
        .cacheExpiry(CacheExpiry.ttlMinutes(30))
        .cacheFile(Path.of("/var/cache/myapp/sheets.db"))   // optional
        .cacheBackend(CacheBackend.AUTO)                     // optional, see below
        .build();
```

### Where it is stored

Pick the store with `cacheBackend(...)`, or pass your own `ResponseCache` with `cacheStore(...)`
(e.g. one backed by Room); everything else (keys, expiry, strategies, invalidation) is the same.

| `CacheBackend` | Store | Use it when |
|---|---|---|
| `AUTO` (default) | JVM: `SQLITE`. Android: `ANDROID_SQLITE` if `gridbase-android` is present, else `JOURNAL`. If the SQLite library can't be loaded at all, `JOURNAL` (`<cacheFile>.journal`). | You don't want to think about it. |
| `SQLITE` | `SqliteResponseCache` — SQLite database at `cacheFile` | Several processes share the cache, or it is large. Needs `sqlite-jdbc` and a native library for the platform. |
| `ANDROID_SQLITE` | `AndroidSqliteResponseCache` (in `gridbase-android`) — Android's own SQLite at `cacheFile`, same file format as `SQLITE` | Android (the default there). Disk-backed, so large caches don't cost memory; safe across processes. |
| `JOURNAL` | `JournalResponseCache` — pure Java: entries held in memory, every change appended to `cacheFile` and replayed on start | Android, or anywhere without native code. Reads never touch the disk; a crash mid-write only loses that write (records are CRC-checked); the file is compacted automatically. One process per file; all live replies are kept in memory. |
| `MEMORY` | `InMemoryResponseCache` — nothing written to disk | Short-lived processes, tests. `cacheFile` is just a name: clients with the same name share entries. |

```java
// Android: platform SQLite in the files dir (survives cache clearing)
.shallCache(true)
.cacheBackend(CacheBackend.ANDROID_SQLITE)
.cacheFile(new File(context.getFilesDir(), "sheets.db").toPath())
```

Any other store plugs in through `cacheStore(...)` by implementing `ResponseCache` (6 methods). For
example with Room, a table `(cacheKey PK, reply, cachedAt, expiresAt)` plus a tag table
`(cacheKey, spreadsheetId, worksheet)` and a DAO:

```java
class RoomResponseCache implements ResponseCache {
    private final CacheDao dao;                         // from your RoomDatabase
    RoomResponseCache(CacheDao dao) { this.dao = dao; }

    public Optional<Entry> get(String key) {
        CachedReply r = dao.find(key);
        return r == null ? Optional.empty() : Optional.of(new Entry(r.reply,
                Instant.ofEpochMilli(r.cachedAt), Instant.ofEpochMilli(r.expiresAt)));
    }
    public void put(String key, String reply, Instant cachedAt, Instant expiresAt, Collection<SheetRef> sheets) {
        dao.replace(new CachedReply(key, reply, cachedAt.toEpochMilli(), expiresAt.toEpochMilli()), sheets);  // @Transaction
    }
    public int invalidate(String spreadsheetId, String worksheet) { return dao.deleteBySheet(spreadsheetId, worksheet); }
    public int purgeExpired(Instant now) { return dao.deleteExpired(now.toEpochMilli()); }
    public void clear() { dao.deleteAll(); }
    public void close() { }
}

// .shallCache(true).cacheStore(new RoomResponseCache(db.cacheDao()))
```

Room queries the database off the main thread only, which matches how the SDK must be called anyway.

### What is cached

- Only requests made entirely of reads — SELECT and column lookups (`columns()`). `lastUpdated()`
  is a read but is never cached. The key is the
  request itself (worksheet, filters, sort, columns, limit, offset), so different queries are cached
  separately.
- The engine's reply is stored and mapped to `Row`s / POJOs exactly like a live reply, so typed
  getters, entity mapping and time-zone handling behave the same.
- Engine errors are never cached.
- SQLite and journal stores survive restarts; one instance per file is shared inside a JVM. Only
  SQLite supports several processes using the same file.

### Expiry

`CacheExpiry` decides how long a cached reply stays fresh. Combine rules with `or`; the earliest wins.

```java
CacheExpiry.ttlMinutes(30)                                       // 30 minutes after caching
CacheExpiry.ttl(Duration.ofHours(2))
CacheExpiry.dailyAt(LocalTime.of(1, 0), LocalTime.of(15, 0))     // next 1:00 AM or 3:00 PM
CacheExpiry.dailyAt(ZoneId.of("Asia/Kolkata"), LocalTime.of(1, 0))
CacheExpiry.ttlMinutes(30).or(CacheExpiry.dailyAt(LocalTime.of(1, 0), LocalTime.of(15, 0)))
cachedAt -> cachedAt.plus(5, ChronoUnit.MINUTES)                  // or any lambda
```

`dailyAt` uses the machine's time zone unless you pass one. A reply cached exactly at a boundary
(e.g. 3:00 PM) expires at the next one.

### Strategies

| `CacheStrategy` | Behaviour |
|---|---|
| `CACHE_FIRST` (default) | Fresh cached reply → returned with no network call. Missing or expired → fetched and cached. |
| `NETWORK_FIRST` | Always fetches and refreshes the cache. If the network fails (transport error, timeout, HTTP 5xx/429, quota/lock errors), returns the last cached reply — **even an expired one**. Engine errors such as an unknown column are still thrown. |

### Keeping the cache correct

- Any write (insert, update, upsert, delete, clone, clear, add columns) made through a client with
  the cache enabled **invalidates every cached query on that worksheet**, even if the write fails
  (a timed-out write may still have been saved). Other worksheets are untouched.
- Clients sharing the same cache file see each other's invalidations.
- Changes made **outside** — in the Sheets UI, by Apps Script triggers, or by a client not using
  this cache file — are only picked up when entries expire. Erase cached data by hand when you know
  the sheet changed (`lastUpdated()`, below, tells you):

```java
Employees.clearTableCache();                     // GridBaseTable: every cached query on its tab
Employee.PROPERTIES.worksheet().clearCache();    // same, from any Worksheet
Employee.PROPERTIES.clearAllCache();             // every tab, every spreadsheet in the cache file
GridBase.deleteAllCache();                       // all cached data in the process: every open cache store, plus the default cache file
Employee.PROPERTIES.cache().orElseThrow().purgeExpired(Instant.now()); // reclaim space (NETWORK_FIRST loses its fallback)
```

  These only touch the cache, never the sheet (`worksheet.clear()` deletes the sheet's rows). Without a
  cache they do nothing; if the cache store fails, they throw. `clearAllCache()` also erases entries of
  other clients that share the same cache file. `GridBase.deleteAllCache()` (static, e.g. on logout)
  erases every cache store open in the process, whatever its file or backend (custom `cacheStore`s of
  clients created so far included), and the default cache file even if nothing has opened it yet; other
  cache files that are not open are left alone.

- If the cache itself fails (disk full, file locked, file can't be opened), the problem is logged and
  the request goes to the network as usual; caching never fails a request.

### Detecting outside changes: `lastUpdated()`

`worksheet.lastUpdated().fetch()` returns the `Instant` Google Drive last saw **the spreadsheet**
modified. It counts edits made in the Sheets UI, by other scripts and through GridBase, on **any tab**.
It is one small request and is never served from the cache, so it is a cheap way to decide whether
cached data may be stale:

```java
Worksheet ws = Employee.PROPERTIES.worksheet();
Instant changed = ws.lastUpdated().fetch();
if (lastSeen == null || changed.isAfter(lastSeen)) {
    ws.clearCache();          // clear every tab of this spreadsheet you cache: the time covers all tabs
    lastSeen = changed;
}
```

- The time covers the whole spreadsheet, so an edit to another tab also looks like a change.
- Drive updates the time when it saves the edit, so a change made seconds earlier may not show yet.
- Inside a batch it runs before the batch's row changes are committed, so it does not include them.
- **Opt-in on the engine**: the deployment must enable Drive (see
  [Enabling `lastUpdated()`](#enabling-lastupdated)). Without it only `lastUpdated()` fails, with
  *GET_LAST_UPDATED needs the Advanced Drive service*; every other call works as before. An engine
  older than this feature answers *Unsupported operation type: GET_LAST_UPDATED*.

### Forcing a refresh

To get fresh data for one read without dropping anything else, force it:

```java
Optional<Customer> c = Customer.repository().requests().findById("C-42").forceRefresh().execute();
List<Order> open = orders.select().where(eq("status", "OPEN")).request(Order.class).forceRefresh().execute();
```

A forced read skips the cache, always goes to the network, and its reply **replaces** the cached one
(with a new expiry), so later normal reads get the fresh data. If the network fails it throws — no
stale fallback, even with `NETWORK_FIRST` — and the old entry is kept. Forced reads can be queued
(`.forceRefresh().queue(reqQ)`): in a queue, normal reads that are cached are still not sent. On a
write, or without a cache, `forceRefresh()` changes nothing.

### Will this read hit the network?

To show a loading UI only when needed, ask before executing:

```java
APIRequestsQueue queue = new APIRequestsQueue();
tableA.repository().requests().findAll().queue(queue);
tableB.repository().requests().findAll().queue(queue);

if (queue.needsNetworkCall()) showLoadingUi();   // reads the cache store: call it off the UI thread
queue.execute();
```

Two questions, each on `SheetRequest`, `APIRequestsQueue` and `GridBase` (taking operations):

| Method | `true` when |
|---|---|
| `isCached()` / queue `isAllCached()` | the cache holds a live (unexpired) entry for the read, **whatever the strategy** |
| `needsNetworkCall()` | `execute()` would call the network: not cached, a write, `forceRefresh()`, no cache, or `NETWORK_FIRST` (which always tries the network first) |

Under `CACHE_FIRST`, `needsNetworkCall()` is simply `!isCached()`. Under `NETWORK_FIRST` a read can be
cached (so it has offline data to fall back on) and still need the network. `SheetRequest.completed(...)`
is cached and needs no call; `forceRefresh()` is never cached. An empty queue is all-cached and needs
no call. Both use the same key and expiry rules as `execute()` and have no side effects: no network
call, no `NetworkLogger` line, nothing stored or purged. The answer is **advisory**: an entry can
expire or be invalidated by a write before `execute()`, which then goes to the network.

Without `SheetProperties`, attach a cache to a client directly:

```java
GridBase db = GridBase.builder()
        .endpoint(...)
        .cache(CacheBackend.AUTO.open(Path.of("sheets.db")), CacheStrategy.CACHE_FIRST,
               CacheExpiry.ttlMinutes(10))
        .build();
```

---

## Request queue: `APIRequestsQueue` (send when you say so)

Every Apps Script call costs a round trip of a second or more and counts against quota. The engine
processes many operations per request, so collect what a screen or job needs, then send it all at once:

```java
APIRequestsQueue reqQ = new APIRequestsQueue();
Queued<List<Customer>> customers  = Customer.repository().requests().findAll().queue(reqQ);
Queued<List<Delivery>> deliveries = Delivery.repository().requests().findWhere(eq("Date", today)).queue(reqQ);
Queued<RowsResult> logged         = auditSheet.insert(entry).queue(reqQ);
reqQ.execute();                    // nothing was sent before this line; now one HTTP call

customers.get();  deliveries.get();  logged.get().rows();
```

Nothing is sent until `execute()` — no timers, no background threads.

### Building requests

A `SheetRequest<T>` is a request that hasn't been sent yet. It can run on its own or be queued:

```java
SheetRequest<List<Customer>> all = Customer.repository().requests().findAll();
all.execute();          // now, by itself
all.executeAsync();     // now, without waiting
all.queue(reqQ);        // later, with everything else in reqQ → Queued<List<Customer>>
```

Where they come from:

| Source | Requests |
|---|---|
| `repository.requests()` | `findAll()`, `findWhere(...)`, `findFirstWhere(...)`, `findById(id)`, `existsById(id)`, `insert(e)`, `insertAll(list)`, `upsert(e)`, `upsertAll(list)`, `replaceAllData(e)`, `replaceAllData(list)`, `deleteById(id)`, `delete(e)`, `deleteAll()` — same results as the `Repository` methods |
| any operation spec | `.request()` (its raw result), or shortcut `.queue(reqQ)` — inserts, updates, deletes, upserts, clones, selects, schema ops |
| select specs | `.request(Customer.class)` → `List<Customer>`, `.firstRequest()` / `.firstRequest(Customer.class)` → `Optional` |
| your own code | `SheetRequest.of(client, operations, mapper)`, `SheetRequest.completed(value)`, and `.map(...)` on any request |

That makes it easy to write your own fetch methods that callers can either run or queue, e.g.

```java
public static SheetRequest<List<Txn>> fetchRecent() {
    return Txn.repository().requests().findWhere(gte("Date", LocalDate.now().minusDays(7)));
}

APIRequestsQueue reqQ = new APIRequestsQueue();
Queued<List<Txn>> recent = fetchRecent().queue(reqQ);
Queued<List<Delivery>> today = DeliveriesToday.fetchAll().queue(reqQ);
reqQ.execute();
```

### What `execute()` does

- **Cache first.** With a cache configured, fresh cache hits are answered locally and not sent.
  Queued reads are cached individually; queued writes invalidate their worksheets as usual.
- **One call per engine.** Everything else for the same engine goes out in one HTTP call, in the
  order it was queued. Clients share that call when they have the same script URL (or the same
  custom transport), access token, retry policy, time zone, mapper and network/failure actions,
  even if they point at different spreadsheets or have different timeouts: the call is then sent
  with the longest timeout, and each client still keeps its own cache. A typical case is
  `liveDB.toBuilder().dbSheetUrl(archiveId).requestTimeout(...)`. Clients that differ in any of
  those settings get one call each.
- **Each request succeeds or fails on its own.** If the engine rejects the combined call, it has
  written nothing; each request is then re-sent alone so only the faulty one fails. A network
  failure fails every request in that call. A request made of several row operations (`upsertAll`) stays
  all-or-nothing.
- **Split only when needed:** `create`, `clear` and `addColumns` (so also repository `deleteAll`)
  go in a call of their own (the engine
  applies them immediately, so they can't be safely re-sent), and a call holds at most 100 operations
  (`new APIRequestsQueue(maxOperationsPerCall)`). Order is kept across the split.
- **Errors.** After every handle is completed, `execute()` throws `QueueExecutionException` if any
  request failed (`failures()` lists them). The successful handles can still be read; `get()` on a
  failed one throws that request's own exception.
- **Single use.** A queue can be executed once; `get()` before `execute()` throws
  `IllegalStateException`.

`APIRequestsQueue` vs `Batch`: a `Batch` is one engine request — all-or-nothing, later operations see
earlier ones, one client. A queue holds independent requests, isolates their failures, uses the
cache, and can span entities and clients.

---

## Automatic request queue (time window)

Alternatively the client can **combine requests made close together on its own**, then hand each
caller its own result. Use this when requests come from places you can't coordinate (concurrent web
requests, async code); use `APIRequestsQueue` when you know what to send together.

```java
SheetProperties.builder()
        ...
        .queueRequests(Duration.ofMillis(20))   // wait up to 20 ms for more requests
        .queueMaxOperations(50)                 // at most 50 operations per HTTP call (default)
        .build();

// or without SheetProperties
GridBase.builder().endpoint(...).requestQueue(Duration.ofMillis(20), 50).build();
```

Off by default. Nothing else changes in your code: results, exceptions and caching behave as if each
request had been sent alone.

### Where the savings come from

**Async calls from one thread.** Fire several requests without waiting, then collect the results:

```java
CompletableFuture<List<Employee>> engineers = Employee.PROPERTIES.worksheet().select()
        .where(eq("Department", "Engineering")).fetchAsync(Employee.class);
CompletableFuture<List<Row>> depts = Department.PROPERTIES.worksheet().select().fetchAsync();
CompletableFuture<RowsResult> added = Employee.PROPERTIES.worksheet().insert(newHire).executeAsync();

// one HTTP call for all three
render(engineers.join(), depts.join(), added.join().rows());
```

Async methods: `executeAsync()` on every operation (insert, update, delete, upsert, clone, select…),
`fetchAsync()` / `fetchAsync(Class)` on selects, and `GridBase.executeAsync(List<Operation>)` /
`executeOneAsync(...)`. They also work without a queue (each runs on a background thread).

**Concurrent callers.** Synchronous calls from different threads — e.g. web requests in a server —
are combined too: each caller blocks until its own result arrives.

**While a call is in flight**, new requests accumulate and go out together in the next call, so
batches grow automatically under load. Plain sequential synchronous code (one call after another on
one thread) gains nothing, and waits up to the window per call.

### Guarantees

- **Order.** Queued requests reach the engine in the order they were made, one HTTP call at a time.
  Inside a combined call the engine runs operations in order, so later requests see earlier writes.
- **Isolation.** Each request keeps its own outcome. If the engine rejects a combined call (e.g. one
  query names a missing column), it has written nothing; the client then re-sends each request
  alone, so only the faulty request fails. This costs extra calls only when something fails.
- **Network failures** (timeout, connection reset) fail every request in that call, exactly as they
  would fail a single request today: a timed-out write may or may not have been committed. Reads are
  retried per the [retry policy](#retries); combined calls containing writes are not.
- **Not queued:** `create`, `clear` and `addColumns` (the engine applies them immediately, so they
  could not be safely re-sent), requests larger than `queueMaxOperations`, and calls made from a
  network hook. These go straight to the network.
- **Explicit batches** (`db.batch()`) are queued as one request and stay all-or-nothing.
- **Cache.** Cache hits are answered without queueing; each queued read is cached as its own entry.
- **Threads.** HTTP calls run on a daemon thread named `gridbase-queue`, so network hooks run
  there; `CompletableFuture` callbacks run on a separate pool, never on the queue thread.

Requests only combine when they go through the same client — the same `GridBase`, or
`SheetProperties` derived by `tabName` only (see [above](#per-entity-configuration-sheetproperties)).

---

## Deployment, auth and errors

- **Endpoint**: the `/exec` URL of the web app deployment (your `deploy.sh` prints it).
  `HttpTransport` follows Apps Script's `302` to `script.googleusercontent.com` with a GET, and does
  not forward `Authorization` to that other host.
- **Access**: with *Who has access: Anyone*, no credentials are needed. For deployments restricted
  to Google accounts, supply an OAuth token: `.accessToken(() -> credentials.getAccessToken())`.
- **An HTML page instead of JSON** (sign-in page, "Script function not found") becomes a
  `TransportException` whose message names the page title and the usual causes.
- **`ServerException`** carries the engine's message, JS exception type, Apps Script stack trace and
  debug entries.
- **Custom transport**: implement `Transport` (one method) for your own HTTP stack or to stub the
  engine in tests (`FakeTransport` in `gridbase/src/test` is an example).

### Enabling `lastUpdated()`

The engine ships **without** Drive access, so deploying it never needs a new approval. To use
`lastUpdated()`, opt in once per deployment:

1. In `appscript/appsscript.json`, enable the Advanced Drive service and list the scopes explicitly
   (listing them keeps Drive access to read-only metadata: file names and dates, never contents):

   ```json
   "dependencies": {
     "enabledAdvancedServices": [{ "userSymbol": "Drive", "serviceId": "drive", "version": "v3" }]
   },
   "oauthScopes": [
     "https://www.googleapis.com/auth/spreadsheets",
     "https://www.googleapis.com/auth/drive.metadata.readonly"
   ]
   ```

2. Push the code, open the script in the Apps Script editor **as the deploying account**, run any
   function and accept the consent screen.
3. Create a new deployment version.

Do step 2 before step 3. Apps Script checks the declared scopes before running anything, so a
deployment whose scopes were never approved answers **every** request, not just `lastUpdated()`,
with an authorization page. The SDK reports that as a `TransportException` ("received an HTML page").
Deploying with clasp does not show the consent screen.

### Retries

`RetryPolicy.defaults()` retries 3 times with back-off, **only for read-only requests** (SELECT,
GET_COLUMNS, GET_LAST_UPDATED), and only for retryable failures: I/O errors, timeouts, HTTP 408/429/5xx, a
non-JSON reply such as the engine's `doGet` text *"SheetEngine Running"* (the request reached the engine as GET), and
engine errors like *"too many times in a short time"* or lock timeouts. A daily-quota error is never retried.
Writes are not retried because a timed-out write may already be committed; opt in with
`RetryPolicy.defaults().retryingWrites(true)` only if duplicates are acceptable.

Redirects: Apps Script answers a POST with a `302` to a one-time `script.googleusercontent.com` link, which the SDK
fetches with GET. When Google instead redirects the POST to another `/exec` address (for example
`/macros/u/0/s/<id>/exec`), the SDK sends the same POST again, since the script did not run on the first hop.
`Authorization` is never sent to a different host.

---

## Engine issues

These are in the Apps Script engine (`appscript/`), not the SDK.
**Redeploy the engine** for the fixes to take effect on a live deployment.

### Fixed

| Issue | Fix | Regression test |
|---|---|---|
| **EQUALS with a JSON number never matched** (`String(cell) === 5`). | `CompiledEqualsPredicate` compares against `String(expectedValue)`. The SDK still sends text, so it works with old deployments too. | `SelectQueryIT.rawNumericEquals` |
| **`IN` compared strictly, unlike `EQUALS`**: a text value never matched a numeric cell, e.g. `in("id", "1733000000000")` missed an id Sheets stored as a number, so deletes/updates by `in(...)` silently touched 0 rows. | `CompiledInPredicate` compares `String(cell)` against `String(value)` for each value, like `EQUALS`. Clients on an old deployment can send each value as text and as a number. | `SelectQueryIT.inTextValueMatchesNumericCell` |
| **`IN` / `BETWEEN` rejected on SELECT** (*Unsupported predicate*). | `RequestValidator.validatePredicate` accepts them and checks the column and values. | `SelectQueryIT.inOnSelect`, `betweenOnSelect` |
| **Deleted rows stayed visible within a batch**, and deleting the same row twice also deleted the next row. | `ExecutionExecutor` skips rows already deleted in the request; `commitDeleted` deletes each sheet row once, bottom-up. | `DeleteIT.deletedRowInvisibleLaterInBatch`, `doubleDeleteInBatchKeepsNeighbour` |
| **No locking** — concurrent requests appending at `getLastRow() + 1` overwrote each other. | `SheetEngine.handlePost` takes `LockService.getScriptLock()` for any request that writes (waits up to `EngineConfig.lockTimeoutMillis`, 30 s). Read-only requests don't wait. | `InsertIT.concurrentInsertsAllLand` |
| **The lock was released before the writes reached the sheet.** Apps Script sends buffered writes when the script ends, so the next writer could still read the old last row and overwrite rows just appended. | `SpreadsheetApp.flush()` runs before `releaseLock()`, on failures too. The response is built after the lock is released. | `InsertIT.concurrentInsertsAllLand` (the race needs a live deployment) |
| **An insert past the sheet's last grid row failed** (*The coordinates of the range are outside the dimensions of the sheet*), e.g. the 1000th row of a new tab. | `WorksheetCommitter` adds the missing rows (`insertRowsAfter`) before appending. | `SchemaOperationsIT.insertPastGridGrowsWorksheet` |
| **UPDATE rewrote the whole row.** Cells in columns it did not change were written back as values, so formulas became static values and text such as `00042` became the number 42. | Only the span of changed columns is written. | — (needs a formula or plain-text cell, which the SDK cannot create) |
| **A failed `save` (now `replaceAllData`) left the sheet empty.** The SDK sent `CLEAR_WORKSHEET` then `INSERT`; the clear applied at once, so an insert failing (e.g. *Unknown column*) left no rows. | New `REPLACE_ALL_DATA` operation: clear and insert in one step, written at commit like other row operations. If anything fails, nothing is written. | `ReplaceAllDataIT.unknownColumnLeavesSheetUntouched` |

Notes on the lock:

- It is a **script** lock, so writes to *different* spreadsheets through the same deployment are
  serialized too. Apps Script has no per-spreadsheet lock for standalone scripts.
- If the wait times out, the engine answers `success:false` with *Lock timeout…*; the SDK treats it
  as retryable. Nothing ran, but writes are still only retried when you opt in with
  `retryingWrites(true)`.
- Reads don't take the lock, so a read that overlaps a write's commit can see it half-applied. The
  commit goes out as one flushed batch, so the window is short, but it is not zero.

Performance on large sheets (engine behaviour; redeploy to get it):

- An INSERT reads only the header row, so its cost does not grow with the sheet. SELECT, UPDATE,
  DELETE, UPSERT and CLONE still read the whole worksheet once per request, in a single read.
- Without `orderBy`, a `limit` stops the scan once enough rows have matched.
- Adjacent updated rows are written in one call, and adjacent deleted rows are removed in one call.
  Scattered rows still cost one Sheets call each, so a bulk update or delete is fastest when the
  matching rows are contiguous.
- The lock is held only while sheet contents are read and written, which helps write throughput when
  several clients write at once.

### Open

- **No authentication.** Anyone holding the URL can read and write every spreadsheet the script can
  reach, by passing any `spreadsheetId`. Consider a shared secret checked against Script Properties
  plus an allow-list of spreadsheet ids. `doPost` cannot read request headers, so the secret has to
  travel in the JSON body; a custom `Transport` can add it before sending.

---

## Building and testing

```bash
mvn test       # unit tests, no network: request contract, response parsing,
               # batching, retries, entity mapping, SheetProperties and network hooks,
               # cache expiry/strategies/invalidation against a temp SQLite file,
               # APIRequestsQueue and the automatic queue (combining, ordering,
               # isolation, cache, threads),
               # and the HTTP redirect flow against an in-process server
mvn package
mvn test -pl gridbase -Dtest='Cache*Test'                       # just the caching suite
mvn test -pl gridbase -Dtest='Cache*Test' -Dhs.cacheBackend=JOURNAL # ... against another store
```

The caching suite (`cachingTests`) runs the real SDK and SQLite cache against an
in-memory fake engine (`FakeSheetsEngine`) that holds real rows and can be edited "behind the SDK's
back", go offline, or reject requests — so tests check data freshness, not only call counts:

| Class | Covers |
|---|---|
| `CacheModeTest` | on/off/default, cached result = network result (types, dates, blanks), what makes queries distinct, shared/separate cache files, restart persistence, hooks skipped on hits, stale-while-fresh |
| `CacheExpiryBehaviourTest` | TTL boundary, default 10 min, daily 1:00 AM / 3:00 PM, midnight crossover, TTL-or-daily, custom rules, CACHE_FIRST vs NETWORK_FIRST after expiry, `purgeExpired` |
| `CacheForceRefreshTest` | `forceRefresh()` bypass + update + new expiry, failure keeps the old entry, async/map/queue, manual `invalidate` / `clear`, NETWORK_FIRST |
| `CacheIsCachedTest` | `isCached()` / `isAllCached()` / `needsNetworkCall()`: hit, `forceRefresh`, expiry, write invalidation, completed, writes, no cache, NETWORK_FIRST, no logging or network |
| `CacheInvalidationTest` | every write kind (17 variants incl. batch, async, queued), scope (worksheet / spreadsheet), failed writes, writes from other clients, read-your-own-writes, read/write order in a queue |
| `CacheBatchingTest` | queued reads cached one by one, only misses sent, all-hit queues, failures not cached, NETWORK_FIRST offline queue, `Batch` as one entry, automatic queue, shared clients |
| `CacheRobustnessTest` | engine errors not cached, closed or unusable cache file, 8 concurrent readers, 3,000-row replies, unicode, per-client time zones |

Integration tests (`*IT`) hit a live deployment and are run explicitly, e.g. `mvn test -Dtest='*IT'`.
`Employee` in the integration tests is the reference example of an entity with its own
`SheetProperties`, network hooks, caching and request queueing.
