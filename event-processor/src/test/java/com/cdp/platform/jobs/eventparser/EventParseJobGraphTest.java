package com.cdp.platform.jobs.eventparser;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.CoreOptions;
import org.apache.flink.runtime.OperatorIDPair;
import org.apache.flink.runtime.jobgraph.JobGraph;
import org.apache.flink.streaming.api.graph.StreamGraph;
import org.apache.flink.streaming.api.graph.StreamNode;
import org.apache.flink.streaming.api.operators.SimpleOperatorFactory;
import org.apache.flink.streaming.api.operators.StreamOperatorFactory;
import org.apache.flink.streaming.api.operators.TwoInputStreamOperator;
import org.apache.flink.streaming.runtime.operators.sink.SinkWriterOperatorFactory;
import org.apache.flink.streaming.util.KeyedTwoInputStreamOperatorTestHarness;
import org.apache.flink.util.InstantiationUtil;

import com.cdp.platform.jobs.eventparser.identity.IdentityStitcherFunction;
import com.cdp.platform.shared.config.DatabaseConfig;
import com.cdp.platform.shared.db.repositories.CdcStreamOrder;
import com.cdp.platform.shared.identity.MergeRecord;
import com.cdp.platform.shared.models.ParsedEvent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class EventParseJobGraphTest {

    private static final DatabaseConfig DATABASE = new DatabaseConfig("postgres", "5432", "cdp", "unused", "cdp",
        "jdbc:postgresql://postgres:5432/cdp", "jdbc:postgresql://postgres-replica:5432/cdp", 10);

    /**
     * Each CDC source runs on one subtask, and its changes reach every broadcast
     * through forward channels on one subtask, so no change overtakes an earlier
     * one.
     */
    @Test
    void everyCdcStreamKeepsItsLogOrder() {
        assertEquals(List.of(),
            CdcStreamOrder.breaks(EventParseJob.buildPipeline(DATABASE, CdcStreamOrder.settings())));
    }

    /**
     * A savepoint holds an entry for every operator, stateless ones included, and
     * an operator without a uid gets an id generated from the shape of the graph,
     * so any change to the graph would strand its entry.
     */
    @Test
    void everyOperatorHasAnExplicitUid() {
        StreamGraph graph = EventParseJob.buildPipeline(DATABASE, new Configuration()).getStreamGraph();

        List<String> withoutUid = graph
            .getStreamNodes()
            .stream()
            .filter(node -> node.getTransformationUID() == null)
            .map(StreamNode::getOperatorName)
            .sorted()
            .toList();

        assertEquals(List.of(), withoutUid);
    }

    /** The id Flink generated for the source before the job had a schema gate. */
    @Test
    void theKafkaSourceKeepsTheIdItHadBeforeTheSchemaGate() {
        for (int parallelism : List.of(1, 2, 8)) {
            Configuration settings = new Configuration();
            settings.set(CoreOptions.DEFAULT_PARALLELISM, parallelism);
            JobGraph job = EventParseJob.buildPipeline(DATABASE, settings).getStreamGraph().getJobGraph();

            Optional<String> carried = job
                .getVerticesSortedTopologicallyFromSources()
                .stream()
                .flatMap(vertex -> vertex.getOperatorIDs().stream())
                .filter(operator -> "snowplow-good-source".equals(operator.getUserDefinedOperatorUid()))
                .map(OperatorIDPair::getUserDefinedOperatorID)
                .flatMap(Optional::stream)
                .map(id -> id.toHexString())
                .findFirst();

            assertEquals(Optional.of("cbc357ccb763df2852fee8c4fc7d55f2"), carried, "parallelism " + parallelism);
        }
    }

    /**
     * The ids that the stateful operators had before the parser became a
     * DataStream function, so a savepoint from then restores their state. The
     * values were read from the job graph of both versions at parallelism 2. The
     * stitcher is left out: it took a new id with the identity graph, so a restore
     * with allowNonRestoredState drops its old state. The identity_graph sink is
     * gone: its writer kept no state, so a savepoint holds nothing for it.
     */
    @Test
    void theStatefulOperatorsKeepTheirIdsAcrossTheTypedParser() {
        Map<String, String> expected = new TreeMap<>(Map
            .of("snowplow-good-source", "cbc357ccb763df2852fee8c4fc7d55f2", "catalog-events-source",
                "3eb22acf4dcb1565771c82c6c474f37c", "catalog-attributes-source", "8d4adc0f5c5f12c9da46d733d6bce264",
                "catalog-schema-gate", "2660f294e5ff6612d136e35a8fffb3fc"));
        Configuration settings = new Configuration();
        settings.set(CoreOptions.DEFAULT_PARALLELISM, 2);
        JobGraph job = EventParseJob.buildPipeline(DATABASE, settings).getStreamGraph().getJobGraph();

        Map<String, String> actual = new TreeMap<>();
        job
            .getVerticesSortedTopologicallyFromSources()
            .stream()
            .flatMap(vertex -> vertex.getOperatorIDs().stream())
            .filter(operator -> operator.getUserDefinedOperatorUid() != null)
            .filter(operator -> expected.containsKey(operator.getUserDefinedOperatorUid()))
            .forEach(operator -> actual
                .put(operator.getUserDefinedOperatorUid(), operator
                    .getUserDefinedOperatorID()
                    .orElse(operator.getGeneratedOperatorID())
                    .toHexString()));

        assertEquals(expected, actual);
    }

    @Test
    void theJobNoLongerWritesIdentityGraph() {
        Configuration settings = new Configuration();
        settings.set(CoreOptions.DEFAULT_PARALLELISM, 2);
        JobGraph job = EventParseJob.buildPipeline(DATABASE, settings).getStreamGraph().getJobGraph();

        assertTrue(job
            .getVerticesSortedTopologicallyFromSources()
            .stream()
            .flatMap(vertex -> vertex.getOperatorIDs().stream())
            .noneMatch(operator -> "postgres-identity-graph-sink".equals(operator.getUserDefinedOperatorUid())));
    }

    @Test
    void droppedPayloadsAndEventsGoToTheDeadLetterSink() {
        StreamGraph graph = EventParseJob.buildPipeline(DATABASE, new Configuration()).getStreamGraph();

        StreamNode writer = graph
            .getStreamNodes()
            .stream()
            .filter(node -> node.getOperatorFactory() instanceof SinkWriterOperatorFactory)
            .filter(node -> "dead-letter-sink".equals(node.getTransformationUID()))
            .findFirst()
            .orElseThrow();
        List<String> inputs = writer
            .getInEdges()
            .stream()
            .map(edge -> graph.getStreamNode(edge.getSourceId()).getTransformationUID())
            .sorted()
            .toList();

        assertEquals(List.of("catalog-schema-gate", "parse-api-events", "parse-snowplow-events"), inputs);
    }

    /**
     * The stitcher reaches the task manager as Flink ships it, and opens its lookup
     * pool there from the job's database settings. The test sets no {@code DB_}
     * variables, like a task manager that has none.
     */
    @Test
    void theStitcherOpensItsLookupPoolFromTheJobsDatabaseSettings() throws Exception {
        StreamGraph graph = EventParseJob.buildPipeline(DATABASE, new Configuration()).getStreamGraph();
        TwoInputStreamOperator<ParsedEvent, MergeRecord, ParsedEvent> stitcher = twoInputs(
            InstantiationUtil.clone(operatorFactory(graph, "identity-stitcher-graph")));

        try (var harness = new KeyedTwoInputStreamOperatorTestHarness<String, ParsedEvent, MergeRecord, ParsedEvent>(
            stitcher, IdentityStitcherFunction::keyOf, null, Types.STRING)) {
            assertDoesNotThrow(harness::open);
        }
    }

    /** The stitcher writes each merge to identity-merges and reads them back. */
    @Test
    void theStitcherWritesMergesToTheirTopicAndReadsThemBack() {
        StreamGraph graph = EventParseJob.buildPipeline(DATABASE, new Configuration()).getStreamGraph();

        assertEquals(List.of("identity-stitcher-graph"), inputsOf(graph, "identity-merges-sink"));
        assertTrue(inputsOf(graph, "identity-stitcher-graph").contains("identity-merges-source"));
    }

    private static List<String> inputsOf(StreamGraph graph, String uid) {
        StreamNode node = graph
            .getStreamNodes()
            .stream()
            .filter(candidate -> uid.equals(candidate.getTransformationUID()))
            .findFirst()
            .orElseThrow();
        return node
            .getInEdges()
            .stream()
            .map(edge -> graph.getStreamNode(edge.getSourceId()).getTransformationUID())
            .sorted()
            .toList();
    }

    @SuppressWarnings("unchecked")
    private static TwoInputStreamOperator<ParsedEvent, MergeRecord, ParsedEvent> twoInputs(
        StreamOperatorFactory<ParsedEvent> factory) {
        return (TwoInputStreamOperator<ParsedEvent, MergeRecord, ParsedEvent>) ((SimpleOperatorFactory<ParsedEvent>) factory)
            .getOperator();
    }

    @SuppressWarnings("unchecked")
    private static StreamOperatorFactory<ParsedEvent> operatorFactory(StreamGraph graph, String uid) {
        return (StreamOperatorFactory<ParsedEvent>) graph
            .getStreamNodes()
            .stream()
            .filter(node -> uid.equals(node.getTransformationUID()))
            .findFirst()
            .orElseThrow()
            .getOperatorFactory();
    }
}
