package dev.hooksmith.core.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class DeliveryStatusTest {

    @Test
    void roundTripsThroughDbValue() {
        for (DeliveryStatus status : DeliveryStatus.values()) {
            assertThat(DeliveryStatus.fromDb(status.dbValue())).isEqualTo(status);
        }
    }

    @Test
    void onlyDeliveredAndDeadAreTerminal() {
        assertThat(DeliveryStatus.PENDING.isTerminal()).isFalse();
        assertThat(DeliveryStatus.SENDING.isTerminal()).isFalse();
        assertThat(DeliveryStatus.DELIVERED.isTerminal()).isTrue();
        assertThat(DeliveryStatus.DEAD.isTerminal()).isTrue();
    }
}
