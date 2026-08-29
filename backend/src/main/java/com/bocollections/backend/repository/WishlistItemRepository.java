package com.bocollections.backend.repository;

import com.bocollections.backend.entity.WishlistItem;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface WishlistItemRepository extends JpaRepository<WishlistItem, Long> {
    List<WishlistItem> findByCollectionIdOrderByCreatedAtDesc(Long collectionId);
    Optional<WishlistItem> findByIdAndCollectionId(Long id, Long collectionId);

    // Caller (ThriftSessionService.matchWishlist) treats an empty collectionIds as "all
    // collections" and calls findAll() instead — an empty JPQL IN clause here would match nothing,
    // not everything.
    List<WishlistItem> findByCollectionIdIn(Collection<Long> collectionIds);
}
