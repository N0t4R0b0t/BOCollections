package com.bocollections.backend.service;

import com.bocollections.backend.dto.ExtractResponse;
import com.bocollections.backend.dto.ItemRequest;
import com.bocollections.backend.dto.ItemResponse;
import com.bocollections.backend.dto.ItemSearchCriteria;
import com.bocollections.backend.dto.ItemUpdateRequest;
import com.bocollections.backend.dto.ScanDraftPhotoRequest;
import com.bocollections.backend.entity.Item;
import com.bocollections.backend.entity.ItemPhoto;
import com.bocollections.backend.entity.MediaCategory;
import com.bocollections.backend.exception.NotFoundException;
import com.bocollections.backend.repository.ItemPhotoRepository;
import com.bocollections.backend.repository.ItemRepository;
import com.bocollections.backend.service.storage.StorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.util.MimeTypeUtils;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ItemServiceTest {

    @Mock private ItemRepository itemRepository;
    @Mock private ItemPhotoRepository photoRepository;
    @Mock private StorageService storageService;
    @Mock private VisualScanService visualScanService;

    private ItemService service;

    @BeforeEach
    void setUp() {
        service = new ItemService(itemRepository, photoRepository, storageService, visualScanService, new ObjectMapper());
        lenient().when(storageService.publicUrl(anyString())).thenAnswer(i -> "/media/" + i.getArgument(0));
        lenient().when(itemRepository.save(any(Item.class))).thenAnswer(i -> {
            Item it = i.getArgument(0);
            if (it.getId() == null) it.setId(100L);
            return it;
        });
        lenient().when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(anyLong())).thenReturn(List.of());
    }

    private static Item item(long id, String title) {
        return Item.builder().id(id).title(title).category(MediaCategory.PRINT).format("Book").build();
    }

    private static ItemPhoto photo(long id, long itemId, String key, int order, String angle) {
        return ItemPhoto.builder().id(id).itemId(itemId).storageKey(key).sortOrder(order).angle(angle).build();
    }

    // ---- create / update / patch ----

    @Test
    void create_mapsAllRequestFieldsAndReturnsResponse() {
        ItemRequest req = new ItemRequest();
        req.setBarcode("978");
        req.setBarcodeType("ISBN13");
        req.setCategory(MediaCategory.PRINT);
        req.setFormat("Book");
        req.setTitle("Dune");
        req.setSubtitle("Sub");
        req.setReleaseYear(1965);
        req.setPublisher("Chilton");
        req.setExternalId("ext");
        req.setExternalSource("OPEN_LIBRARY");
        req.setMetadata("{\"a\":1}");

        ItemResponse res = service.create(req);

        ArgumentCaptor<Item> saved = ArgumentCaptor.forClass(Item.class);
        verify(itemRepository).save(saved.capture());
        assertThat(saved.getValue().getBarcodeType()).isEqualTo("ISBN13");
        assertThat(saved.getValue().getMetadata()).isEqualTo("{\"a\":1}");
        assertThat(res.getId()).isEqualTo(100L);
        assertThat(res.getTitle()).isEqualTo("Dune");
        assertThat(res.getReleaseYear()).isEqualTo(1965);
        assertThat(res.getExternalSource()).isEqualTo("OPEN_LIBRARY");
        assertThat(res.getPhotos()).isEmpty();
    }

    @Test
    void update_replacesWholeItem_nullingOmittedFields() {
        Item existing = item(1, "Old");
        existing.setPublisher("Keep?");
        when(itemRepository.findById(1L)).thenReturn(Optional.of(existing));
        ItemRequest req = new ItemRequest();
        req.setCategory(MediaCategory.AUDIO);
        req.setFormat("CD");
        req.setTitle("New");

        ItemResponse res = service.update(1L, req);

        assertThat(res.getTitle()).isEqualTo("New");
        assertThat(res.getCategory()).isEqualTo(MediaCategory.AUDIO);
        assertThat(res.getPublisher()).isNull();
    }

    @Test
    void update_missingItemThrowsNotFound() {
        when(itemRepository.findById(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.update(9L, new ItemRequest())).isInstanceOf(NotFoundException.class);
        verify(itemRepository, never()).save(any());
    }

    @Test
    void patch_onlyTouchesProvidedFields() {
        Item existing = item(1, "Keep title");
        existing.setPublisher("Keep publisher");
        when(itemRepository.findById(1L)).thenReturn(Optional.of(existing));
        ItemUpdateRequest req = new ItemUpdateRequest();
        req.setCoverUrl("/media/new.jpg");
        req.setReleaseYear(1999);

        ItemResponse res = service.patch(1L, req);

        assertThat(res.getTitle()).isEqualTo("Keep title");
        assertThat(res.getPublisher()).isEqualTo("Keep publisher");
        assertThat(res.getCoverUrl()).isEqualTo("/media/new.jpg");
        assertThat(res.getReleaseYear()).isEqualTo(1999);
    }

    @Test
    void patch_missingItemThrowsNotFound() {
        when(itemRepository.findById(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.patch(9L, new ItemUpdateRequest())).isInstanceOf(NotFoundException.class);
    }

    // ---- get / duplicates / cover fallback ----

    @Test
    void getById_missingThrowsNotFound() {
        when(itemRepository.findById(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.getById(9L)).isInstanceOf(NotFoundException.class).hasMessageContaining("9");
    }

    @Test
    void getByBarcode_missingThrowsNotFound() {
        when(itemRepository.findByBarcode("x")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.getByBarcode("x")).isInstanceOf(NotFoundException.class);
    }

    @Test
    void getById_includesPhotosAndFallsBackToFirstPhotoAsCover() {
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1, "T")));
        when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(1L))
                .thenReturn(List.of(photo(5, 1, "a.jpg", 0, "FRONT"), photo(6, 1, "b.jpg", 1, "BACK")));

        ItemResponse res = service.getById(1L);

        assertThat(res.getPhotos()).extracting(ItemResponse.Photo::getUrl).containsExactly("/media/a.jpg", "/media/b.jpg");
        assertThat(res.getCoverUrl()).isEqualTo("/media/a.jpg");
    }

    @Test
    void getById_ownCoverWinsOverPhotoFallback() {
        Item it = item(1, "T");
        it.setCoverUrl("https://cdn/cover.jpg");
        when(itemRepository.findById(1L)).thenReturn(Optional.of(it));
        when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(1L)).thenReturn(List.of(photo(5, 1, "a.jpg", 0, "FRONT")));

        assertThat(service.getById(1L).getCoverUrl()).isEqualTo("https://cdn/cover.jpg");
    }

    @Test
    void getByBarcode_reportsDuplicatesFromOtherItems() {
        Item it = item(1, "T");
        it.setBarcode("123");
        when(itemRepository.findByBarcode("123")).thenReturn(Optional.of(it));
        when(itemRepository.findDuplicates("123", 1L)).thenReturn(List.of(item(2, "Twin")));

        ItemResponse res = service.getByBarcode("123");

        assertThat(res.getDuplicates()).hasSize(1);
        assertThat(res.getDuplicates().get(0).getId()).isEqualTo(2L);
        assertThat(res.getDuplicates().get(0).getTitle()).isEqualTo("Twin");
    }

    // ---- delete ----

    @Test
    void delete_removesStoredFilesThenItem() {
        when(itemRepository.existsById(1L)).thenReturn(true);
        when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(1L))
                .thenReturn(List.of(photo(5, 1, "a.jpg", 0, "FRONT"), photo(6, 1, "b.jpg", 1, "BACK")));

        service.delete(1L);

        verify(storageService).delete("a.jpg");
        verify(storageService).delete("b.jpg");
        verify(itemRepository).deleteById(1L);
    }

    @Test
    void delete_missingItemThrowsAndDeletesNothing() {
        when(itemRepository.existsById(9L)).thenReturn(false);
        assertThatThrownBy(() -> service.delete(9L)).isInstanceOf(NotFoundException.class);
        verify(itemRepository, never()).deleteById(anyLong());
        verify(storageService, never()).delete(anyString());
    }

    // ---- photos ----

    @Test
    void addPhotos_appendsAfterHighestExistingSortOrder() {
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1, "T")));
        when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(1L)).thenReturn(List.of(photo(5, 1, "a.jpg", 3, "FRONT")));
        when(visualScanService.parseMime(any())).thenReturn(MimeTypeUtils.IMAGE_PNG);
        when(storageService.store(any(byte[].class), eq("image/png"))).thenReturn("k1.png", "k2.png");
        ScanDraftPhotoRequest a = photoReq("AAAA", "BACK");
        ScanDraftPhotoRequest b = photoReq("BBBB", "SPINE");

        service.addPhotos(1L, List.of(a, b));

        ArgumentCaptor<ItemPhoto> saved = ArgumentCaptor.forClass(ItemPhoto.class);
        verify(photoRepository, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(saved.getAllValues()).extracting(ItemPhoto::getSortOrder).containsExactly(4, 5);
        assertThat(saved.getAllValues()).extracting(ItemPhoto::getStorageKey).containsExactly("k1.png", "k2.png");
        assertThat(saved.getAllValues()).extracting(ItemPhoto::getAngle).containsExactly("BACK", "SPINE");
    }

    @Test
    void addPhotos_firstPhotoStartsAtZero() {
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1, "T")));
        when(visualScanService.parseMime(any())).thenReturn(MimeTypeUtils.IMAGE_JPEG);
        when(storageService.store(any(byte[].class), anyString())).thenReturn("k.jpg");

        service.addPhotos(1L, List.of(photoReq("AAAA", "FRONT")));

        ArgumentCaptor<ItemPhoto> saved = ArgumentCaptor.forClass(ItemPhoto.class);
        verify(photoRepository).save(saved.capture());
        assertThat(saved.getValue().getSortOrder()).isZero();
    }

    @Test
    void addPhotos_missingItemThrowsNotFound() {
        when(itemRepository.findById(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.addPhotos(9L, List.of())).isInstanceOf(NotFoundException.class);
    }

    private static ScanDraftPhotoRequest photoReq(String b64, String angle) {
        ScanDraftPhotoRequest r = new ScanDraftPhotoRequest();
        r.setImageBase64(Base64.getEncoder().encodeToString(b64.getBytes()));
        r.setImageMimeType("image/png");
        r.setAngle(angle);
        return r;
    }

    @Test
    void deletePhoto_deletesFileAndRow() {
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1, "T")));
        ItemPhoto p = photo(5, 1, "a.jpg", 0, "FRONT");
        when(photoRepository.findById(5L)).thenReturn(Optional.of(p));

        service.deletePhoto(1L, 5L);

        verify(storageService).delete("a.jpg");
        verify(photoRepository).delete(p);
    }

    @Test
    void deletePhoto_photoBelongingToAnotherItemIsNotFoundAndUntouched() {
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1, "T")));
        when(photoRepository.findById(5L)).thenReturn(Optional.of(photo(5, 2, "other.jpg", 0, "FRONT")));

        assertThatThrownBy(() -> service.deletePhoto(1L, 5L)).isInstanceOf(NotFoundException.class);
        verify(storageService, never()).delete(anyString());
        verify(photoRepository, never()).delete(any(ItemPhoto.class));
    }

    @Test
    void updatePhotoAngle_changesAngle_andRejectsForeignPhoto() {
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1, "T")));
        ItemPhoto mine = photo(5, 1, "a.jpg", 0, "FRONT");
        ItemPhoto foreign = photo(6, 2, "b.jpg", 0, "FRONT");
        when(photoRepository.findById(5L)).thenReturn(Optional.of(mine));
        when(photoRepository.findById(6L)).thenReturn(Optional.of(foreign));

        service.updatePhotoAngle(1L, 5L, "BACK");
        assertThat(mine.getAngle()).isEqualTo("BACK");

        assertThatThrownBy(() -> service.updatePhotoAngle(1L, 6L, "BACK")).isInstanceOf(NotFoundException.class);
        assertThat(foreign.getAngle()).isEqualTo("FRONT");
    }

    @Test
    void reorderPhotos_appliesGivenOrderAndKeepsUnmentionedAtEnd() {
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1, "T")));
        ItemPhoto p1 = photo(1, 1, "1", 0, "FRONT"), p2 = photo(2, 1, "2", 1, "BACK"), p3 = photo(3, 1, "3", 2, "SPINE");
        when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(1L)).thenReturn(List.of(p1, p2, p3));

        // 99 does not exist and is ignored; p2 is not mentioned so it lands last.
        service.reorderPhotos(1L, List.of(3L, 99L, 1L));

        assertThat(p3.getSortOrder()).isZero();
        assertThat(p1.getSortOrder()).isEqualTo(1);
        assertThat(p2.getSortOrder()).isEqualTo(2);
    }

    // ---- re-extract ----

    @Test
    void reextract_withoutOwnPhotosReportsVisionUnavailable() {
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1, "T")));
        when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(1L)).thenReturn(List.of(photo(1, 1, "r.jpg", 0, "REFERENCE")));

        ExtractResponse res = service.reextract(1L, "hint");

        assertThat(res.isVisionAvailable()).isFalse();
        verify(visualScanService, never()).extract(any());
    }

    @Test
    void reextract_sendsOnlyNonReferencePhotosToVision() throws Exception {
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1, "T")));
        when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(1L))
                .thenReturn(List.of(photo(1, 1, "ref.jpg", 0, "REFERENCE"), photo(2, 1, "mine.jpg", 1, "FRONT")));
        when(storageService.load("mine.jpg")).thenReturn(new org.springframework.core.io.ByteArrayResource("hello".getBytes()));
        ExtractResponse expected = ExtractResponse.builder().visionAvailable(true).build();
        when(visualScanService.extract(any())).thenReturn(expected);

        ExtractResponse res = service.reextract(1L, "a hint");

        assertThat(res).isSameAs(expected);
        ArgumentCaptor<com.bocollections.backend.dto.ExtractRequest> req = ArgumentCaptor.forClass(com.bocollections.backend.dto.ExtractRequest.class);
        verify(visualScanService).extract(req.capture());
        assertThat(req.getValue().getImagesBase64()).containsExactly(Base64.getEncoder().encodeToString("hello".getBytes()));
        assertThat(req.getValue().getHint()).isEqualTo("a hint");
        verify(storageService, never()).load("ref.jpg");
    }

    // ---- search ----

    @Test
    void search_nullSortDoesNotThrowAndBuildsUnsortedPage() {
        Pageable pageable = PageRequest.of(2, 10);
        when(itemRepository.findAll(any(Specification.class), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(item(1, "A"))));
        when(photoRepository.findByItemIdInOrderBySortOrderAscIdAsc(any())).thenReturn(List.of());

        Page<ItemResponse> page = service.search(new ItemSearchCriteria(null, null, null, null, null, null, null), pageable);

        assertThat(page.getContent()).extracting(ItemResponse::getTitle).containsExactly("A");
        ArgumentCaptor<Pageable> p = ArgumentCaptor.forClass(Pageable.class);
        verify(itemRepository).findAll(any(Specification.class), p.capture());
        assertThat(p.getValue().getPageNumber()).isEqualTo(2);
        assertThat(p.getValue().getPageSize()).isEqualTo(10);
        assertThat(p.getValue().getSort().isSorted()).isFalse();
    }

    @Test
    void search_knownSortKeyMapsToAllowlistedColumn_unknownKeyIsIgnored() {
        when(itemRepository.findAll(any(Specification.class), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));

        service.search(new ItemSearchCriteria(null, null, null, null, null, null, "YEAR_NEWEST"), PageRequest.of(0, 5));
        service.search(new ItemSearchCriteria(null, null, null, null, null, null, "title; DROP TABLE"), PageRequest.of(0, 5));

        ArgumentCaptor<Pageable> p = ArgumentCaptor.forClass(Pageable.class);
        verify(itemRepository, org.mockito.Mockito.times(2)).findAll(any(Specification.class), p.capture());
        assertThat(p.getAllValues().get(0).getSort()).isEqualTo(Sort.by(Sort.Direction.DESC, "releaseYear"));
        assertThat(p.getAllValues().get(1).getSort().isSorted()).isFalse();
    }

    @Test
    void search_resolvesMetadataMatchesViaRepositoryWhenQueryOrGenreGiven() {
        when(itemRepository.findIdsByMetadataContaining(anyString())).thenReturn(List.of(7L));
        when(itemRepository.findAll(any(Specification.class), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));

        service.search(new ItemSearchCriteria("dune", null, null, null, null, "Sci-Fi", null), PageRequest.of(0, 5));

        verify(itemRepository).findIdsByMetadataContaining("dune");
        verify(itemRepository).findIdsByMetadataContaining("Sci-Fi");
    }

    @Test
    void search_revenueSortOrdersByBoxOfficeDescendingWithUnparseableLast_andPaginates() {
        Item low = item(1, "low");   low.setMetadata("{\"boxOffice\":100}");
        Item high = item(2, "high"); high.setMetadata("{\"boxOffice\":900}");
        Item none = item(3, "none"); none.setMetadata(null);
        Item bad = item(4, "bad");   bad.setMetadata("not json");
        when(itemRepository.findAll(any(Specification.class), eq(Sort.unsorted()))).thenReturn(new ArrayList<>(List.of(low, none, high, bad)));
        when(photoRepository.findByItemIdInOrderBySortOrderAscIdAsc(any())).thenReturn(List.of());

        Page<ItemResponse> first = service.search(new ItemSearchCriteria(null, null, null, null, null, null, "REVENUE_HIGHEST"), PageRequest.of(0, 2));
        Page<ItemResponse> second = service.search(new ItemSearchCriteria(null, null, null, null, null, null, "REVENUE_HIGHEST"), PageRequest.of(1, 2));
        Page<ItemResponse> beyond = service.search(new ItemSearchCriteria(null, null, null, null, null, null, "REVENUE_HIGHEST"), PageRequest.of(5, 2));

        assertThat(first.getContent()).extracting(ItemResponse::getTitle).containsExactly("high", "low");
        assertThat(first.getTotalElements()).isEqualTo(4);
        assertThat(second.getContent()).hasSize(2).extracting(ItemResponse::getTitle).containsExactlyInAnyOrder("none", "bad");
        assertThat(beyond.getContent()).isEmpty();
    }

    @Test
    void search_listResultsFallBackToFirstPhotoCoverWithoutPerRowQueries() {
        Item noCover = item(1, "NoCover");
        Item withCover = item(2, "Covered"); withCover.setCoverUrl("https://c/x.jpg");
        when(itemRepository.search(eq("q"), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(noCover, withCover)));
        when(photoRepository.findByItemIdInOrderBySortOrderAscIdAsc(any()))
                .thenReturn(List.of(photo(1, 1, "first.jpg", 0, "FRONT"), photo(2, 1, "second.jpg", 1, "BACK")));

        Page<ItemResponse> page = service.search("q", PageRequest.of(0, 10));

        assertThat(page.getContent().get(0).getCoverUrl()).isEqualTo("/media/first.jpg");
        assertThat(page.getContent().get(1).getCoverUrl()).isEqualTo("https://c/x.jpg");
        assertThat(page.getContent().get(0).getPhotos()).isNull(); // list context skips the gallery
        verify(photoRepository, never()).findByItemIdOrderBySortOrderAscIdAsc(anyLong());
    }

    @Test
    void firstPhotoUrlByItemId_emptyInputSkipsQueryAndKeepsLowestSortOrder() {
        assertThat(service.firstPhotoUrlByItemId(List.of())).isEmpty();
        verify(photoRepository, never()).findByItemIdInOrderBySortOrderAscIdAsc(any());

        when(photoRepository.findByItemIdInOrderBySortOrderAscIdAsc(any()))
                .thenReturn(List.of(photo(1, 1, "a", 0, "FRONT"), photo(2, 1, "b", 1, "BACK"), photo(3, 2, "c", 0, "FRONT")));
        Map<Long, String> urls = service.firstPhotoUrlByItemId(java.util.Arrays.asList(1L, 2L, null));

        assertThat(urls).containsEntry(1L, "/media/a").containsEntry(2L, "/media/c").hasSize(2);
    }
}
