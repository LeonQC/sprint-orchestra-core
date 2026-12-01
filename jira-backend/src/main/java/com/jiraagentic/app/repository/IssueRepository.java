package com.jiraagentic.app.repository;

import com.jiraagentic.app.entity.Issue;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface IssueRepository extends JpaRepository<Issue, Long> {

    Optional<Issue> findByIssueKey(String issueKey);

    // For IngestionReconciler: ids only, oldest first, so a large table never loads its rows.
    @Query("SELECT x.id FROM Issue x WHERE x.createdAt < :before ORDER BY x.id")
    List<Long> findIdsCreatedBefore(@Param("before") Instant before);

    // For IngestionReconciler: which of these ids still exist (the rest were deleted here).
    @Query("SELECT x.id FROM Issue x WHERE x.id IN :ids")
    List<Long> findExistingIds(@Param("ids") Collection<Long> ids);

    List<Issue> findBySpaceIdOrderByIssueOrderAsc(Long spaceId);

    List<Issue> findByParentId(Long parentId);

    List<Issue> findByParent_IdIn(Collection<Long> parentIds);

    List<Issue> findBySprint_Id(Long sprintId);

    List<Issue> findDistinctByLabels_Id(Long labelId);
}
