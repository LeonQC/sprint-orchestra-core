package com.jiraagentic.app.ingestion;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/** Asks vectorization-service which sources never reached its index (POST /ingestion/unindexed). */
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

    // Field name matches vectorization-service's JSON.
    record UnindexedResponse(List<Long> missing_ids) {}
}
