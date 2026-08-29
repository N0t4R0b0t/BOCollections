package com.bocollections.backend.entity;

/** What kind of text a WishlistItem.value is matched against — see ThriftSessionService's
 * wishlist-matching hook for exactly how each type is checked. */
public enum WishlistItemType {
    /** Matched against a sighting's title (substring, case-insensitive). */
    TITLE,
    /** Matched against a sighting's artistOrAuthor. */
    PERSON,
    /** Matched against a sighting's title — same mechanics as TITLE, kept as a separate type
     * purely so the wishlist UI can label/group entries meaningfully ("Harry Potter" as a
     * franchise reads differently than as a single title). */
    FRANCHISE,
}
