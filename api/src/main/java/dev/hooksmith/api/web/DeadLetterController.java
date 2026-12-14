package dev.hooksmith.api.web;

import dev.hooksmith.api.event.EventRepository;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator surface for dead deliveries and replay. SCOPE R2: replay reuses the event ID and
 * creates a new delivery row, so a receiver's dedupe on the signed body id still suppresses a
 * duplicate side effect.
 */
@RestController
public class DeadLetterController {

    private final EventRepository repository;

    public DeadLetterController(EventRepository repository) {
        this.repository = repository;
    }

    @GetMapping("/dead")
    public List<Dtos.DeadDeliveryView> listDead(
            @RequestParam(defaultValue = "50") int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        return repository.findDead(bounded).stream()
                .map(row -> new Dtos.DeadDeliveryView(
                        row.id(), row.eventId(), null, row.endpointId(), row.endpointUrl(),
                        row.attemptCount(), row.lastStatus(), row.lastError(), row.createdAt()))
                .toList();
    }

    @GetMapping("/deliveries/{id}")
    public Dtos.DeliveryStateView delivery(@PathVariable UUID id) {
        EventRepository.DeliveryState row = repository.findDelivery(id);
        if (row == null) {
            throw new ApiErrors.NotFoundException("delivery not found");
        }
        return new Dtos.DeliveryStateView(
                row.id(), row.eventId(), null, row.endpointId(), row.endpointUrl(),
                row.status(), row.attemptCount(), row.lastStatus(), row.lastError(), row.createdAt());
    }

    @GetMapping("/deliveries/{id}/attempts")
    public List<Dtos.AttemptView> attempts(@PathVariable UUID id) {
        if (repository.findDelivery(id) == null) {
            throw new ApiErrors.NotFoundException("delivery not found");
        }
        return repository.findAttempts(id).stream()
                .map(row -> new Dtos.AttemptView(
                        row.attempt(), row.startedAt(), row.durationMs(),
                        row.httpStatus(), row.error(), row.outcome()))
                .toList();
    }

    @PostMapping("/deliveries/{id}/replay")
    public Dtos.ReplayResponse replay(@PathVariable UUID id) {
        EventRepository.DeliveryState delivery = repository.findDelivery(id);
        if (delivery == null) {
            throw new ApiErrors.NotFoundException("delivery not found");
        }
        if (!"dead".equals(delivery.status())) {
            throw new ApiErrors.BadRequestException(
                    "only dead deliveries can be replayed; this one is " + delivery.status());
        }
        UUID replayed = repository.replay(id);
        if (replayed == null) {
            // Lost a race with another operator or a concurrent state change.
            throw new ApiErrors.BadRequestException("delivery is no longer dead");
        }
        return new Dtos.ReplayResponse(replayed, id, "pending");
    }
}
