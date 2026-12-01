package com.jiraagentic.app.repository;

import com.jiraagentic.app.entity.IssueAttachment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface IssueAttachmentRepository extends JpaRepository<IssueAttachment, Long> {
    List<IssueAttachment> findByIssueIdOrderByCreatedAtDesc(Long issueId);

    // For IngestionReconciler: ids only, oldest first, so a large table never loads its rows.
    @Query("SELECT x.id FROM IssueAttachment x WHERE x.createdAt < :before ORDER BY x.id")
    List<Long> findIdsCreatedBefore(@Param("before") Instant before);

    // For IngestionReconciler: which of these ids still exist (the rest were deleted here).
    @Query("SELECT x.id FROM IssueAttachment x WHERE x.id IN :ids")
    List<Long> findExistingIds(@Param("ids") Collection<Long> ids);
}
