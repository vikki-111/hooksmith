package dev.hooksmith.worker.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import dev.hooksmith.worker.support.PostgresSupport;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ClaimIT extends PostgresSupport {

    @BeforeEach
    void clean() {
        truncateAll();
    }

    @Test
    void twoWorkersRacingClaimOneRowBetweenThem() throws Exception {
        UUID eventId = insertEvent("order.shipped", "{}");
        UUID endpointId = insertEndpoint("http://localhost:9000/good");
        UUID deliveryId = insertDelivery(eventId, endpointId, "pending", 0, Instant.now().minusSeconds(1), null);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<List<DeliveryRepository.Claimed>> claim = () -> {
            start.await();
            return new DeliveryRepository(jdbc()).claim(5, 2);
        };

        Future<List<DeliveryRepository.Claimed>> a = pool.submit(claim);
        Future<List<DeliveryRepository.Claimed>> b = pool.submit(claim);
        start.countDown();

        List<DeliveryRepository.Claimed> all = new ArrayList<>();
        all.addAll(a.get());
        all.addAll(b.get());
        pool.shutdown();

        assertThat(all).hasSize(1);
        assertThat(all.getFirst().id()).isEqualTo(deliveryId);
        assertThat(all.getFirst().attempt()).isEqualTo(1);

        String status = jdbc().sql("SELECT status FROM deliveries WHERE id = ?")
                .param(deliveryId).query(String.class).single();
        assertThat(status).isEqualTo("sending");
    }

    @Test
    void aClaimedRowIsNotClaimedAgain() {
        UUID eventId = insertEvent("order.shipped", "{}");
        UUID endpointId = insertEndpoint("http://localhost:9000/good");
        insertDelivery(eventId, endpointId, "pending", 0, Instant.now().minusSeconds(1), null);

        DeliveryRepository repository = new DeliveryRepository(jdbc());
        assertThat(repository.claim(5, 2)).hasSize(1);
        assertThat(repository.claim(5, 2)).isEmpty();
    }

    @Test
    void onlyDueRowsAreClaimed() {
        UUID eventId = insertEvent("order.shipped", "{}");
        UUID endpointId = insertEndpoint("http://localhost:9000/good");
        insertDelivery(eventId, endpointId, "pending", 0, Instant.now().plusSeconds(60), null);

        assertThat(new DeliveryRepository(jdbc()).claim(5, 2)).isEmpty();
    }

    @Test
    void terminalRowsAreNeverClaimed() {
        UUID eventId = insertEvent("order.shipped", "{}");
        UUID endpointA = insertEndpoint("http://localhost:9000/delivered");
        UUID endpointB = insertEndpoint("http://localhost:9000/dead");
        insertDelivery(eventId, endpointA, "delivered", 1, null, null);
        insertDelivery(eventId, endpointB, "dead", 5, null, null);

        assertThat(new DeliveryRepository(jdbc()).claim(5, 2)).isEmpty();
    }
}
