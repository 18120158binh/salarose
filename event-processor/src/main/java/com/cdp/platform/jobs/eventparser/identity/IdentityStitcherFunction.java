package com.cdp.platform.jobs.eventparser.identity;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.apache.flink.api.common.functions.OpenContext;
import org.apache.flink.api.common.state.BroadcastState;
import org.apache.flink.api.common.state.ListState;
import org.apache.flink.api.common.state.ListStateDescriptor;
import org.apache.flink.api.common.state.MapState;
import org.apache.flink.api.common.state.MapStateDescriptor;
import org.apache.flink.api.common.state.ReadOnlyBroadcastState;
import org.apache.flink.api.common.state.ValueState;
import org.apache.flink.api.common.state.ValueStateDescriptor;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.tuple.Tuple2;
import org.apache.flink.streaming.api.functions.co.KeyedBroadcastProcessFunction;
import org.apache.flink.util.Collector;
import org.apache.flink.util.OutputTag;

import com.cdp.platform.jobs.eventparser.identity.IdentityGraph.Resolution;
import com.cdp.platform.shared.config.DatabaseConfig;
import com.cdp.platform.shared.db.repositories.IdentityGraphRepository;
import com.cdp.platform.shared.identity.Identifier;
import com.cdp.platform.shared.identity.IdentifierType;
import com.cdp.platform.shared.identity.MergeRecord;
import com.cdp.platform.shared.identity.MergeRecordSchema;
import com.cdp.platform.shared.models.ParsedEvent;
import com.cdp.platform.shared.models.db.IdentityGraphRow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves each event's {@code canon_id} through the identity graph (decision
 * 0060). A device caches its live root and the identifiers it resolved into
 * it, and the merges read back from {@code identity-merges} move that root to
 * its winner.
 */
