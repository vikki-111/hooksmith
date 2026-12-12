package dev.hooksmith.core.delivery;

/**
 * Delivery lifecycle from SPEC.md §8. Terminal states are never claimed again.
 */
public enum DeliveryStatus {
    PENDING,
    SENDING,
    DELIVERED,
    DEAD;

    public boolean isTerminal() {
        return this == DELIVERED || this == DEAD;
    }

    public String dbValue() {
        return name().toLowerCase();
    }

    public static DeliveryStatus fromDb(String value) {
        return valueOf(value.toUpperCase());
    }
}
