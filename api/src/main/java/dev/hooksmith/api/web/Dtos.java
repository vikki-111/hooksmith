package dev.hooksmith.api.web;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Request and response bodies for the api. Shapes are fixed by SPEC.md §3. */
public final class Dtos {

    private Dtos() {
    }

    public record CreateEndpointRequest(@NotBlank String url) {
    }

    public record CreateEndpointResponse(UUID id, String url, String secret, Instant createdAt) {
    }

    public record CreateEventRequest(
            @NotBlank @jakarta.validation.constraints.Pattern(regexp = "[A-Za-z0-9._-]{1,100}") String type,
            @NotNull Object data) {
    }

    public record CreateEventResponse(UUID id, int deliveries) {
    }

    public record EventView(UUID id, String type, Instant createdAt, Object payload) {
    }

    public record DeliveryView(
            UUID id,
            UUID endpointId,
            String endpointUrl,
            String status,
            int attemptCount,
            Integer lastStatus,
            String lastError,
            Instant nextAttemptAt,
            Instant claimedAt,
            Instant deliveredAt,
            Instant createdAt,
            UUID replayOf,
            Instant replayedAt) {
    }

    public record AttemptView(
            int attempt,
            Instant startedAt,
            int durationMs,
            Integer httpStatus,
            String error,
            String outcome) {
    }

    public record ReplayResponse(UUID deliveryId, UUID replayOf, String status) {
    }

    public record DeadDeliveryView(
            UUID deliveryId,
            UUID eventId,
            String eventType,
            UUID endpointId,
            String endpointUrl,
            int attemptCount,
            Integer lastStatus,
            String lastError,
            Instant createdAt) {
    }

    public record EventDetail(EventView event, List<DeliveryView> deliveries) {
    }

    public record PlatformStatus(
            String status,
            String message,
            Instant lastHeartbeat,
            int backlog,
            int inFlight,
            int dead,
            Instant oldestDue) {
    }

    public record DeliveryStateView(
            UUID id,
            UUID eventId,
            String eventType,
            UUID endpointId,
            String endpointUrl,
            String status,
            int attemptCount,
            Integer lastStatus,
            String lastError,
            Instant createdAt) {
    }

    public record ErrorResponse(String error) {
    }

    public record HealthResponse(String status) {
    }

    public record ProblemBody(String error, Map<String, String> fields) {
    }
}
