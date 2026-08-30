package com.bocollections.backend.service;

import com.bocollections.backend.dto.TasteProfile;
import com.bocollections.backend.entity.CollectionEntry;
import com.bocollections.backend.entity.Item;
import com.bocollections.backend.entity.MediaCategory;
import com.bocollections.backend.entity.OwnedStatus;
import com.bocollections.backend.repository.CollectionEntryRepository;
import com.bocollections.backend.repository.ItemRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for ThriftService.classifyItem — the shared ownership/interest decision used by
 * both shelf mode and held-item mode.
 */
@ExtendWith(MockitoExtension.class)
class ThriftServiceTest {

    @Mock private VisualScanService visualScanService;
    @Mock private ItemRepository itemRepository;
    @Mock private CollectionEntryRepository collectionEntryRepository;
    @Mock private TasteProfileService tasteProfileService;

    private ThriftService service;

    private static final Long USER_ID = 1L;

    @BeforeEach
    void setUp() {
        service = new ThriftService(visualScanService, itemRepository, collectionEntryRepository, tasteProfileService);
    }

    @Test
    void classifyItem_barcodeFastPath_ownedWhenInRequestedCollection() {
        when(itemRepository.findById(900L)).thenReturn(java.util.Optional.of(Item.builder().id(900L).title("Some Title").build()));
        when(collectionEntryRepository.findByItemId(900L)).thenReturn(List.of(
                CollectionEntry.builder().collectionId(5L).build(), CollectionEntry.builder().collectionId(6L).build()));

        var result = service.classifyItem(
                "Some Title", MediaCategory.AUDIO, "CD", "Label", 2001,
                900L, List.of(5L, 6L), List.of(5L), USER_ID);

        assertThat(result.ownedStatus()).isEqualTo(OwnedStatus.OWNED);
        assertThat(result.itemId()).isEqualTo(900L);
        // Trusts the exact catalogue link once verified — never falls back to the fuzzy
        // findOwnedByNormalizedTitle path.
        verify(itemRepository, never()).findOwnedByNormalizedTitle(any(), any());
    }

    @Test
    void classifyItem_barcodeFastPath_neverReturnsDifferentVersion() {
        // Barcode-confirmed but not owned in any requested collection -> falls through to
        // not-owned/interesting, never DIFFERENT_VERSION (that's structurally shelf-mode-only).
        when(itemRepository.findById(900L)).thenReturn(java.util.Optional.of(Item.builder().id(900L).title("Some Title").build()));
        when(collectionEntryRepository.findByItemId(900L)).thenReturn(List.of(
                CollectionEntry.builder().collectionId(7L).build()));
        when(tasteProfileService.getOrCompute(USER_ID)).thenReturn(TasteProfile.builder().totalItems(0).build());
        when(tasteProfileService.scoreInteresting(any(), any(), any(), any(), any())).thenReturn(false);

        var result = service.classifyItem(
                "Some Title", MediaCategory.AUDIO, "CD", "Label", 2001,
                900L, List.of(7L), List.of(5L), USER_ID);

        assertThat(result.ownedStatus()).isIn(OwnedStatus.NOT_OWNED, OwnedStatus.INTERESTING);
        assertThat(result.itemId()).isNull();
    }

    @Test
    void classifyItem_barcodeFastPath_upgradesToInterestingViaTasteProfile() {
        when(itemRepository.findById(900L)).thenReturn(java.util.Optional.of(Item.builder().id(900L).title("Some Title").build()));
        when(collectionEntryRepository.findByItemId(900L)).thenReturn(List.of());
        TasteProfile profile = TasteProfile.builder().totalItems(50).build();
        when(tasteProfileService.getOrCompute(USER_ID)).thenReturn(profile);
        when(tasteProfileService.scoreInteresting(profile, MediaCategory.AUDIO, "CD", "Label", 2001)).thenReturn(true);

        var result = service.classifyItem(
                "Some Title", MediaCategory.AUDIO, "CD", "Label", 2001,
                900L, List.of(), List.of(5L), USER_ID);

        assertThat(result.ownedStatus()).isEqualTo(OwnedStatus.INTERESTING);
    }

