package dev.hooksmith.worker.delivery;

import dev.hooksmith.worker.config.WorkerProperties;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Returns expired leases to the queue. SPEC.md §5.5. A row whose attempt budget is spent
 * goes dead: no attempt remains and we cannot know whether the receiver processed it.
 */
@Component
public class LeaseReclaimer {

    private final static Logger log = LoggerFactory.getLogger(LeaseReclaimer.class);

    private final DeliveryRepository repository;
    private final WorkerProperties properties;

    public LeaseReclaimer(DeliveryRepository repository, WorkerProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${hooksmith.worker.reclaim-ms}")
    public void reclaim() {
        List<DeliveryRepository.Reclaimed> reclaimed =
                repository.reclaimExpired(properties.maxAttempts(), properties.leaseMs());
        repository.insertLeaseExpiredAttempts(reclaimed);
        for (DeliveryRepository.Reclaimed row : reclaimed) {
            log.warn("reclaimed delivery={} (lease expired, attempt={}) -> {}",
                    row.id(), row.attempt(), row.status());
        }
    }
}
