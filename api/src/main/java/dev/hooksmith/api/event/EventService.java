package dev.hooksmith.api.event;

import dev.hooksmith.api.endpoint.EndpointRepository;
import dev.hooksmith.api.endpoint.EndpointRepository.EndpointRef;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EventService {

    /** SPEC.md §3.2: the serialized envelope is capped at 64 KiB. */
    static final int MAX_PAYLOAD_BYTES = 65_536;

    private final EventRepository repository;
    private final EndpointRepository endpoints;

    public EventService(EventRepository repository, EndpointRepository endpoints) {
        this.repository = repository;
        this.endpoints = endpoints;
    }

    @Transactional
    public Ingested ingest(String type, String envelopePayload) {
        int bytes = envelopePayload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (bytes > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("payload exceeds " + MAX_PAYLOAD_BYTES + " bytes");
        }

        UUID eventId = UUID.randomUUID();
        Instant now = Instant.now();
        repository.insertEvent(eventId, type, envelopePayload, now);

        List<EndpointRef> refs = endpoints.findAllRefs();
        for (EndpointRef ref : refs) {
            repository.insertDelivery(UUID.randomUUID(), eventId, ref.id(), now);
        }
        return new Ingested(eventId, refs.size());
    }

    public record Ingested(UUID id, int deliveries) {
    }
}
