package com.bocollections.backend.service;

import com.bocollections.backend.dto.CollectionEntryRequest;
import com.bocollections.backend.dto.CollectionEntryResponse;
import com.bocollections.backend.dto.CollectionRequest;
import com.bocollections.backend.dto.CollectionResponse;
import com.bocollections.backend.dto.ItemResponse;
import com.bocollections.backend.entity.Collection;
import com.bocollections.backend.entity.CollectionEntry;
import com.bocollections.backend.entity.Item;
import com.bocollections.backend.entity.MediaCategory;
import com.bocollections.backend.exception.ConflictException;
import com.bocollections.backend.exception.ForbiddenException;
import com.bocollections.backend.exception.NotFoundException;
import com.bocollections.backend.repository.CollectionCountProjection;
import com.bocollections.backend.repository.CollectionEntryRepository;
import com.bocollections.backend.repository.CollectionRepository;
import com.bocollections.backend.repository.ItemRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CollectionServiceTest {

    @Mock private CollectionRepository collectionRepository;
    @Mock private CollectionEntryRepository entryRepository;
    @Mock private ItemRepository itemRepository;
    @Mock private ItemService itemService;

    private CollectionService service;

    @BeforeEach
    void setUp() {
        service = new CollectionService(collectionRepository, entryRepository, itemRepository, itemService);
        lenient().when(itemService.toResponse(any(Item.class)))
                .thenAnswer(i -> ItemResponse.builder().id(((Item) i.getArgument(0)).getId()).title(((Item) i.getArgument(0)).getTitle()).build());
        lenient().when(itemService.toResponse(any(Item.class), any(Map.class)))
                .thenAnswer(i -> ItemResponse.builder().id(((Item) i.getArgument(0)).getId()).title(((Item) i.getArgument(0)).getTitle()).build());
    }

    private static Collection col(long id, String name) {
        return Collection.builder().id(id).userId(1L).name(name).build();
    }

    private static CollectionEntry entry(long id, long colId, long itemId) {
        return CollectionEntry.builder().id(id).collectionId(colId).itemId(itemId).userId(1L).condition("GOOD").build();
    }

    private static Item item(long id) {
        return Item.builder().id(id).title("Item " + id).category(MediaCategory.PRINT).format("Book").build();
    }

    private static CollectionCountProjection count(long colId, long n) {
        return new CollectionCountProjection() {
            public Long getCollectionId() { return colId; }
            public Long getCount() { return n; }
        };
    }

    @Test
    void create_recordsCreatorAndStartsEmpty() {
        when(collectionRepository.save(any(Collection.class))).thenAnswer(i -> { Collection c = i.getArgument(0); c.setId(5L); return c; });
        CollectionRequest req = new CollectionRequest();
        req.setName("Vinyl");
        req.setDescription("d");
        req.setPrimaryCategory(MediaCategory.AUDIO);

        CollectionResponse res = service.create(req, 42L);

        ArgumentCaptor<Collection> saved = ArgumentCaptor.forClass(Collection.class);
        verify(collectionRepository).save(saved.capture());
        assertThat(saved.getValue().getUserId()).isEqualTo(42L);
        assertThat(res.getId()).isEqualTo(5L);
        assertThat(res.getName()).isEqualTo("Vinyl");
        assertThat(res.getPrimaryCategory()).isEqualTo(MediaCategory.AUDIO);
        assertThat(res.getItemCount()).isZero();
    }

    @Test
    void getCollections_usesBatchCountsAndDefaultsMissingToZero() {
        when(collectionRepository.findAllByOrderByCreatedAtDesc()).thenReturn(List.of(col(1, "A"), col(2, "B")));
        when(entryRepository.countsByCollectionIds(any())).thenReturn(List.of(count(1, 3)));

        List<CollectionResponse> res = service.getCollections();

        assertThat(res).extracting(CollectionResponse::getItemCount).containsExactly(3L, 0L);
        verify(entryRepository, never()).countByCollectionId(anyLong());
    }

    @Test
    void getCollections_emptyShortCircuitsBeforeCountQuery() {
        when(collectionRepository.findAllByOrderByCreatedAtDesc()).thenReturn(List.of());
        assertThat(service.getCollections()).isEmpty();
        verify(entryRepository, never()).countsByCollectionIds(any());
    }

    @Test
    void getCollection_missingThrowsNotFound() {
        when(collectionRepository.findById(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.getCollection(9L)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void update_replacesFieldsAndReturnsCount() {
        Collection c = col(1, "Old");
        when(collectionRepository.findById(1L)).thenReturn(Optional.of(c));
        when(collectionRepository.save(c)).thenReturn(c);
        when(entryRepository.countByCollectionId(1L)).thenReturn(4L);
        CollectionRequest req = new CollectionRequest();
        req.setName("New");

        CollectionResponse res = service.update(1L, req);

        assertThat(res.getName()).isEqualTo("New");
        assertThat(res.getItemCount()).isEqualTo(4);
        assertThat(c.getPrimaryCategory()).isNull();
    }

    @Test
    void update_missingThrowsNotFound() {
        when(collectionRepository.findById(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.update(9L, new CollectionRequest())).isInstanceOf(NotFoundException.class);
    }

    // The orphan rule: only items no other collection still references are deleted.
    @Test
    void delete_removesOnlyItemsOrphanedByTheDeletion() {
        Collection c = col(1, "A");
        when(collectionRepository.findById(1L)).thenReturn(Optional.of(c));
        when(entryRepository.findItemIdsByCollectionId(1L)).thenReturn(List.of(10L, 11L));
        when(entryRepository.existsByItemId(10L)).thenReturn(false); // orphan
        when(entryRepository.existsByItemId(11L)).thenReturn(true);  // shared with another collection

        service.delete(1L);

        InOrder order = Mockito.inOrder(collectionRepository, entryRepository, itemService);
        order.verify(collectionRepository).delete(c);
        order.verify(collectionRepository).flush();
        order.verify(entryRepository).existsByItemId(10L);
        order.verify(itemService).delete(10L);
        verify(itemService, never()).delete(11L);
    }

    @Test
    void delete_missingThrowsNotFoundAndDeletesNothing() {
        when(collectionRepository.findById(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.delete(9L)).isInstanceOf(NotFoundException.class);
        verify(collectionRepository, never()).delete(any(Collection.class));
        verify(itemService, never()).delete(anyLong());
    }

    @Test
    void assertExists_throwsForbiddenForUnknownCollection() {
        when(collectionRepository.existsById(9L)).thenReturn(false);
        assertThatThrownBy(() -> service.assertExists(9L)).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void getEntries_loadsItemsInOneBatchAndMapsEntries() {
        when(collectionRepository.existsById(1L)).thenReturn(true);
        when(entryRepository.searchByCollectionId(1L, "", PageRequest.of(0, 10)))
                .thenReturn(new PageImpl<>(List.of(entry(1, 1, 10), entry(2, 1, 11))));
        when(itemRepository.findAllById(anyCollection())).thenReturn(List.of(item(10), item(11)));
        when(itemService.firstPhotoUrlByItemId(anyCollection())).thenReturn(Map.of());

        var page = service.getEntries(1L, null, PageRequest.of(0, 10));

        assertThat(page.getContent()).extracting(e -> e.getItem().getId()).containsExactly(10L, 11L);
        verify(itemRepository, Mockito.times(1)).findAllById(anyCollection());
    }

    @Test
    void getEntries_unknownCollectionIsForbidden() {
        when(collectionRepository.existsById(9L)).thenReturn(false);
        assertThatThrownBy(() -> service.getEntries(9L, "q", PageRequest.of(0, 10))).isInstanceOf(ForbiddenException.class);
        verify(entryRepository, never()).searchByCollectionId(anyLong(), any(), any());
    }

    @Test
    void addEntry_defaultsConditionAndRecordsUser() {
        when(collectionRepository.existsById(1L)).thenReturn(true);
        when(entryRepository.existsByCollectionIdAndItemId(1L, 10L)).thenReturn(false);
        when(itemRepository.findById(10L)).thenReturn(Optional.of(item(10)));
        when(entryRepository.save(any(CollectionEntry.class))).thenAnswer(i -> { CollectionEntry e = i.getArgument(0); e.setId(77L); return e; });
        CollectionEntryRequest req = new CollectionEntryRequest();
        req.setItemId(10L);
        req.setPurchasePrice(new BigDecimal("9.99"));
        req.setAcquisitionDate(LocalDate.of(2020, 1, 2));
        req.setLocation("Shelf 2");

        CollectionEntryResponse res = service.addEntry(1L, req, 42L);

        ArgumentCaptor<CollectionEntry> saved = ArgumentCaptor.forClass(CollectionEntry.class);
        verify(entryRepository).save(saved.capture());
        assertThat(saved.getValue().getCondition()).isEqualTo("UNKNOWN");
        assertThat(saved.getValue().getUserId()).isEqualTo(42L);
        assertThat(res.getId()).isEqualTo(77L);
        assertThat(res.getPurchasePrice()).isEqualByComparingTo("9.99");
        assertThat(res.getLocation()).isEqualTo("Shelf 2");
        assertThat(res.getItem().getId()).isEqualTo(10L);
    }

    @Test
    void addEntry_duplicateItemInCollectionConflicts() {
        when(collectionRepository.existsById(1L)).thenReturn(true);
        when(entryRepository.existsByCollectionIdAndItemId(1L, 10L)).thenReturn(true);
        CollectionEntryRequest req = new CollectionEntryRequest();
        req.setItemId(10L);

        assertThatThrownBy(() -> service.addEntry(1L, req, 1L)).isInstanceOf(ConflictException.class);
        verify(entryRepository, never()).save(any());
    }

    @Test
    void addEntry_unknownItemIsNotFound() {
        when(collectionRepository.existsById(1L)).thenReturn(true);
        when(itemRepository.findById(10L)).thenReturn(Optional.empty());
        CollectionEntryRequest req = new CollectionEntryRequest();
        req.setItemId(10L);

        assertThatThrownBy(() -> service.addEntry(1L, req, 1L)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void updateEntry_keepsConditionWhenOmittedButReplacesOtherFields() {
        when(collectionRepository.existsById(1L)).thenReturn(true);
        CollectionEntry e = entry(5, 1, 10);
        e.setNotes("old");
        when(entryRepository.findById(5L)).thenReturn(Optional.of(e));
        when(entryRepository.save(e)).thenReturn(e);
        when(itemRepository.findById(10L)).thenReturn(Optional.of(item(10)));
        CollectionEntryRequest req = new CollectionEntryRequest();
        req.setItemId(10L);
        req.setLocation("Box");

        CollectionEntryResponse res = service.updateEntry(1L, 5L, req);

        assertThat(res.getCondition()).isEqualTo("GOOD");
        assertThat(res.getNotes()).isNull();
        assertThat(res.getLocation()).isEqualTo("Box");
    }

    @Test
    void updateAndRemoveEntry_rejectEntryFromADifferentCollection() {
        when(collectionRepository.existsById(1L)).thenReturn(true);
        when(entryRepository.findById(5L)).thenReturn(Optional.of(entry(5, 2, 10)));

        assertThatThrownBy(() -> service.updateEntry(1L, 5L, new CollectionEntryRequest())).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> service.removeEntry(1L, 5L)).isInstanceOf(NotFoundException.class);
        verify(entryRepository, never()).delete(any());
        verify(entryRepository, never()).save(any());
    }

    @Test
    void removeEntry_deletesEntry() {
        when(collectionRepository.existsById(1L)).thenReturn(true);
        CollectionEntry e = entry(5, 1, 10);
        when(entryRepository.findById(5L)).thenReturn(Optional.of(e));

        service.removeEntry(1L, 5L);

        verify(entryRepository).delete(e);
    }

    @Test
    void findEntryForItem_returnsEmptyWhenNotPresent() {
        when(collectionRepository.existsById(1L)).thenReturn(true);
        when(entryRepository.findByCollectionIdAndItemId(1L, 10L)).thenReturn(Optional.empty());
        assertThat(service.findEntryForItem(1L, 10L)).isEmpty();
    }

    @Test
    void findEntryForItem_returnsExistingEntry() {
        when(collectionRepository.existsById(1L)).thenReturn(true);
        when(entryRepository.findByCollectionIdAndItemId(1L, 10L)).thenReturn(Optional.of(entry(5, 1, 10)));
        when(itemRepository.findById(10L)).thenReturn(Optional.of(item(10)));

        assertThat(service.findEntryForItem(1L, 10L)).get().extracting(CollectionEntryResponse::getId).isEqualTo(5L);
    }
}
