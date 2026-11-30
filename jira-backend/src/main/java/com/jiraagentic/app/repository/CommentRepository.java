package com.jiraagentic.app.repository;

import com.jiraagentic.app.entity.Comment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface CommentRepository extends JpaRepository<Comment, Long> {

    List<Comment> findByIssueIdOrderByCreatedAtAsc(Long issueId);

    // For IngestionReconciler: ids only, oldest first, so a large table never loads its rows.
    @Query("SELECT x.id FROM Comment x WHERE x.createdAt < :before ORDER BY x.id")
    List<Long> findIdsCreatedBefore(@Param("before") Instant before);

    // For IngestionReconciler: which of these ids still exist (the rest were deleted here).
    @Query("SELECT x.id FROM Comment x WHERE x.id IN :ids")
    List<Long> findExistingIds(@Param("ids") Collection<Long> ids);

    // For IngestionReconciler's lost-edit check: a comment's updated_at moves only when its text changes.
    interface IdAndUpdatedAt {
        Long getId();

        Instant getUpdatedAt();
    }

    @Query("SELECT c.id AS id, c.updatedAt AS updatedAt FROM Comment c WHERE c.updatedAt < :before ORDER BY c.id")
    List<IdAndUpdatedAt> findEditTimesBefore(@Param("before") Instant before);

    List<Comment> findByParentIdOrderByCreatedAtAsc(Long parentId);

    // One bulk statement, not the derived delete-by-entity: deleting a top-level comment row before
    // its replies one-by-one would trip fk_comments_parent.
    @Modifying
    @Query("DELETE FROM Comment c WHERE c.issue.id = :issueId")
    void deleteByIssue_Id(@Param("issueId") Long issueId);
}
