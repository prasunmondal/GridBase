package io.github.prasunmondal.gridbase;

import io.github.prasunmondal.gridbase.internal.Compat;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.prasunmondal.gridbase.cache.CacheBackend;
import io.github.prasunmondal.gridbase.cache.CacheExpiry;
import io.github.prasunmondal.gridbase.cache.CacheStrategy;
import io.github.prasunmondal.gridbase.cache.InMemoryResponseCache;
import io.github.prasunmondal.gridbase.cache.JournalResponseCache;
import io.github.prasunmondal.gridbase.cache.ResponseCache;
import io.github.prasunmondal.gridbase.cache.ResponseCache.SheetRef;
import io.github.prasunmondal.gridbase.cache.SqlResponseCache;
import io.github.prasunmondal.gridbase.exception.GridBaseException;
import io.github.prasunmondal.gridbase.exception.ServerException;
import io.github.prasunmondal.gridbase.exception.TransportException;
import io.github.prasunmondal.gridbase.internal.Json;
import io.github.prasunmondal.gridbase.internal.Log;
import io.github.prasunmondal.gridbase.internal.RequestSerializer;
import io.github.prasunmondal.gridbase.internal.ResponseParser;
import io.github.prasunmondal.gridbase.mapping.Repository;
import io.github.prasunmondal.gridbase.result.ExecutionResponse;
import io.github.prasunmondal.gridbase.result.OperationResult;
import io.github.prasunmondal.gridbase.spec.Operation;
import io.github.prasunmondal.gridbase.spec.OperationType;
import io.github.prasunmondal.gridbase.transport.HttpTransport;
import io.github.prasunmondal.gridbase.transport.Transport;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Client for a deployed GridBase engine. Create one per engine deployment and share it:
 * instances are immutable and thread-safe.
 *
 * <pre>{@code
 * GridBase db = GridBase.builder()
 *         .endpoint("https://script.google.com/macros/s/<DEPLOYMENT_ID>/exec")
 *         .defaultSpreadsheetId("1C8rsAWa0Xfp...")
 *         .timeZone(ZoneId.of("Asia/Kolkata"))
 *         .build();
 *
 * List<Row> open = db.worksheet("Orders")
 *         .select()
 *         .where(Filters.eq("status", "OPEN"))
 *         .orderBy("createdAt", Sort.Direction.DESC)
 *         .limit(20)
 *         .fetch();
 * }</pre>
 */
public final class GridBase {

    private static final Log LOG = Log.get(GridBase.class);

