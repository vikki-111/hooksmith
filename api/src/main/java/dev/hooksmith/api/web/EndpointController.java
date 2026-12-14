package dev.hooksmith.api.web;

import dev.hooksmith.api.endpoint.EndpointService;
import dev.hooksmith.api.event.EventRepository;
import dev.hooksmith.api.event.EventRepository.DeliveryRow;
import dev.hooksmith.api.event.EventRepository.EventRow;
import dev.hooksmith.api.event.EventService;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

@RestController
public class EndpointController {

    private final EndpointService service;

    public EndpointController(EndpointService service) {
        this.service = service;
    }

    @PostMapping("/endpoints")
    public ResponseEntity<Dtos.CreateEndpointResponse> create(@Valid @RequestBody Dtos.CreateEndpointRequest request) {
        EndpointService.Registered registered = service.register(request.url());
        return ResponseEntity.status(HttpStatus.CREATED).body(new Dtos.CreateEndpointResponse(
                registered.id(), registered.url(), registered.secret(), registered.createdAt()));
    }
}

@RestController
class EventController {

    private final EventService events;
    private final EventRepository repository;
    private final ObjectMapper mapper;

    EventController(EventService events, EventRepository repository, ObjectMapper mapper) {
        this.events = events;
        this.repository = repository;
        this.mapper = mapper;
    }

    @PostMapping("/events")
    public ResponseEntity<Dtos.CreateEventResponse> create(@Valid @RequestBody Dtos.CreateEventRequest request) {
        UUID eventId = UUID.randomUUID();
        String envelope = envelopeOf(eventId, request.type(), request.data());
        EventService.Ingested ingested = events.ingest(eventId, request.type(), envelope);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new Dtos.CreateEventResponse(ingested.id(), ingested.deliveries()));
    }

    @GetMapping("/events/{id}")
    public Dtos.EventDetail get(@PathVariable UUID id) {
        EventRow event = repository.findEvent(id);
        if (event == null) {
            throw new dev.hooksmith.api.web.ApiErrors.NotFoundException("event not found");
        }
        List<Dtos.DeliveryView> deliveries = repository.findDeliveries(id).stream()
                .map(EventController::toView)
                .toList();
        return new Dtos.EventDetail(
                new Dtos.EventView(event.id(), event.type(), event.createdAt(), parse(event.payload())),
                deliveries);
    }

    private Object parse(String payload) {
        try {
            return mapper.readValue(payload, Object.class);
        } catch (Exception e) {
            return payload;
        }
    }

    /**
     * The envelope is the body a receiver sees. It is serialized once here and stored verbatim;
     * the worker never re-serializes it (SPEC.md §4.1).
     */
    private String envelopeOf(UUID id, String type, Object data) {
        try {
            java.util.LinkedHashMap<String, Object> envelope = new java.util.LinkedHashMap<>();
            envelope.put("id", id.toString());
            envelope.put("type", type);
            envelope.put("created_at", java.time.Instant.now().toString());
            envelope.put("data", data);
            return mapper.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new IllegalStateException("failed to serialize event envelope", e);
        }
    }

    private static Dtos.DeliveryView toView(DeliveryRow row) {
        return new Dtos.DeliveryView(
                row.id(), row.endpointId(), row.endpointUrl(), row.status(), row.attemptCount(),
                row.lastStatus(), row.lastError(), row.nextAttemptAt(), row.claimedAt(),
                row.deliveredAt(), row.createdAt(), row.replayOf(), row.replayedAt());
    }
}

@RestController
class HealthController {

    @org.springframework.web.bind.annotation.GetMapping("/health")
    public Dtos.HealthResponse health() {
        return new Dtos.HealthResponse("up");
    }
}