    @Test
    void classifyItem_barcodeClaim_fallsBackToTitleMatchWhenItemNotFound() {
        // existingItemId points at nothing real (e.g. stale client state) -> don't trust it,
        // fall back to the normal fuzzy title lookup instead of blindly returning OWNED.
        when(itemRepository.findById(900L)).thenReturn(java.util.Optional.empty());
        when(itemRepository.findOwnedByNormalizedTitle(anyString(), any())).thenReturn(List.of());
        when(tasteProfileService.getOrCompute(USER_ID)).thenReturn(TasteProfile.builder().totalItems(0).build());
        when(tasteProfileService.scoreInteresting(any(), any(), any(), any(), any())).thenReturn(false);

        var result = service.classifyItem(
                "Some Title", MediaCategory.AUDIO, "CD", "Label", 2001,
                900L, List.of(5L), List.of(5L), USER_ID);

        assertThat(result.ownedStatus()).isEqualTo(OwnedStatus.NOT_OWNED);
        verifyNoInteractions(collectionEntryRepository);
    }

    @Test
    void classifyItem_barcodeClaim_fallsBackToTitleMatchWhenTitleDoesNotCorrespond() {
        // existingItemId resolves to a real item, but its title has nothing to do with what was
        // actually identified -> the claim is untrustworthy, fall back instead of trusting it.
        when(itemRepository.findById(900L)).thenReturn(java.util.Optional.of(Item.builder().id(900L).title("Completely Different Thing").build()));
        when(itemRepository.findOwnedByNormalizedTitle(anyString(), any())).thenReturn(List.of());
        when(tasteProfileService.getOrCompute(USER_ID)).thenReturn(TasteProfile.builder().totalItems(0).build());
        when(tasteProfileService.scoreInteresting(any(), any(), any(), any(), any())).thenReturn(false);

        var result = service.classifyItem(
                "Some Title", MediaCategory.AUDIO, "CD", "Label", 2001,
                900L, List.of(5L), List.of(5L), USER_ID);

        assertThat(result.ownedStatus()).isEqualTo(OwnedStatus.NOT_OWNED);
        verifyNoInteractions(collectionEntryRepository);
    }

    @Test
    void classifyItem_titleFallback_ownedWhenFormatMatches() {
        Item owned = Item.builder().id(42L).format("Vinyl LP").build();
        when(itemRepository.findOwnedByNormalizedTitle(anyString(), any())).thenReturn(List.of(owned));

        var result = service.classifyItem(
                "Abbey Road", MediaCategory.AUDIO, "Vinyl LP", null, null,
                null, null, List.of(), USER_ID);

        assertThat(result.ownedStatus()).isEqualTo(OwnedStatus.OWNED);
        assertThat(result.itemId()).isEqualTo(42L);
    }

    @Test
    void classifyItem_titleFallback_differentVersionWhenFormatDoesNotMatch() {
        Item owned = Item.builder().id(42L).format("CD").build();
        when(itemRepository.findOwnedByNormalizedTitle(anyString(), any())).thenReturn(List.of(owned));

        var result = service.classifyItem(
                "Abbey Road", MediaCategory.AUDIO, "Vinyl LP", null, null,
                null, null, List.of(), USER_ID);

        assertThat(result.ownedStatus()).isEqualTo(OwnedStatus.DIFFERENT_VERSION);
        assertThat(result.itemId()).isEqualTo(42L);
    }

    @Test
    void classifyItem_titleFallback_notOwnedChecksTasteProfile() {
        when(itemRepository.findOwnedByNormalizedTitle(anyString(), any())).thenReturn(List.of());
        TasteProfile profile = TasteProfile.builder().totalItems(50).build();
        when(tasteProfileService.getOrCompute(USER_ID)).thenReturn(profile);
        when(tasteProfileService.scoreInteresting(eq(profile), any(), any(), any(), any())).thenReturn(false);

        var result = service.classifyItem(
                "Some New Thing", MediaCategory.PRINT, "Book", "Publisher", 2020,
                null, null, List.of(), USER_ID);

        assertThat(result.ownedStatus()).isEqualTo(OwnedStatus.NOT_OWNED);
        assertThat(result.itemId()).isNull();
    }