    private static final ExecutorService ASYNC = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "gridbase-async");
        t.setDaemon(true);
        return t;
    });

    /** Custom stores of the clients created so far, for {@link #deleteAllCache()}; built-in ones are tracked by their backend. */
    private static final Set<ResponseCache> CUSTOM_CACHES = Collections.newSetFromMap(new WeakHashMap<>());

    private final Transport transport;
    private final ObjectMapper mapper;
    private final ZoneId zone;
    private final String defaultSpreadsheetId;
    private final RetryPolicy retryPolicy;
    private final RequestSerializer serializer;
    private final ResponseParser parser;
    private final List<Consumer<NetworkCall>> preNetworkCallActions;
    private final List<Consumer<NetworkCallResult>> postNetworkCallActions;
    private final List<Consumer<RequestFailure>> failureActions;
    /**
     * Details of requests that failed for good, by their exception, for per-call failure actions. Shared by all
     * clients: a call combined across clients is sent by one of them but reported by the client that queued it.
     */
    private static final Map<RuntimeException, Sent> failedRequests = Collections.synchronizedMap(new WeakHashMap<>());
    /** The web app URL, or {@code null} with a custom transport. */
    private final URI endpoint;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final Supplier<String> accessToken;
    /** The mapper passed to the builder (null for the default), which the serializer is built from. */
    private final ObjectMapper baseMapper;
    private final List<NetworkLogger> cacheLoggers;
    private final ResponseCache cache;
    private final CacheStrategy cacheStrategy;
    private final CacheExpiry cacheExpiry;
    private final Clock clock;
    private final RequestQueue queue;

    private GridBase(Builder b) {
        this.zone = b.zone;
        this.cache = b.cache;
        if (cache != null && !isBuiltIn(cache)) {
            synchronized (CUSTOM_CACHES) {
                CUSTOM_CACHES.add(cache);
            }
        }
        this.cacheStrategy = b.cacheStrategy;
        this.cacheExpiry = b.cacheExpiry;
        this.clock = b.clock;
        this.preNetworkCallActions = Compat.copyOf(b.preNetworkCallActions);
        this.postNetworkCallActions = Compat.copyOf(b.postNetworkCallActions);
        this.failureActions = Compat.copyOf(b.failureActions);
        this.cacheLoggers = Compat.copyOf(b.cacheLoggers);
        this.mapper = Json.mapper(b.objectMapper, b.zone);
        this.defaultSpreadsheetId = b.defaultSpreadsheetId;
        this.retryPolicy = b.retryPolicy;
        this.serializer = new RequestSerializer(mapper, zone);
        this.parser = new ResponseParser(mapper, zone);
        this.baseMapper = b.objectMapper;
        this.endpoint = b.transport != null ? null : b.endpoint;
        this.connectTimeout = b.connectTimeout;
        this.requestTimeout = b.requestTimeout;
        this.accessToken = b.accessToken;
        if (b.transport != null) {
            this.transport = b.transport;
        } else {
            if (b.endpoint == null) {
                throw new IllegalStateException("Either endpoint(...) or transport(...) is required");
            }
            this.transport = HttpTransport.builder(b.endpoint)
                    .connectTimeout(b.connectTimeout)
                    .requestTimeout(b.requestTimeout)
                    .accessToken(b.accessToken)
                    .build();
        }
        this.queue = b.queueWindow == null ? null
                : new RequestQueue(b.queueWindow, b.queueMaxOperations, this::sendCombined,
                b.queueCallbacks != null ? b.queueCallbacks : ASYNC);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Worksheet in the default spreadsheet. */
    public Worksheet worksheet(String name) {
        if (defaultSpreadsheetId == null) {
            throw new IllegalStateException("No defaultSpreadsheetId configured; use worksheet(spreadsheetId, name)");
        }
        return new Worksheet(this, defaultSpreadsheetId, name);
    }

    public Worksheet worksheet(String spreadsheetId, String name) {
        return new Worksheet(this, spreadsheetId, name);
    }

    /** Object-style access for a class annotated with {@code @SheetTable}. */
    public <T> Repository<T> repository(Class<T> entityType) {
        return new Repository<>(this, entityType);
    }

    public Batch batch() {
        return new Batch(this);
    }

    /**
     * Low-level: sends operations as one request and returns the parsed response.
     * Applies the retry policy (reads only, unless configured otherwise). With a cache configured,
     * read-only requests go through it and writes invalidate the worksheets they touch.
     */
    public ExecutionResponse execute(List<Operation> operations) {
        return await(submit(operations, false, false));
    }

    /**
     * Like {@link #execute} but returns immediately. With a request queue configured, requests made
     * close together (from any thread) are sent as one HTTP call; callbacks run on a pool thread.
     */
    public CompletableFuture<ExecutionResponse> executeAsync(List<Operation> operations) {
        return submit(operations, true, false);
    }

    /** Reads skip the cache, go to the network, and replace the cached reply; no stale fallback. */
    ExecutionResponse executeRefreshing(List<Operation> operations) {
        return await(submit(operations, false, true));
    }

    CompletableFuture<ExecutionResponse> executeRefreshingAsync(List<Operation> operations) {
        return submit(operations, true, true);
    }

    /** Executes one operation asynchronously; see {@link #executeAsync}. */
    public <R extends OperationResult> CompletableFuture<R> executeOneAsync(Operation operation, Class<R> resultType) {
        return executeAsync(Compat.listOf(operation)).thenApply(r -> resultType.cast(r.results().get(0)));
    }

    /**
     * Whether the response cache holds a live (unexpired) entry for these operations: they are a
     * cacheable read, a cache is configured, and its entry has not expired. The {@link CacheStrategy}
     * does not matter here; whether {@link #execute} would actually use the entry is
     * {@link #needsNetworkCall}. Uses the same key and expiry rules as {@code execute} and has no side
     * effects: nothing is logged (including to {@link NetworkLogger}s), stored, invalidated or sent.
     * <p>
     * Advisory only: the entry can expire, or be invalidated by a write, at any moment. It reads the
     * cache store (disk for file-backed caches), so call it off the UI thread. A cache read failure
     * gives {@code false}.
     */
    public boolean isCached(List<Operation> operations) {
        Objects.requireNonNull(operations, "operations");
        if (cache == null || operations.isEmpty() || !isCacheable(operations)) {
            return false;
        }
        return isLive(cachedEntry(cacheKey(Compat.copyOf(operations))));
    }

    /**
     * Whether {@link #execute} would send these operations to the network right now, i.e. not answer
     * them from the cache. {@code false} only for a cacheable read with a live entry under
     * {@link CacheStrategy#CACHE_FIRST}; {@code true} for writes, {@code NETWORK_FIRST} (which always
     * tries the network first) and clients without a cache. Side-effect free and advisory, like
     * {@link #isCached}: {@code execute} may still go to the network after this returned {@code false}.
     */
    public boolean needsNetworkCall(List<Operation> operations) {
        return cacheStrategy != CacheStrategy.CACHE_FIRST || !isCached(operations);
    }

    /** The response cache, if one is configured. */
    public Optional<ResponseCache> cache() {
        return Optional.ofNullable(cache);
    }

    /**
     * Erases every cached reply in this client's store, for every spreadsheet and tab. Clients that use
     * the same cache file share the store, so their entries are erased too. Does nothing without a cache;
     * a store failure is thrown.
     */
    public void clearAllCache() {
        if (cache != null) {
            cache.clear();
        }
    }

    /**
     * Erases all cached data in this process: every entry of every response cache store that is open (any
     * client, backend, file, spreadsheet and tab, including custom {@link ResponseCache} stores of clients
     * created so far), and of the default cache file ({@link CacheBackend#defaultFile()}) even when no
     * client has opened it yet. Call it e.g. on logout. Only the cache is touched, never a sheet. Other
     * cache files that are not open in this process are left alone.
     *
     * @throws GridBaseException if a store fails, after every other store was cleared
     */
    public static void deleteAllCache() {
        RuntimeException failure = null;
        try {
            CacheBackend.clearAll();
        } catch (RuntimeException e) {
            failure = e;
        }
        List<ResponseCache> custom;
        synchronized (CUSTOM_CACHES) {
            custom = new ArrayList<>(CUSTOM_CACHES);
        }
        for (ResponseCache store : custom) {
            try {
                store.clear();
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static boolean isBuiltIn(ResponseCache cache) {
        return cache instanceof SqlResponseCache || cache instanceof JournalResponseCache
                || cache instanceof InMemoryResponseCache;
    }

    private CompletableFuture<ExecutionResponse> submit(List<Operation> operations, boolean async, boolean refresh) {
        Objects.requireNonNull(operations, "operations");
        if (operations.isEmpty()) {
            throw new IllegalArgumentException("At least one operation is required");
        }
        List<Operation> ops = Compat.copyOf(operations);
        boolean readOnly = isReadOnly(ops);
        if (cache == null) {
            return fetch(ops, readOnly, async, null).thenApply(Reply::parsed);
        }
        if (!readOnly) {
            return fetch(ops, false, async, (reply, failure) -> invalidateWrites(ops)).thenApply(Reply::parsed);
        }
        if (!isCacheable(ops)) {
            return fetch(ops, true, async, null).thenApply(Reply::parsed);
        }
        CachedRead read = refresh ? refreshing(ops) : lookup(ops);
        if (read.hit()) {
            return now(() -> parser.parse(read.entry().get().reply(), ops));
        }
        return fetch(ops, true, async, (reply, failure) -> {
            if (failure == null) {
                store(read, reply);
            }
        }).handle((reply, failure) -> answerRead(read, reply, failure));
    }

    /**
     * A request for {@link #executeTogether}, on {@code client}; {@code forceRefresh} as in {@link #executeRefreshing}.
     */
    record Planned(GridBase client, List<Operation> operations, boolean forceRefresh) {
    }

    /**
     * Whether requests of this client and {@code other} can travel in one HTTP call: the same engine (endpoint, or
     * the same custom transport) and the same token, retry policy, time zone, mapper and network/failure actions,
     * so the combined call is serialized, retried and reported exactly as each client would have done it. The
     * spreadsheet may differ: every operation names its own. Timeouts may differ: the call is sent by the client
     * with the longest one ({@link #senderOf}).
     */
    boolean canShareCallWith(GridBase other) {
        if (other == this) {
            return true;
        }
        boolean sameEngine = endpoint != null ? endpoint.equals(other.endpoint)
                : other.endpoint == null && transport == other.transport;
        return sameEngine
                && Objects.equals(accessToken, other.accessToken)
                && retryPolicy.equals(other.retryPolicy)
                && zone.equals(other.zone)
                && baseMapper == other.baseMapper
                && preNetworkCallActions.equals(other.preNetworkCallActions)
                && postNetworkCallActions.equals(other.postNetworkCallActions)
                && failureActions.equals(other.failureActions);
    }

    /** The client that sends a call combined across clients: the longest request, then connect, timeout; first on a tie. */
    static GridBase senderOf(List<GridBase> clients) {
        GridBase sender = clients.get(0);
        for (GridBase c : clients) {
            int byRequest = c.requestTimeout.compareTo(sender.requestTimeout);
            if (byRequest > 0 || (byRequest == 0 && c.connectTimeout.compareTo(sender.connectTimeout) > 0)) {
                sender = c;
            }
        }
        return sender;
    }

    /** One request's outcome when several are executed together: exactly one field is non-null. */
    record Outcome<T>(T value, RuntimeException failure) {

        static <T> Outcome<T> of(Supplier<T> work) {
            try {
                return new Outcome<>(work.get(), null);
            } catch (RuntimeException e) {
                return new Outcome<>(null, e);
            }
        }
    }

    /**
     * Executes several independent requests with as few HTTP calls as possible: fresh cache hits are
     * answered locally, the rest are combined (at most {@code maxOperationsPerCall} operations per
     * call, schema operations alone, order kept). Each request gets its own outcome.
     *
     * <p>The requests may be on different clients that {@link #canShareCallWith} each other. Each client answers
     * its own cache hits and keeps its own cache; a call is sent by {@link #senderOf} its clients.</p>
     */
    static List<Outcome<ExecutionResponse>> executeTogether(List<Planned> planned, int maxOperationsPerCall) {
        List<List<Operation>> requests = planned.stream().map(Planned::operations).collect(Compat.toList());
        int n = requests.size();
        List<Outcome<ExecutionResponse>> outcomes = new ArrayList<>(Collections.nCopies(n, null));
        CachedRead[] reads = new CachedRead[n];
        List<Integer> toSend = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            List<Operation> ops = requests.get(i);
            GridBase owner = planned.get(i).client();
            if (owner.cache != null && isCacheable(ops)) {
                CachedRead read = planned.get(i).forceRefresh() ? owner.refreshing(ops) : owner.lookup(ops);
                reads[i] = read;
                if (read.hit()) {
                    outcomes.set(i, Outcome.of(() -> owner.parser.parse(read.entry().get().reply(), ops)));
                    continue;
                }
            }
            toSend.add(i);
        }

        List<List<Integer>> calls = new ArrayList<>();
        List<Integer> current = new ArrayList<>();
        int currentOps = 0;
        for (int i : toSend) {
            List<Operation> ops = requests.get(i);
            boolean alone = hasSchemaOperation(ops) || ops.size() >= maxOperationsPerCall;
            if (!current.isEmpty() && (alone || currentOps + ops.size() > maxOperationsPerCall)) {
                calls.add(current);
                current = new ArrayList<>();
                currentOps = 0;
            }
            if (alone) {
                calls.add(Compat.listOf(i));
            } else {
                current.add(i);
                currentOps += ops.size();
            }
        }
        if (!current.isEmpty()) {
            calls.add(current);
        }

        for (List<Integer> call : calls) {
            GridBase sender = senderOf(call.stream().map(i -> planned.get(i).client()).collect(Compat.toList()));
            List<Outcome<Reply>> replies = sender.sendCombined(call.stream().map(requests::get).collect(Compat.toList()));
            for (int k = 0; k < call.size(); k++) {
                int i = call.get(k);
                Outcome<Reply> reply = replies.get(k);
                List<Operation> ops = requests.get(i);
                GridBase owner = planned.get(i).client();
                if (owner.cache != null && !isReadOnly(ops)) {
                    owner.invalidateWrites(ops);
                }
                if (reads[i] != null) {
                    CachedRead read = reads[i];
                    outcomes.set(i, Outcome.of(() -> owner.finishRead(read, reply.value(), reply.failure())));
                } else if (reply.failure() != null) {
                    outcomes.set(i, new Outcome<>(null, reply.failure()));
                } else {
                    outcomes.set(i, new Outcome<>(reply.value().parsed(), null));
                }
            }
        }
        return outcomes.stream()
                .map(o -> o.failure() == null ? o : new Outcome<ExecutionResponse>(null, rethrowable(o.failure())))
                .collect(Compat.toList());
    }

    /**
     * Sends several requests as one HTTP call and splits the reply per request. If the engine rejects
     * the combined call it has written no row changes, so each request is re-sent alone and only the
     * faulty one fails. Transport failures fail them all.
     */
    List<Outcome<Reply>> sendCombined(List<List<Operation>> requests) {
        if (requests.size() == 1) {
            List<Operation> only = requests.get(0);
            return Compat.listOf(Outcome.of(() -> remote(only, isReadOnly(only))));
        }
        List<Operation> all = new ArrayList<>();
        requests.forEach(all::addAll);
        Reply combined;
        try {
            // a non-retryable engine rejection is not final: each request is re-sent alone below
            combined = remote(all, isReadOnly(all),
                    e -> !(e instanceof ServerException se) || se.isRetryable());
        } catch (ServerException e) {
            if (e.isRetryable()) {
                return requests.stream().map(r -> new Outcome<Reply>(null, e)).collect(Compat.toList());
            }
            LOG.debug(() -> "gridbase combined call rejected ("
                    + e.getMessage() + "); re-sending " + requests.size() + " requests individually");
            return requests.stream().map(r -> Outcome.of(() -> remote(r, isReadOnly(r)))).collect(Compat.toList());
        } catch (RuntimeException e) {
            return requests.stream().map(r -> new Outcome<Reply>(null, e)).collect(Compat.toList());
        }
        List<Outcome<Reply>> out = new ArrayList<>();
        int offset = 0;
        for (List<Operation> r : requests) {
            int from = offset;
            out.add(Outcome.of(() -> slice(combined, from, r)));
            offset += r.size();
        }
        return out;
    }

    static boolean isReadOnly(List<Operation> operations) {
        return operations.stream().allMatch(op -> op.type().isReadOnly());
    }

    static boolean isCacheable(List<Operation> operations) {
        return operations.stream().allMatch(op -> op.type().isCacheable());
    }

    /** Applied by the engine immediately rather than at commit, so never re-sent as part of a retry-alone. */
    static boolean hasSchemaOperation(List<Operation> operations) {
        return operations.stream().anyMatch(op -> op.type() == OperationType.CREATE_WORKSHEET
                || op.type() == OperationType.CLEAR_WORKSHEET || op.type() == OperationType.ADD_COLUMNS);
    }

    private record CachedRead(List<Operation> operations, String key,
                              Optional<ResponseCache.Entry> entry, boolean hit) {
    }

    private CachedRead lookup(List<Operation> operations) {
        String key = cacheKey(operations);
        Optional<ResponseCache.Entry> entry = cachedEntry(key);
        boolean hit = isHit(entry);
        if (hit) {
            LOG.debug(() -> "gridbase cache hit " + key);
        }
        String reason = hit ? null
                : cacheStrategy == CacheStrategy.NETWORK_FIRST ? "network first"
                : entry.isPresent() ? "expired" : "not cached";
        logCache(hit, reason, operations);
        return new CachedRead(operations, key, entry, hit);
    }

    private Optional<ResponseCache.Entry> cachedEntry(String key) {
        Optional<ResponseCache.Entry> read = quietly("read", () -> cache.get(key));
        return read != null ? read : Optional.empty();
    }

    /** Whether {@link #lookup} answers from this entry without the network. */
    private boolean isHit(Optional<ResponseCache.Entry> entry) {
        return cacheStrategy == CacheStrategy.CACHE_FIRST && isLive(entry);
    }

    private boolean isLive(Optional<ResponseCache.Entry> entry) {
        return entry.isPresent() && entry.get().isFresh(clock.instant());
    }

    /** No cache read and nothing to fall back to; the fresh reply is still stored. */
    private CachedRead refreshing(List<Operation> operations) {
        logCache(false, "refresh", operations);
        return new CachedRead(operations, cacheKey(operations), Optional.empty(), false);
    }

    private void logCache(boolean hit, String reason, List<Operation> operations) {
        cacheLoggers.forEach(logger -> logger.cache(hit, reason, operations));
    }

    /** Stores a successful read, or falls back to a stale entry (NETWORK_FIRST) when the network failed. */
    private ExecutionResponse finishRead(CachedRead read, Reply reply, Throwable failure) {
        if (failure == null) {
            store(read, reply);
        }
        return answerRead(read, reply, failure);
    }

    private void store(CachedRead read, Reply reply) {
        Instant cachedAt = clock.instant();
        List<SheetRef> sheets = read.operations().stream()
                .map(op -> new SheetRef(op.spreadsheetId(), op.worksheet())).distinct().collect(Compat.toList());
        quietly("write", () -> {
            cache.put(read.key(), reply.body(), cachedAt, cacheExpiry.expiresAt(cachedAt), sheets);
            return null;
        });
    }

    /** The read's answer once stored (see {@link #store}): the reply, or a stale fallback, or the failure. */
    private ExecutionResponse answerRead(CachedRead read, Reply reply, Throwable failure) {
        if (failure == null) {
            return reply.parsed();
        }
        Throwable cause = unwrap(failure);
        boolean networkFailure = cause instanceof TransportException
                || (cause instanceof GridBaseException e && e.isRetryable());
        if (cacheStrategy == CacheStrategy.NETWORK_FIRST && networkFailure && read.entry().isPresent()) {
            ResponseCache.Entry stale = read.entry().get();
            LOG.warning(() -> "gridbase request failed, serving cached reply from "
                    + stale.cachedAt() + ": " + cause.getMessage());
            logCache(true, "stale, network failed", read.operations());
            return parser.parse(stale.reply(), read.operations());
        }
        throw rethrowable(cause);
    }

    /** Also on failure: a timed-out write may still have been committed by the engine. */
    private void invalidateWrites(List<Operation> operations) {
        operations.stream()
                .filter(op -> !op.type().isReadOnly())
                .map(op -> new SheetRef(op.spreadsheetId(), op.worksheet()))
                .distinct()
                .forEach(s -> quietly("invalidate", () -> cache.invalidate(s.spreadsheetId(), s.worksheet())));
    }

    private static RuntimeException rethrowable(Throwable t) {
        Throwable cause = unwrap(t);
        return cause instanceof RuntimeException r ? r : new CompletionException(cause);
    }

    /** Through the queue when there is one; otherwise on the caller's thread (sync) or a pool thread (async). */
    /**
     * {@code cacheWork} (may be null) sees the reply or failure before the returned future completes.
     * Through the queue it runs on the worker in call order, so a write's invalidation and a read's
     * store from the same combined call apply in the order the engine ran them.
     */
    private CompletableFuture<Reply> fetch(List<Operation> operations, boolean readOnly, boolean async,
                                           BiConsumer<Reply, Throwable> cacheWork) {
        if (queue != null && queue.accepts(operations)) {
            return queue.submit(operations, cacheWork);
        }
        CompletableFuture<Reply> f = async
                ? CompletableFuture.supplyAsync(() -> remote(operations, readOnly), ASYNC)
                : now(() -> remote(operations, readOnly));
        return cacheWork == null ? f : f.whenComplete((reply, failure) -> cacheWork.accept(reply, failure));
    }

    private Reply slice(Reply combined, int offset, List<Operation> operations) {
        String body = parser.slice(combined.body(), offset, operations.size());
        return new Reply(body, parser.parse(body, operations));
    }

    private static <T> CompletableFuture<T> now(Supplier<T> work) {
        try {
            return CompletableFuture.completedFuture(work.get());
        } catch (RuntimeException e) {
            CompletableFuture<T> failed = new CompletableFuture<>();
            failed.completeExceptionally(e);
            return failed;
        }
    }

    private static Throwable unwrap(Throwable t) {
        while (t instanceof CompletionException && t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    /** Waits and rethrows the original exception (e.g. {@code ServerException}), not a wrapper. */
    private static <T> T await(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            Throwable cause = unwrap(e);
            if (cause instanceof RuntimeException r) {
                throw r;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new GridBaseException(String.valueOf(cause.getMessage()), cause, false);
        }
    }

    private String cacheKey(List<Operation> operations) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(serializer.serialize("", operations).getBytes(StandardCharsets.UTF_8));
            return Compat.hex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Cache problems are logged and never fail the request; the network is the source of truth. */
    private <V> V quietly(String what, Supplier<V> work) {
        try {
            return work.get();
        } catch (GridBaseException e) {
            LOG.warning(() -> "gridbase cache " + what + " failed: " + e.getMessage());
            return null;
        }
    }

    record Reply(String body, ExecutionResponse parsed) {
    }

    private Reply remote(List<Operation> operations, boolean readOnly) {
        return remote(operations, readOnly, e -> true);
    }

    /** {@code isFinal} decides whether a failure is reported to the failure actions. */
    private Reply remote(List<Operation> operations, boolean readOnly, Predicate<RuntimeException> isFinal) {
        String requestId = UUID.randomUUID().toString();
        String body = serializer.serialize(requestId, operations);
        long start = System.nanoTime();
        int attempt = 1;

        try {
            for (; ; attempt++) {
                try {
                    LOG.debug(() -> "gridbase request " + requestId + ": " + body);
                    String reply = send(new NetworkCall(requestId, body, attempt));
                    LOG.trace(() -> "gridbase reply " + requestId + ": " + reply);
                    return new Reply(reply, parser.parse(reply, operations));
                } catch (GridBaseException e) {
                    if (!retryPolicy.shouldRetry(e, attempt, readOnly)) {
                        throw e;
                    }
                    Duration delay = retryPolicy.delayAfter(attempt);
                    int failedAttempt = attempt;
                    LOG.warning(() -> "gridbase request " + requestId
                            + " failed (attempt " + failedAttempt + "), retrying in " + delay.toMillis() + " ms: "
                            + e.getMessage());
                    sleep(delay);
                }
            }
        } catch (RuntimeException e) {
            if (isFinal.test(e)) {
                Sent sent = new Sent(requestId, body, readOnly, attempt, Duration.ofNanos(System.nanoTime() - start));
                failedRequests.put(e, sent);
                runFailureActions(failureActions, sent.failure(e));
            }
            throw e;
        }
    }

    /** A failed request without its exception, so the weak map's values do not keep its keys alive. */
    private record Sent(String requestId, String body, boolean readOnly, int attempts, Duration elapsed) {
        RequestFailure failure(RuntimeException e) {
            return new RequestFailure(requestId, body, readOnly, attempts, e, elapsed);
        }
    }

    /**
     * Runs a call's own failure actions for {@code failure}, with the details of the request that threw
     * it, or with no request details if it was thrown before or after any request was sent.
     */
    void reportCallFailure(Throwable failure, List<Operation> operations, List<Consumer<RequestFailure>> actions) {
        if (actions.isEmpty()) {
            return;
        }
        Throwable cause = unwrap(failure);
        RuntimeException e = cause instanceof RuntimeException r ? r
                : new GridBaseException(String.valueOf(cause.getMessage()), cause, false);
        Sent sent = failedRequests.get(e);
        runFailureActions(actions, sent != null ? sent.failure(e)
                : new RequestFailure(null, null, isReadOnly(operations), 0, e, Duration.ZERO));
    }

    /** A failing failure action is logged and never replaces the request's own exception. */
    private static void runFailureActions(List<Consumer<RequestFailure>> actions, RequestFailure failure) {
        for (Consumer<RequestFailure> action : actions) {
            try {
                action.accept(failure);
            } catch (RuntimeException hookError) {
                LOG.warning(() -> "gridbase failure action threw for request " + failure.requestId() + ": "
                        + hookError);
            }
        }
    }

    /** Executes one operation and returns its result, typed. */
    public <R extends OperationResult> R executeOne(Operation operation, Class<R> resultType) {
        return resultType.cast(execute(Compat.listOf(operation)).results().get(0));
    }

    /** The mapper used for rows and entities (configured with the client's time zone). */
    public ObjectMapper objectMapper() {
        return mapper;
    }

    public ZoneId timeZone() {
        return zone;
    }

    public String defaultSpreadsheetId() {
        return defaultSpreadsheetId;
    }

    private String send(NetworkCall call) {
        preNetworkCallActions.forEach(action -> action.accept(call));
        long start = System.nanoTime();
        String reply = null;
        RuntimeException failure = null;
        try {
            reply = transport.send(call.requestBody());
            return reply;
        } catch (RuntimeException e) {
            failure = e;
            throw e;
        } finally {
            NetworkCallResult result = new NetworkCallResult(call, reply, failure,
                    Duration.ofNanos(System.nanoTime() - start));
            postNetworkCallActions.forEach(action -> action.accept(result));
        }
    }

    private static void sleep(Duration d) {
        if (d.isZero() || d.isNegative()) {
            return;
        }
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new GridBaseException("Interrupted while waiting to retry", ie, false);
        }
    }

    public static final class Builder {
        private URI endpoint;
        private Transport transport;
        private String defaultSpreadsheetId;
        private ZoneId zone = ZoneOffset.UTC;
        private ObjectMapper objectMapper;
        private RetryPolicy retryPolicy = RetryPolicy.defaults();
        private Duration connectTimeout = Duration.ofSeconds(10);
        private Duration requestTimeout = Duration.ofSeconds(90);
        private Supplier<String> accessToken;
        private final List<Consumer<NetworkCall>> preNetworkCallActions = new ArrayList<>();
        private final List<Consumer<NetworkCallResult>> postNetworkCallActions = new ArrayList<>();
        private final List<Consumer<RequestFailure>> failureActions = new ArrayList<>();
        final List<NetworkLogger> cacheLoggers = new ArrayList<>();
        private ResponseCache cache;
        private CacheStrategy cacheStrategy;
        private CacheExpiry cacheExpiry;
        private Clock clock = Clock.systemUTC();
        private Duration queueWindow;
        private int queueMaxOperations;
        private Executor queueCallbacks;

        private Builder() {
        }

        /** Tests only: where the automatic queue completes caller futures (default: the async pool). */
        Builder queueCallbacks(Executor callbacks) {
            this.queueCallbacks = Objects.requireNonNull(callbacks, "callbacks");
            return this;
        }

        /**
         * Queue requests for up to {@code window} and send everything queued as one HTTP call (at most
         * {@code maxOperations} operations per call). Off by default.
         */
        public Builder requestQueue(Duration window, int maxOperations) {
            this.queueWindow = Objects.requireNonNull(window, "window");
            this.queueMaxOperations = maxOperations;
            return this;
        }

        /**
         * Cache read-only requests in {@code cache} (any {@link ResponseCache}, e.g.
         * {@code CacheBackend.JOURNAL.open(path)}); writes through this client invalidate affected worksheets.
         */
        public Builder cache(ResponseCache cache, CacheStrategy strategy, CacheExpiry expiry) {
            this.cache = Objects.requireNonNull(cache, "cache");
            this.cacheStrategy = Objects.requireNonNull(strategy, "strategy");
            this.cacheExpiry = Objects.requireNonNull(expiry, "expiry");
            return this;
        }

        /** Clock used to decide cache freshness. Defaults to the system clock; mainly for tests. */
        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        /** The web app's {@code /exec} URL. */
        public Builder endpoint(String url) {
            return endpoint(URI.create(url));
        }

        public Builder endpoint(URI url) {
            this.endpoint = Objects.requireNonNull(url);
            return this;
        }

        /** Replace the HTTP transport entirely (custom auth, testing). Timeouts/token settings are then ignored. */
        public Builder transport(Transport transport) {
            this.transport = Objects.requireNonNull(transport);
            return this;
        }

        public Builder defaultSpreadsheetId(String spreadsheetId) {
            this.defaultSpreadsheetId = spreadsheetId;
            return this;
        }

        /**
         * Time zone of the spreadsheet(s). Used to turn date cells into {@code LocalDate}/{@code LocalDateTime}
         * and to convert {@code LocalDate} filter values. Defaults to UTC.
         */
        public Builder timeZone(ZoneId zone) {
            this.zone = Objects.requireNonNull(zone);
            return this;
        }

        /** Base mapper for entity mapping (copied, then extended with java.time support). */
        public Builder objectMapper(ObjectMapper mapper) {
            this.objectMapper = mapper;
            return this;
        }

        public Builder retryPolicy(RetryPolicy policy) {
            this.retryPolicy = Objects.requireNonNull(policy);
            return this;
        }

        public Builder connectTimeout(Duration timeout) {
            this.connectTimeout = Objects.requireNonNull(timeout);
            return this;
        }

        public Builder requestTimeout(Duration timeout) {
            this.requestTimeout = Objects.requireNonNull(timeout);
            return this;
        }

        /** OAuth access token supplier for deployments restricted to Google accounts. */
        public Builder accessToken(Supplier<String> tokenSupplier) {
            this.accessToken = tokenSupplier;
            return this;
        }

        /** Runs before every HTTP attempt (including retries), in registration order. */
        public Builder preNetworkCall(Consumer<NetworkCall> action) {
            this.preNetworkCallActions.add(Objects.requireNonNull(action));
            return this;
        }

        /** Runs after every HTTP attempt, whether it succeeded or failed, in registration order. */
        public Builder postNetworkCall(Consumer<NetworkCallResult> action) {
            this.postNetworkCallActions.add(Objects.requireNonNull(action));
            return this;
        }

        /**
         * Runs once per request that fails for good (after retries), on the thread that sent it, in
         * registration order. An exception thrown by the action is logged, not propagated.
         */
        public Builder onFailure(Consumer<RequestFailure> action) {
            this.failureActions.add(Objects.requireNonNull(action));
            return this;
        }

        /**
         * Logs every HTTP call (retries included) with {@link NetworkLogger#defaults()}: one red line per
         * request and per reply, plus a green (hit) or red (miss) line per cached read, tagged
         * {@value NetworkLogger#LOGGER_NAME}.
         */
        public Builder logNetworkCalls() {
            return logNetworkCalls(NetworkLogger.defaults());
        }

        /** Logs every HTTP call with {@code logger}, e.g. {@code NetworkLogger.defaults().maxBodyChars(0)}. */
        public Builder logNetworkCalls(NetworkLogger logger) {
            Objects.requireNonNull(logger, "logger");
            cacheLoggers.add(logger);
            preNetworkCall(logger::before);
            return postNetworkCall(logger::after);
        }

        public GridBase build() {
            return new GridBase(this);
        }
    }
}
