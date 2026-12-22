package com.jiraagentic.app.repository;

import com.jiraagentic.app.entity.Space;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SpaceRepository extends JpaRepository<Space, Long> {

    Optional<Space> findByIdAndDeletedAtIsNull(Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Space s where s.id = :id and s.deletedAt is null")
    Optional<Space> findActiveByIdForUpdate(@Param("id") Long id);

    boolean existsByIdAndDeletedAtIsNull(Long id);

    /**
     * Adds 1 to the space's issue counter and returns the new value. The UPDATE locks the row until the
     * caller's transaction ends, so concurrent creates get different numbers, and a create that rolls
     * back takes its +1 back with it. Don't read the counter from a loaded Space instead: Hibernate may
     * hand back a copy cached earlier in the request, even after SELECT ... FOR UPDATE.
     */
    @Query(value = "UPDATE spaces SET issue_counter = issue_counter + 1 "
            + "WHERE id = :id AND deleted_at IS NULL RETURNING issue_counter", nativeQuery = true)
    Optional<Integer> incrementIssueCounter(@Param("id") Long id);

    List<Space> findByOwnerIdAndDeletedAtIsNull(Long ownerId);

    List<Space> findAllByIdInAndDeletedAtIsNull(Collection<Long> ids);

    boolean existsByKeyAndDeletedAtIsNull(String key);
}
