package com.cdp.platform.shared.identity;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.apache.flink.api.common.serialization.DeserializationSchema;
import org.apache.flink.api.common.serialization.SerializationSchema;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.util.Collector;

import com.cdp.platform.shared.utils.JacksonMapper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The value of an {@code identity-merges} message: the merge record as JSON,
 * with ISO-8601 times. A message that does not parse is logged and dropped, so
 * it cannot stop a reader.
 */
public final class MergeRecordSchema implements SerializationSchema<MergeRecord>, DeserializationSchema<MergeRecord> {

    public static final TypeInformation<MergeRecord> TYPE = TypeInformation.of(MergeRecord.class);

    private static final long serialVersionUID = 1L;
    private static final Logger LOG = LoggerFactory.getLogger(MergeRecordSchema.class);

    /** The message key: the retired {@code canon_id} (IMG-FR-01). */
    public static byte[] key(MergeRecord record) {
        return record.retiredCanonId().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public byte[] serialize(MergeRecord record) {
        ObjectNode json = JacksonMapper.instance().createObjectNode();
        json.put("merge_id", record.mergeId());
        json.put("retired_canon_id", record.retiredCanonId());
        json.put("winning_canon_id", record.winningCanonId());
        json.put("cause_event_id", record.causeEventId());
        json.put("cause_event_timestamp", record.causeEventTimestamp().toString());
        ArrayNode linking = json.putArray("linking_identifiers");
        for (Identifier identifier : record.linkingIdentifiers()) {
            linking.addObject().put("type", identifier.type().typeName()).put("value", identifier.value());
        }
        json.put("merged_at", record.mergedAt().toString());
        return json.toString().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public MergeRecord deserialize(byte[] message) {
        JsonNode json = JacksonMapper.readTree(new String(message, StandardCharsets.UTF_8));
        List<Identifier> linking = new ArrayList<>();
        for (JsonNode node : json.path("linking_identifiers")) {
            IdentifierType type = IdentifierType
                .fromName(node.path("type").asText())
                .orElseThrow(() -> new IllegalArgumentException("unknown identifier type"));
            linking.add(new Identifier(type, node.path("value").asText()));
        }
        return new MergeRecord(text(json, "merge_id"), text(json, "retired_canon_id"), text(json, "winning_canon_id"),
            text(json, "cause_event_id"), Instant.parse(text(json, "cause_event_timestamp")), linking,
            Instant.parse(text(json, "merged_at")));
    }

    @Override
    public void deserialize(byte[] message, Collector<MergeRecord> out) {
        try {
            out.collect(deserialize(message));
        } catch (RuntimeException e) {
            LOG.warn("Dropping an identity-merges message that does not parse: {}", e.getClass().getSimpleName());
        }
    }

    private static String text(JsonNode json, String field) {
        JsonNode value = json.get(field);
        if (value == null || !value.isTextual()) throw new IllegalArgumentException(field + " is missing");
        return value.asText();
    }

    @Override
    public boolean isEndOfStream(MergeRecord nextElement) {
        return false;
    }

    @Override
    public TypeInformation<MergeRecord> getProducedType() {
        return TYPE;
    }
}
