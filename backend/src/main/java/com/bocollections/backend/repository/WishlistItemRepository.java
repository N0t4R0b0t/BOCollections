package com.bocollections.backend.repository;

import com.bocollections.backend.entity.WishlistItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface WishlistItemRepository extends JpaRepository<WishlistItem, Long> {
    List<WishlistItem> findByCollectionIdOrderByCreatedAtDesc(Long collectionId);
    Optional<WishlistItem> findByIdAndCollectionId(Long id, Long collectionId);

    // Empty collectionIds means "every collection a scan is cross-referencing" (same convention
    // as ItemRepository.findOwnedByNormalizedTitle — folded into one query the same way, rather
    // than a separate findAll()/findByCollectionIdIn() branch at the call site).
    @Query("""
            SELECT w FROM WishlistItem w
            WHERE (:#{#collectionIds.isEmpty()} = true OR w.collectionId IN :collectionIds)
            """)
    List<WishlistItem> findMatchable(@Param("collectionIds") List<Long> collectionIds);
}
