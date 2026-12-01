package com.jiraagentic.app.ingestion;

import com.jiraagentic.app.repository.CommentRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Asks vectorization-service which sources never reached its index, or missed their last edit. */
@Component
@ConditionalOnProperty(prefix = "app.ingestion.reconcile", name = "enabled", havingValue = "true")
public class VectorizationIngestionClient {

    private final RestClient restClient;

    public VectorizationIngestionClient(@Value("${app.ingestion.reconcile.vectorization-url}") String baseUrl) {
        this.restClient = RestClient.create(baseUrl);
    }

    /** {@code sourceType} is issue, comment or attachment; at most 1000 ids per call. */
    public List<Long> findUnindexed(String sourceType, List<Long> sourceIds) {
        UnindexedResponse response = restClient.post()
                .uri("/ingestion/unindexed")
                .body(Map.of("source_type", sourceType, "source_ids", sourceIds))
                .retrieve()
                .body(UnindexedResponse.class);
        return response == null || response.missing_ids() == null ? List.of() : response.missing_ids();
    }

    /** Of these comments, the ones edited after ingestion last handled them (POST /ingestion/outdated). */
    public List<Long> findOutdatedComments(List<CommentRepository.IdAndUpdatedAt> comments) {
        List<Map<String, Object>> sources = new ArrayList<>();
        for (CommentRepository.IdAndUpdatedAt comment : comments) {
            sources.add(Map.of("source_id", comment.getId(), "updated_at", comment.getUpdatedAt().toString()));
        }
        OutdatedResponse response = restClient.post()
                .uri("/ingestion/outdated")
                .body(Map.of("source_type", "comment", "sources", sources))
                .retrieve()
                .body(OutdatedResponse.class);
        return response == null || response.outdated_ids() == null ? List.of() : response.outdated_ids();
    }

    /** One page (up to 1000, in id order after {@code afterId}) of the ids ingestion holds for a type. */
    public List<Long> indexedIds(String sourceType, long afterId) {
        IndexedIdsResponse response = restClient.post()
                .uri("/ingestion/indexed-ids")
                .body(Map.of("source_type", sourceType, "after_id", afterId, "limit", 1000))
                .retrieve()
                .body(IndexedIdsResponse.class);
        return response == null || response.source_ids() == null ? List.of() : response.source_ids();
    }

    /** Deletes these from the index (at most 500); says what each one was. */
    public List<RemovedSource> remove(String sourceType, List<Long> sourceIds) {
        RemoveResponse response = restClient.post()
                .uri("/ingestion/remove")
                .body(Map.of("source_type", sourceType, "source_ids", sourceIds))
                .retrieve()
                .body(RemoveResponse.class);
        return response == null || response.removed() == null ? List.of() : response.removed();
    }

    // Field names match vectorization-service's JSON.
    record UnindexedResponse(List<Long> missing_ids) {}

    record OutdatedResponse(List<Long> outdated_ids) {}

    record IndexedIdsResponse(List<Long> source_ids) {}

    record RemoveResponse(List<RemovedSource> removed) {}

    public record RemovedSource(Long source_id, Long space_id, String issue_key, String name) {}
}