    @Test
    void normalizeTitle_stripsPunctuationAndCollapsesWhitespace() {
        assertThat(service.normalizeTitle("Guns N' Roses -  Appetite for Destruction!"))
                .isEqualTo(service.normalizeTitle("guns n roses appetite for destruction"));
    }

    @Test
    void parseRawItems_parsesTsvAndSkipsMalformedLines() throws Exception {
        // cell+fx/fy locate the item's CENTER via the GRID_COLS=12 x GRID_ROWS=15 overlay grid
        // (per THRIFT_PROMPT) — cell A4 with fx=0.78,fy=0.975 is the same global center (0.065,
        // 0.265) as the x=0.05,y=0.14,w=0.03,h=0.25 box used before the prompt switched to a grid
        // reference, and cell B8 fx=0.92,fy=0.5 is the same center (0.16,0.5) as x=0.12,y=0.05,
        // w=0.08,h=0.90 — so parseRawItems should recover the same top-left boxes as before.
        // Blank lines, a line with no tabs at all, and a truncated final line (the shape a
        // max_tokens cutoff produces) should each be skipped without discarding the good lines.
        String raw = "Fringe: The Complete First Season\t\tV\tDVD\tA4\t0.78\t0.975\t0.03\t0.25\tH\n"
                + "Abbey Road\tThe Beatles\tA\tVinyl LP\tB8\t0.92\t0.5\t0.08\t0.90\tM\n"
                + "\n"
                + "garbage line with no tabs\n"
                + "Truncated Title\tSome Artist\tV\tDV";

        var method = ThriftService.class.getDeclaredMethod("parseRawItems", String.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        var result = (List<com.bocollections.backend.dto.thrift.RawItem>) method.invoke(service, raw);

        assertThat(result).hasSize(2);
        assertThat(result.get(0).title()).isEqualTo("Fringe: The Complete First Season");
        assertThat(result.get(0).artistOrAuthor()).isNull();
        assertThat(result.get(0).category()).isEqualTo(MediaCategory.VIDEO);
        assertThat(result.get(0).format()).isEqualTo("DVD");
        assertThat(result.get(0).bbox().getX()).isCloseTo(0.05, within(0.001));
        assertThat(result.get(0).bbox().getY()).isCloseTo(0.14, within(0.001));
        assertThat(result.get(0).bbox().getW()).isEqualTo(0.03);
        assertThat(result.get(0).confidence()).isEqualTo(com.bocollections.backend.entity.Confidence.HIGH);

        assertThat(result.get(1).title()).isEqualTo("Abbey Road");
        assertThat(result.get(1).artistOrAuthor()).isEqualTo("The Beatles");
        assertThat(result.get(1).category()).isEqualTo(MediaCategory.AUDIO);
        assertThat(result.get(1).bbox().getX()).isCloseTo(0.12, within(0.001));
        assertThat(result.get(1).bbox().getY()).isCloseTo(0.05, within(0.001));
        assertThat(result.get(1).confidence()).isEqualTo(com.bocollections.backend.entity.Confidence.MEDIUM);
    }

    @Test
    void parseRawItems_skipsLineWithCellOutsideTheDrawnGrid() throws Exception {
        // GRID_COLS=12 (A-L), GRID_ROWS=15 (1-15) — "M3" (13th column) and "A99" don't exist on the
        // grid actually drawn on the photo. A hallucinated or malformed cell reference should be
        // dropped rather than silently wrapping/clamping into some other real cell.
        String raw = "Out Of Bounds Column\t\tV\tDVD\tM3\t0.5\t0.5\t0.03\t0.25\tH\n"
                + "Out Of Bounds Row\t\tV\tDVD\tA99\t0.5\t0.5\t0.03\t0.25\tH\n"
                + "Valid Item\t\tV\tDVD\tA1\t0.5\t0.5\t0.03\t0.25\tH";

        var method = ThriftService.class.getDeclaredMethod("parseRawItems", String.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        var result = (List<com.bocollections.backend.dto.thrift.RawItem>) method.invoke(service, raw);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).title()).isEqualTo("Valid Item");
    }
}
