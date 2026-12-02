package com.cdp.platform.shared.identity;

import java.util.Objects;

/**
 * One identifier: its type and its normalized value. Two identifiers are equal
 * only when both are (IDN-FR-01).
 */
public record Identifier(IdentifierType type, String value) {

    public Identifier {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(value, "value");
    }

    /** The root a set started by this identifier takes. */
    public String derivedRoot() {
        return type.derivedRoot(value);
    }
}
