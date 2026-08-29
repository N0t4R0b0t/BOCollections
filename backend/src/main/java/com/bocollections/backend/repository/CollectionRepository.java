package com.bocollections.backend.repository;

import com.bocollections.backend.entity.Collection;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface CollectionRepository extends JpaRepository<Collection, Long> {
    // Collections are shared household-wide (see CollectionService's class doc) — every user sees
    // and can edit every collection, so listing/lookup is no longer scoped by userId. The column
    // itself stays (see Collection.userId) purely as "who originally created this."
    List<Collection> findAllByOrderByCreatedAtDesc();
}
