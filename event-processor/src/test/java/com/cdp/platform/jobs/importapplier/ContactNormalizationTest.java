package com.cdp.platform.jobs.importapplier;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.cdp.platform.shared.batch.Tombstones;
import com.cdp.platform.shared.identity.IdentifierNormalizer;
import com.cdp.platform.shared.models.imports.DatasetVersion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;

/**
 * The applier normalizes emails and phones by the identifiers rule (IAP-FR-08,
 * IDN-FR-03), with the default phone country read from the applier's settings
 * (IDN-FR-09).
 */
class ContactNormalizationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void theDefaultCountryIsVietnamAndAShortNumberIsKept() throws Exception {
        RowValidator.Valid valid = validate(Map.of(), "12");

        assertEquals(List.of("+8412"), valid.phones());
        assertEquals(0, valid.phonesDropped());
    }

    @Test
    void aNationalNumberIsReadInTheDefaultCountry() throws Exception {
        RowValidator.Valid valid = validate(Map.of(), "0912 345 678");

        assertEquals(List.of("+84912345678"), valid.phones());
        assertEquals("+84912345678", valid.data().get("phone").asText());
    }

    @Test
    void aBlankDefaultCountryDropsANationalNumberAndKeepsTheRow() throws Exception {
        RowValidator.Valid valid = validate(Map.of("IMPORT_DEFAULT_PHONE_COUNTRY", ""), "0912345678");

        assertEquals(List.of(), valid.phones());
        assertEquals(1, valid.phonesDropped());
    }

    @Test
    void aBlankDefaultCountryStillKeepsANumberWithItsCountry() throws Exception {
        RowValidator.Valid valid = validate(Map.of("IMPORT_DEFAULT_PHONE_COUNTRY", " "), "0084 912 345 678");

        assertEquals(List.of("+84912345678"), valid.phones());
        assertEquals(0, valid.phonesDropped());
    }

    @Test
    void aPhoneWithALetterOrMoreThanFifteenDigitsIsDropped() throws Exception {
        assertEquals(1, validate(Map.of(), "+84 abc 345").phonesDropped());
        assertEquals(1, validate(Map.of(), "+1234567890123456").phonesDropped());
    }

    @Test
    void aPlaceholderOrBlankContactIsAbsentAndCountsNowhere() throws Exception {
        RowValidator.Valid valid = validate(Map.of(), "unknown");

        assertEquals(List.of(), valid.phones());
        assertEquals(0, valid.phonesDropped());
        assertEquals(0, validate(Map.of(), " ").phonesDropped());
    }

    private static RowValidator.Valid validate(Map<String, String> overrides, String phone) throws Exception {
        Map<String, String> env = new HashMap<>(Map
            .of("IMPORT_TOMBSTONE_KEY", "k".repeat(ApplierConfig.MIN_TOMBSTONE_KEY_LENGTH), "IMPORT_DB_HOST", "h",
                "IMPORT_DB_DATABASE", "d", "IMPORT_DB_USER", "u", "IMPORT_DB_PASSWORD", "p", "IMPORTS_BUCKET", "b"));
        env.putAll(overrides);
        ApplierConfig config = ApplierConfig.fromVariables(env, null);
        DatasetVersion version = DatasetVersion
            .parse("00000000-0000-0000-0000-000000000004", 1, "profile",
                JSON
                    .readTree("[{\"name\":\"customer_id\",\"type\":\"string\"},"
                        + "{\"name\":\"phone\",\"type\":\"string\"}]"),
                JSON.readTree("{\"customer_key\":\"customer_id\",\"phone\":[\"phone\"]}"), "snapshot",
                "Asia/Ho_Chi_Minh", ",");
        RowValidator validator = new RowValidator(version,
            new IdentifierNormalizer(config.placeholders(), config.phoneCountry()), config.placeholders(),
            new Tombstones("k".repeat(32), Set.of()), Instant.parse("2026-12-02T00:00:00Z"),
            Limits.DEFAULT.historyLimit(), Limits.DEFAULT.futureLimit());
        Map<String, JsonNode> values = Map.of("customer_id", TextNode.valueOf("c-1"), "phone", TextNode.valueOf(phone));
        return assertInstanceOf(RowValidator.Valid.class, validator.validate(new RawRow(1, false, values, values)));
    }
}
