package com.cdp.platform.shared.identity;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

import com.cdp.platform.shared.identity.IdentifierNormalizer.Absent;
import com.cdp.platform.shared.identity.IdentifierNormalizer.Normalized;
import com.cdp.platform.shared.identity.IdentifierNormalizer.Outcome;
import com.cdp.platform.shared.identity.IdentifierNormalizer.Unfit;
import com.cdp.platform.shared.utils.PlaceholderIds;

import static com.cdp.platform.shared.identity.IdentifierType.DOMAIN_USERID;
import static com.cdp.platform.shared.identity.IdentifierType.EMAIL;
import static com.cdp.platform.shared.identity.IdentifierType.PHONE;
import static com.cdp.platform.shared.identity.IdentifierType.USER_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class IdentifierNormalizerTest {

    private static final IdentifierNormalizer VN = new IdentifierNormalizer(PlaceholderIds.DEFAULT, "VN");
    private static final IdentifierNormalizer NO_COUNTRY = new IdentifierNormalizer(PlaceholderIds.DEFAULT, null);

    @Test
    void emailIsTrimmedAndLowercasedAndKeepsItsDotsAndTag() {
        assertEquals(new Normalized(EMAIL, "ann.lee+promo@example.com"),
            VN.normalize(EMAIL, " Ann.Lee+promo@Example.COM "));
    }

    @Test
    void phoneDropsItsPunctuationAndIsWrittenInE164() {
        assertEquals(new Normalized(PHONE, "+84912345678"), VN.normalize(PHONE, "+84 (912) 345-678"));
        assertEquals(new Normalized(PHONE, "+84912345678"), VN.normalize(PHONE, "0084.912.345.678"));
    }

    @Test
    void aNationalNumberIsReadInTheDefaultCountry() {
        assertEquals(new Normalized(PHONE, "+84912345678"), VN.normalize(PHONE, "0912345678"));
    }

    @Test
    void aNationalNumberWithNoDefaultCountryDoesNotFit() {
        assertEquals(new Unfit(PHONE), NO_COUNTRY.normalize(PHONE, "0912345678"));
        assertEquals(new Normalized(PHONE, "+84912345678"), NO_COUNTRY.normalize(PHONE, "+84912345678"));
    }

    @Test
    void aPlaceholderOfAnyTypeIsAbsentAndNotUnfit() {
        for (IdentifierType type : IdentifierType.values()) {
            assertInstanceOf(Absent.class, VN.normalize(type, "unknown"), type.typeName());
            assertInstanceOf(Absent.class, VN.normalize(type, " NULL "), type.typeName());
            assertInstanceOf(Absent.class, VN.normalize(type, "  "), type.typeName());
            assertInstanceOf(Absent.class, VN.normalize(type, null), type.typeName());
        }
    }

    @Test
    void operatorsCanChangeThePlaceholderList() {
        IdentifierNormalizer custom = new IdentifierNormalizer(PlaceholderIds.parse("n/a"), "VN");

        assertInstanceOf(Absent.class, custom.normalize(EMAIL, "N/A"));
        assertEquals(new Unfit(EMAIL), custom.normalize(EMAIL, "unknown"));
    }

    @Test
    void anEmailWithoutExactlyOneAtDoesNotFit() {
        assertEquals(new Unfit(EMAIL), VN.normalize(EMAIL, "ann.example.com"));
        assertEquals(new Unfit(EMAIL), VN.normalize(EMAIL, "ann@lee@example.com"));
    }

    @Test
    void anEmailWithNothingOnOneSideOfItsAtDoesNotFit() {
        assertEquals(new Unfit(EMAIL), VN.normalize(EMAIL, "@x"));
        assertEquals(new Unfit(EMAIL), VN.normalize(EMAIL, "a@"));
        assertEquals(new Unfit(EMAIL), VN.normalize(EMAIL, " @ "));
        assertEquals(new Normalized(EMAIL, "a@b"), VN.normalize(EMAIL, "A@B"));
    }

    @Test
    void aPhoneWithALetterOrMoreThanFifteenDigitsDoesNotFit() {
        assertEquals(new Unfit(PHONE), VN.normalize(PHONE, "+84 abc 345"));
        assertEquals(new Unfit(PHONE), VN.normalize(PHONE, "+1234567890123456"));
        assertEquals(new Normalized(PHONE, "+123456789012345"), VN.normalize(PHONE, "+123456789012345"));
    }

    @Test
    void trackerIdsAreOnlyTrimmedAndKeepTheirCase() {
        assertEquals(new Normalized(USER_ID, "Ab C"), VN.normalize(USER_ID, " Ab C "));
        assertEquals(new Normalized(DOMAIN_USERID, "D1"), VN.normalize(DOMAIN_USERID, "D1\t"));
    }

    @Test
    void identifiersAreEqualOnlyWhenTypeAndNormalizedValueAre() {
        Outcome user = VN.normalize(USER_ID, "abc");
        Outcome device = VN.normalize(DOMAIN_USERID, "abc");

        assertNotEquals(user, device);
        assertEquals(VN.normalize(EMAIL, "A@x.com"), VN.normalize(EMAIL, " a@X.COM"));
    }

    @Test
    void onlyTheTypeTableNamesATypeSoNetworkUseridAndCustomTypesAreIgnored() {
        assertTrue(IdentifierType.fromName("cardcode").isEmpty());
        assertTrue(IdentifierType.fromName("network_userid").isEmpty());
        assertEquals(EMAIL, IdentifierType.fromName("email").orElseThrow());
    }

    @Test
    void anUnknownPhoneRegionStopsTheJobAtStart() {
        assertThrows(IllegalArgumentException.class, () -> new IdentifierNormalizer(PlaceholderIds.DEFAULT, "XX"));
    }

    @Test
    void eachTypeDerivesItsOwnRootAndUserIdKeepsItsPreTypedRoot() {
        assertEquals(UUID.nameUUIDFromBytes("canon:abc".getBytes(StandardCharsets.UTF_8)).toString(),
            USER_ID.derivedRoot("abc"));
        assertEquals(4, Arrays
            .stream(IdentifierType.values())
            .map(type -> type.derivedRoot("abc"))
            .distinct()
            .count());
    }
}
