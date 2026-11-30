package com.jiraagentic.app.controller;

import com.jiraagentic.app.ingestion.IngestionReconciler;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Run the ingestion reconciler now instead of waiting for its daily run. Under {@code /internal/},
 * so only callers with the internal service token get in (see SearchAdminController).
 */
@RestController
@RequestMapping("/internal/ingestion")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.ingestion.reconcile", name = "enabled", havingValue = "true")
public class IngestionAdminController {

    private final IngestionReconciler reconciler;

    /** {@code dryRun=true} lists what's missing without re-sending anything. */
    @PostMapping("/reconcile")
    public IngestionReconciler.Result reconcile(@RequestParam(defaultValue = "false") boolean dryRun) {
        return reconciler.run(dryRun);
    }
}
