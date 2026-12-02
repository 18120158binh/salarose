package com.cdp.platform.shared.identity;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.core.memory.DataInputDeserializer;
import org.apache.flink.core.memory.DataOutputSerializer;
import org.apache.flink.util.Collector;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class MergeRecordSchemaTest {

    private static final MergeRecord RECORD = new MergeRecord("5b1d6f0e-8c3a-3e2f-9d41-0a7c2e9b4f13",
        "2f6a1c9e-0000-3000-8000-000000000001", "7e9d0c1b-0000-3000-8000-000000000000",
        "6b0c8f3e-1d2a-4c55-9a77-1f0e2d3c4b5a", Instant.parse("2026-10-21T10:05:12.400Z"),
        List
            .of(new Identifier(IdentifierType.USER_ID, "usr_1001"),
                new Identifier(IdentifierType.DOMAIN_USERID, "cookie_phone")),
        Instant.parse("2026-10-21T10:05:12.611Z"));

    /** The message of identity-merges.md, Interfaces. */
    @Test
    void theValueIsTheContractsMergeRecord() {
        String json = new String(new MergeRecordSchema().serialize(RECORD), StandardCharsets.UTF_8);

        assertEquals("{\"merge_id\":\"5b1d6f0e-8c3a-3e2f-9d41-0a7c2e9b4f13\","
            + "\"retired_canon_id\":\"2f6a1c9e-0000-3000-8000-000000000001\","
            + "\"winning_canon_id\":\"7e9d0c1b-0000-3000-8000-000000000000\","
            + "\"cause_event_id\":\"6b0c8f3e-1d2a-4c55-9a77-1f0e2d3c4b5a\","
            + "\"cause_event_timestamp\":\"2026-10-21T10:05:12.400Z\","
            + "\"linking_identifiers\":[{\"type\":\"user_id\",\"value\":\"usr_1001\"},"
            + "{\"type\":\"domain_userid\",\"value\":\"cookie_phone\"}],"
            + "\"merged_at\":\"2026-10-21T10:05:12.611Z\"}", json);
    }

    @Test
    void theKeyIsTheRetiredCanonId() {
        assertEquals("2f6a1c9e-0000-3000-8000-000000000001",
            new String(MergeRecordSchema.key(RECORD), StandardCharsets.UTF_8));
    }

    @Test
    void aMessageReadsBackAsTheRecord() {
        MergeRecordSchema schema = new MergeRecordSchema();

        assertEquals(RECORD, schema.deserialize(schema.serialize(RECORD)));
    }

    /** The record crosses the network between the stitcher and its sink. */
    @Test
    void theStreamTypeCarriesTheRecordAcrossTheNetwork() throws Exception {
        TypeSerializer<MergeRecord> serializer = MergeRecordSchema.TYPE.createSerializer(new SerializerConfigImpl());
        DataOutputSerializer out = new DataOutputSerializer(256);
        serializer.serialize(RECORD, out);

        assertEquals(RECORD, serializer.deserialize(new DataInputDeserializer(out.getCopyOfBuffer())));
    }

    @Test
    void aMessageThatDoesNotParseIsDropped() {
        List<MergeRecord> read = new ArrayList<>();
        Collector<MergeRecord> out = new Collector<>() {
            @Override
            public void collect(MergeRecord record) {
                read.add(record);
            }

            @Override
            public void close() {
            }
        };
        MergeRecordSchema schema = new MergeRecordSchema();

        schema.deserialize("not json".getBytes(StandardCharsets.UTF_8), out);
        schema.deserialize("{\"merge_id\":\"m\"}".getBytes(StandardCharsets.UTF_8), out);
        schema.deserialize(schema.serialize(RECORD), out);

        assertEquals(List.of(RECORD), read);
    }
}