public class IdentityStitcherFunction
    extends
        KeyedBroadcastProcessFunction<String, ParsedEvent, MergeRecord, ParsedEvent> {

    /**
     * The {@code identity_graph} row of each event with a {@code domain_userid}
     * whose resolution can change the row.
     */
    public static final OutputTag<IdentityGraphRow> DEVICE_MAPPINGS = new OutputTag<>("identity-graph-rows",
        TypeInformation.of(IdentityGraphRow.class));

    /** Each merge the graph recorded or found recorded for a replayed event. */
    public static final OutputTag<MergeRecord> MERGES = new OutputTag<>("identity-merges", MergeRecordSchema.TYPE);

    /** Retired root to its winner and the merge's {@code merged_at} in millis. */
    public static final MapStateDescriptor<String, Tuple2<String, Long>> RETIRED_ROOTS = new MapStateDescriptor<>(
        "identity-retired-roots", Types.STRING, Types.TUPLE(Types.STRING, Types.LONG));

    private static final long serialVersionUID = 1L;
    private static final Logger LOG = LoggerFactory.getLogger(IdentityStitcherFunction.class);
    /**
     * IDS-NFR-03: a device's cache expires this long after its last event. The
     * broadcast keeps a merge as long.
     */
    static final Duration STATE_TTL = Duration.ofDays(7);
    // A device's expiry timer fires on the first hour boundary after it is due,
    // so that a busy device moves its timer at most once an hour.
    private static final long EXPIRY_TIMER_GRANULARITY = Duration.ofHours(1).toMillis();
    // A waiting key checks its read after 1 ms, then backs off to every 50 ms.
    private static final long FIRST_POLL_DELAY_MS = 1;
    private static final long MAX_POLL_DELAY_MS = 50;
    private static final int MAX_READS_IN_FLIGHT = 100;

    private final DatabaseConfig database;
    private transient ValueState<String> cachedRoot;
    // Keys are type:value.
    private transient MapState<String, Boolean> cachedIdentifiers;
    private transient ValueState<Long> writtenAt;
    // The events of a key that wait for its read, oldest first. They are in state,
    // so a restart reads again for the first of them.
    private transient ListState<ParsedEvent> pendingEvents;
    private transient Map<String, InFlight> readsInFlight;
    private transient Executor lookupExecutor;
    private transient ExecutorService lookupThreads;
    private transient IdentityGraphRepository pool;
    private transient IdentityGraph graph;
    private transient RefusedMerges refusedMerges;

    /**
     * @param database
     *            the primary that holds the identity graph
     */
    public IdentityStitcherFunction(DatabaseConfig database) {
        this.database = database;
    }

    /**
     * Whether the event has a {@code domain_userid} or a {@code user_id}. An event
     * with neither has no {@code canon_id}, so it skips the stitcher.
     */
    public static boolean hasIdentifier(ParsedEvent event) {
        return event.domainUserid() != null || event.userId() != null;
    }

    /**
     * The key the stitcher runs under: the event's device, else its user. Only
     * events that {@link #hasIdentifier} have one.
     */
    public static String keyOf(ParsedEvent event) {
        return event.domainUserid() != null ? event.domainUserid() : event.userId();
    }

    @Override
    public void open(OpenContext openContext) throws Exception {
        super.open(openContext);
        cachedRoot = getRuntimeContext().getState(new ValueStateDescriptor<>("identity-cached-root", Types.STRING));
        cachedIdentifiers = getRuntimeContext()
            .getMapState(new MapStateDescriptor<>("identity-cached-identifiers", Types.STRING, Types.BOOLEAN));
        writtenAt = getRuntimeContext().getState(new ValueStateDescriptor<>("identity-written-at", Types.LONG));
        pendingEvents = getRuntimeContext()
            .getListState(new ListStateDescriptor<>("identity-pending-events", TypeInformation.of(ParsedEvent.class)));
        pool = openIdentityRepository();
        graph = new IdentityGraph(openGraphStore(), Instant::now);
        lookupExecutor = openLookupExecutor();
        readsInFlight = new HashMap<>();
        refusedMerges = new RefusedMerges(getRuntimeContext().getMetricGroup());
    }

    @Override
    public void processElement(ParsedEvent value, ReadOnlyContext context, Collector<ParsedEvent> out)
        throws Exception {
        // A key's events keep their order: while one waits for its read, the ones
        // after it wait too.
        if (pendingEvents.get().iterator().hasNext()) {
            pendingEvents.add(value);
            return;
        }
        if (!publishOrRead(value, null, context, out)) pendingEvents.add(value);
    }

    @Override
    public void processBroadcastElement(MergeRecord record, Context context, Collector<ParsedEvent> out)
        throws Exception {
        BroadcastState<String, Tuple2<String, Long>> retired = context.getBroadcastState(RETIRED_ROOTS);
        long oldest = context.currentProcessingTime() - STATE_TTL.toMillis();
        List<String> expired = new ArrayList<>();
        for (Map.Entry<String, Tuple2<String, Long>> entry : retired.entries()) {
            if (entry.getValue().f1 < oldest) expired.add(entry.getKey());
        }
        for (String root : expired) {
            retired.remove(root);
        }
        long mergedAt = record.mergedAt().toEpochMilli();
        if (mergedAt >= oldest) retired.put(record.retiredCanonId(), Tuple2.of(record.winningCanonId(), mergedAt));
    }

    @Override
    public void onTimer(long timestamp, OnTimerContext context, Collector<ParsedEvent> out) throws Exception {
        Long lastWrite = writtenAt.value();
        if (lastWrite != null && timestamp == expiryTimer(lastWrite)) clearDevice();

        if (!pendingEvents.get().iterator().hasNext()) return;
        String key = context.getCurrentKey();
        InFlight inFlight = readsInFlight.get(key);
        if (inFlight == null) {
            // The read was lost in a restart. The events wait in state, so read again.
            publishPending(null, context, out);
        } else if (timestamp != inFlight.nextPoll()) {
            return;
        } else if (!inFlight.read().isDone()) {
            long delay = Math.min(inFlight.pollDelay() * 2, MAX_POLL_DELAY_MS);
            long nextPoll = context.timerService().currentProcessingTime() + delay;
            readsInFlight.put(key, new InFlight(inFlight.read(), delay, nextPoll));
            context.timerService().registerProcessingTimeTimer(nextPoll);
        } else {
            readsInFlight.remove(key);
            publishPending(inFlight, context, out);
        }
    }

    /**
     * Publishes the key's waiting events in order, the first with the read that
     * completed for it, until one needs a read of its own.
     */
    private void publishPending(InFlight completed, ReadOnlyContext context, Collector<ParsedEvent> out)
        throws Exception {
        List<ParsedEvent> waiting = new ArrayList<>();
        pendingEvents.get().forEach(waiting::add);
        InFlight read = completed;
        for (int next = 0; next < waiting.size(); next++) {
            if (!publishOrRead(waiting.get(next), read, context, out)) {
                pendingEvents.update(waiting.subList(next, waiting.size()));
                return;
            }
            read = null;
        }
        pendingEvents.clear();
    }

    /**
     * Resolves and publishes one event, or starts the graph resolution it needs
     * and returns false. A resolution that is already complete is used at once.
     */
    private boolean publishOrRead(ParsedEvent value, InFlight completed, ReadOnlyContext context,
        Collector<ParsedEvent> out) throws Exception {
        List<Identifier> identifiers = identifiersOf(value);
        // Only a device caches its root. An event without one reads the graph on
        // every event (decision 0012).
        boolean device = value.domainUserid() != null;
        long now = context.timerService().currentProcessingTime();
        ReadOnlyBroadcastState<String, Tuple2<String, Long>> retired = context.getBroadcastState(RETIRED_ROOTS);
        String stored = device ? cachedRoot(now) : null;
        String cached = stored == null ? null : live(stored, retired);

        if (completed == null && cached != null && allCached(identifiers)) {
            // IDS-NFR-03: the cache lives 7 days past the device's last event.
            recordWrite(now, context);
            if (!cached.equals(stored)) {
                cachedRoot.update(cached);
                context.output(DEVICE_MAPPINGS, new IdentityGraphRow(value.domainUserid(), value.userId(), cached));
            }
            out.collect(value.withCanonId(cached));
            return true;
        }

        CompletableFuture<Resolution> read = completed == null ? null : completed.read();
        if (read == null) {
            read = startResolve(identifiers, value.eventId(), eventTime(value, now));
            if (!read.isDone()) {
                long nextPoll = now + FIRST_POLL_DELAY_MS;
                readsInFlight.put(context.getCurrentKey(), new InFlight(read, FIRST_POLL_DELAY_MS, nextPoll));
                context.timerService().registerProcessingTimeTimer(nextPoll);
                return false;
            }
        }

        Resolution resolution;
        try {
            resolution = read.join();
        } catch (CompletionException failure) {
            if (!(failure.getCause() instanceof SQLException sqlFailure)) throw failure;
            if (sqlFailure instanceof IdentityGraph.Failed partial) {
                partial.committed().forEach(record -> context.output(MERGES, record));
            }
            // IDS-FR-09: keep nothing and record no merge, so the next event reads again.
            LOG
                .warn("Failed to resolve through the identity graph; the event's canon_id is not kept: {}",
                    sqlFailure.getMessage());
            Identifier anchor = identifiers.getFirst();
            boolean fromCache = cached != null && cachedIdentifiers.contains(anchor.type().key(anchor.value()));
            out.collect(value.withCanonId(fromCache ? cached : anchor.derivedRoot()));
            return true;
        }

        resolution.merges().forEach(record -> context.output(MERGES, record));
        resolution.republished().forEach(record -> context.output(MERGES, record));
        resolution.refusals().forEach(refusedMerges::refused);
        String root = live(resolution.canonId(), retired);
        if (device) {
            // A refused link leaves an identifier of the event in another set, so the
            // cache would resolve it wrongly. The next event reads the graph again.
            if (resolution.refusals().isEmpty()) cache(root, identifiers, stored, cached);
            recordWrite(now, context);
            context.output(DEVICE_MAPPINGS, new IdentityGraphRow(value.domainUserid(), value.userId(), root));
        }
        out.collect(value.withCanonId(root));
        return true;
    }

    /** The event's identifiers, highest priority first. */
    private static List<Identifier> identifiersOf(ParsedEvent event) {
        List<Identifier> identifiers = new ArrayList<>(2);
        if (event.userId() != null) identifiers.add(new Identifier(IdentifierType.USER_ID, event.userId()));
        if (event.domainUserid() != null) {
            identifiers.add(new Identifier(IdentifierType.DOMAIN_USERID, event.domainUserid()));
        }
        identifiers.sort(Comparator.comparingInt((Identifier id) -> id.type().priority()).reversed());
        return identifiers;
    }

    private static Instant eventTime(ParsedEvent event, long now) {
        Long millis = event.eventTimestamp() != null ? event.eventTimestamp() : event.collectorTimestamp();
        return Instant.ofEpochMilli(millis != null ? millis : now);
    }

    /**
     * Follows the broadcast merges from a root to one they do not retire. A root
     * is retired once (IDG-FR-12), so the chain ends.
     */
    private static String live(String root, ReadOnlyBroadcastState<String, Tuple2<String, Long>> retired)
        throws Exception {
        String current = root;
        for (Tuple2<String, Long> next = retired.get(current); next != null; next = retired.get(current)) {
            current = next.f0;
        }
        return current;
    }

    private boolean allCached(List<Identifier> identifiers) throws Exception {
        for (Identifier identifier : identifiers) {
            if (!cachedIdentifiers.contains(identifier.type().key(identifier.value()))) return false;
        }
        return true;
    }

    /**
     * Adds the event's identifiers to the cached set when they resolved into it,
     * else replaces the cache with the new root and them.
     */
    private void cache(String root, List<Identifier> identifiers, String stored, String cached) throws Exception {
        if (!root.equals(cached)) cachedIdentifiers.clear();
        if (!root.equals(stored)) cachedRoot.update(root);
        for (Identifier identifier : identifiers) {
            cachedIdentifiers.put(identifier.type().key(identifier.value()), true);
        }
    }

    /**
     * Starts a resolution on the lookup threads. With {@link #MAX_READS_IN_FLIGHT}
     * running, waits for one of them first, so a slow database slows the stream
     * instead of queuing work without bound.
     */
    private CompletableFuture<Resolution> startResolve(List<Identifier> identifiers, String eventId,
        Instant eventTime) {
        CompletableFuture<?>[] running = readsInFlight
            .values()
            .stream()
            .map(InFlight::read)
            .filter(read -> !read.isDone())
            .toArray(CompletableFuture[]::new);
        if (running.length >= MAX_READS_IN_FLIGHT) {
            CompletableFuture.anyOf(running).exceptionally(failure -> null).join();
        }

        return CompletableFuture.supplyAsync(() -> {
            try {
                return graph.resolve(identifiers, eventId, eventTime);
            } catch (SQLException failure) {
                throw new CompletionException(failure);
            }
        }, lookupExecutor);
    }

    /** A graph resolution that a key's first waiting event needs. */
    private record InFlight(CompletableFuture<Resolution> read, long pollDelay, long nextPoll) {
    }

    /**
     * The primary's pool, {@code IDENTITY_LOOKUP_CONCURRENCY} connections. Tests
     * replace it to run without Postgres.
     */
    IdentityGraphRepository openIdentityRepository() {
        return IdentityGraphRepository.open(database);
    }

    /**
     * The graph in the primary, whose statements wait for Postgres as long as for
     * a connection (IDS-NFR-05). Tests replace it with one in memory.
     */
    GraphStore openGraphStore() {
        return new PostgresGraphStore(pool.dataSource(), pool.lookupTimeoutMillis());
    }

    /**
     * The threads that resolve through the graph, one per pooled connection.
     * Tests replace it to resolve on the stream's thread.
     */
    Executor openLookupExecutor() {
        lookupThreads = Executors.newFixedThreadPool(pool.lookupConcurrency(), runnable -> {
            Thread thread = new Thread(runnable, "identity-lookup");
            thread.setDaemon(true);
            return thread;
        });
        return lookupThreads;
    }

    /**
     * The device's cached root, or null. A cache past its TTL reads as empty,
     * also before its timer fires.
     */
    private String cachedRoot(long now) throws Exception {
        Long lastWrite = writtenAt.value();
        if (lastWrite != null && now >= lastWrite + STATE_TTL.toMillis()) clearDevice();
        return cachedRoot.value();
    }

    /** Moves the device's expiry to {@link #STATE_TTL} from now. */
    private void recordWrite(long now, ReadOnlyContext context) throws Exception {
        Long lastWrite = writtenAt.value();
        long timer = expiryTimer(now);
        if (lastWrite == null || expiryTimer(lastWrite) != timer) {
            if (lastWrite != null) context.timerService().deleteProcessingTimeTimer(expiryTimer(lastWrite));
            context.timerService().registerProcessingTimeTimer(timer);
        }
        writtenAt.update(now);
    }

    private static long expiryTimer(long lastWrite) {
        long due = lastWrite + STATE_TTL.toMillis();
        return (due / EXPIRY_TIMER_GRANULARITY + 1) * EXPIRY_TIMER_GRANULARITY;
    }

    private void clearDevice() {
        cachedRoot.clear();
        cachedIdentifiers.clear();
        writtenAt.clear();
    }

    @Override
    public void close() throws Exception {
        if (lookupThreads != null) {
            lookupThreads.shutdownNow();
            lookupThreads = null;
        }
        if (pool != null) {
            pool.close();
            pool = null;
        }
        super.close();
    }
}
