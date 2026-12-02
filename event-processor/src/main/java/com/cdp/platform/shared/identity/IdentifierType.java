package com.cdp.platform.shared.identity;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

/**
 * An identifier's type. It is part of the identifier, so values of two types
 * never name one entry, and each type derives its root from its own name. Every
 * {@code user_id} derives the root it derived before types were added. The list
 * is fixed: {@code network_userid} and customer types are not identifiers.
 */
public enum IdentifierType {
    USER_ID("user_id", "canon:", 3), DOMAIN_USERID("domain_userid", "canon-domain_userid:", 2), EMAIL("email",
        "canon-email:", 1), PHONE("phone", "canon-phone:", 1);

    private final String typeName;
    private final String rootPrefix;
    private final int priority;

    IdentifierType(String typeName, String rootPrefix, int priority) {
        this.typeName = typeName;
        this.rootPrefix = rootPrefix;
        this.priority = priority;
    }

    /** The type with this name, or empty for any name outside the type table. */
    public static Optional<IdentifierType> fromName(String name) {
        for (IdentifierType type : values()) {
            if (type.typeName.equals(name)) return Optional.of(type);
        }
        return Optional.empty();
    }

    public String typeName() {
        return typeName;
    }

    public int priority() {
        return priority;
    }

    public String key(String value) {
        return value == null ? null : typeName + ":" + value;
    }

    /** The name-based UUID of the root an identifier of this type derives. */
    public String derivedRoot(String value) {
        return UUID.nameUUIDFromBytes((rootPrefix + value).getBytes(StandardCharsets.UTF_8)).toString();
    }
}
