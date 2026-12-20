package com.bocollections.backend.service;

import com.bocollections.backend.dto.CollectionEntryRequest;
import com.bocollections.backend.dto.ItemRequest;
import com.bocollections.backend.dto.ItemResponse;
import com.bocollections.backend.dto.ScanDraftPhotoRequest;
import com.bocollections.backend.dto.export.CollectionExport;
import com.bocollections.backend.dto.export.ExportEntry;
import com.bocollections.backend.dto.export.ExportItem;
import com.bocollections.backend.dto.export.ExportPhoto;
import com.bocollections.backend.entity.Collection;
import com.bocollections.backend.entity.CollectionEntry;
import com.bocollections.backend.entity.Item;
import com.bocollections.backend.entity.ItemPhoto;
import com.bocollections.backend.entity.MediaCategory;
import com.bocollections.backend.exception.NotFoundException;
import com.bocollections.backend.repository.CollectionEntryRepository;
import com.bocollections.backend.repository.CollectionRepository;
import com.bocollections.backend.repository.ItemPhotoRepository;
import com.bocollections.backend.repository.ItemRepository;
import com.bocollections.backend.service.storage.StorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.ByteArrayResource;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CollectionExportServiceTest {

    @Mock private CollectionRepository collectionRepository;
    @Mock private CollectionEntryRepository entryRepository;
    @Mock private ItemRepository itemRepository;
    @Mock private ItemPhotoRepository photoRepository;
    @Mock private StorageService storageService;
    @Mock private ItemService itemService;
    @Mock private CollectionService collectionService;

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private CollectionExportService service;

    @BeforeEach
    void setUp() {
        service = new CollectionExportService(collectionRepository, entryRepository, itemRepository,
                photoRepository, storageService, itemService, collectionService, mapper);
        lenient().when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(anyLong())).thenReturn(List.of());
    }

    private Collection collection(String name) {
        Collection c = Collection.builder().id(1L).userId(1L).name(name).description("desc").primaryCategory(MediaCategory.AUDIO).build();
        lenient().when(collectionRepository.findById(1L)).thenReturn(Optional.of(c));
        return c;
    }

    private Item item(long id, String title) {
        return Item.builder().id(id).title(title).category(MediaCategory.AUDIO).format("Vinyl LP").build();
    }

    private CollectionEntry entry(long id, long itemId) {
        return CollectionEntry.builder().id(id).collectionId(1L).itemId(itemId).userId(1L).condition("MINT").build();
    }

    private void givenCollectionContains(List<CollectionEntry> entries, List<Item> items) {
        when(entryRepository.findByCollectionId(1L)).thenReturn(entries);
        when(itemRepository.findAllById(anyList())).thenReturn(items);
    }

    private static byte[] png(int w, int h) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    // ---- JSON ----

    @Test
    void exportJson_unknownCollectionThrowsNotFound() {
        when(collectionRepository.findById(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.exportJson(9L)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void exportJson_embedsPhotosAsBase64_andSkipsMissingFiles() {
        collection("Mix");
        Item i = item(10, "Abbey Road");
        i.setMetadata("{\"artist\":\"Beatles\"}");
        CollectionEntry e = entry(1, 10);
        e.setPurchasePrice(new BigDecimal("12.50"));
        e.setAcquisitionDate(LocalDate.of(2021, 5, 6));
        givenCollectionContains(List.of(e), List.of(i));
        when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(10L)).thenReturn(List.of(
                ItemPhoto.builder().id(1L).itemId(10L).storageKey("a.png").angle("FRONT").sortOrder(0).build(),
                ItemPhoto.builder().id(2L).itemId(10L).storageKey("gone.jpg").angle("BACK").sortOrder(1).build(),
                ItemPhoto.builder().id(3L).itemId(10L).storageKey("c.jpg").angle("SPINE").sortOrder(2).build()));
        when(storageService.load("a.png")).thenReturn(new ByteArrayResource(new byte[]{1, 2, 3}));
        when(storageService.load("gone.jpg")).thenThrow(new RuntimeException("missing"));
        when(storageService.load("c.jpg")).thenReturn(new ByteArrayResource(new byte[]{9}));

        CollectionExport out = service.exportJson(1L);

        assertThat(out.getCollectionName()).isEqualTo("Mix");
        assertThat(out.getPrimaryCategory()).isEqualTo("AUDIO");
        assertThat(out.getEntries()).hasSize(1);
        ExportEntry ee = out.getEntries().get(0);
        assertThat(ee.getCondition()).isEqualTo("MINT");
        assertThat(ee.getPurchasePrice()).isEqualByComparingTo("12.50");
        assertThat(ee.getItem().getMetadata()).isEqualTo("{\"artist\":\"Beatles\"}");
        assertThat(ee.getItem().getPhotos()).extracting(ExportPhoto::getAngle).containsExactly("FRONT", "SPINE");
        assertThat(ee.getItem().getPhotos().get(0).getContentType()).isEqualTo("image/png");
        assertThat(ee.getItem().getPhotos().get(1).getContentType()).isEqualTo("image/jpeg");
        assertThat(ee.getItem().getPhotos().get(0).getBase64Data()).isEqualTo(Base64.getEncoder().encodeToString(new byte[]{1, 2, 3}));
    }

    @Test
    void exportJson_skipsEntriesWhoseItemNoLongerExists() {
        collection("Mix");
        givenCollectionContains(List.of(entry(1, 10), entry(2, 11)), List.of(item(10, "Kept")));

        CollectionExport out = service.exportJson(1L);

        assertThat(out.getEntries()).extracting(e -> e.getItem().getTitle()).containsExactly("Kept");
    }

    /** Export -> serialize to a JSON file -> parse -> import must reproduce every field. */
    @Test
    void jsonRoundTrip_exportThenImportReproducesItemsEntriesAndPhotos() throws Exception {
        collection("Mix");
        Item src = Item.builder().id(10L).barcode("0123").barcodeType("UPC").category(MediaCategory.AUDIO).format("CD")
                .title("Title \"quoted\" ünïcode").subtitle("Sub").description("Desc").coverUrl("https://c/x.jpg")
                .releaseYear(1999).publisher("Label").externalId("mb-1").externalSource("MUSICBRAINZ")
                .metadata("{\"tracklist\":[\"a\",\"b\"],\"_debug\":{\"x\":1}}").build();
        CollectionEntry e = entry(1, 10);
        e.setNotes("n");
        e.setLocation("Shelf");
        e.setPurchasePrice(new BigDecimal("3.20"));
        e.setAcquisitionDate(LocalDate.of(2001, 2, 3));
        givenCollectionContains(List.of(e), List.of(src));
        when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(10L)).thenReturn(List.of(
                ItemPhoto.builder().id(1L).itemId(10L).storageKey("p1.jpg").angle("BACK").sortOrder(0).build(),
                ItemPhoto.builder().id(2L).itemId(10L).storageKey("p2.png").angle("FRONT").sortOrder(1).build()));
        when(storageService.load("p1.jpg")).thenReturn(new ByteArrayResource(new byte[]{1, 1}));
        when(storageService.load("p2.png")).thenReturn(new ByteArrayResource(new byte[]{2, 2}));

        // through a real JSON file representation, as the REST endpoints do
        String file = mapper.writeValueAsString(service.exportJson(1L));
        CollectionExport parsed = mapper.readValue(file, CollectionExport.class);

        when(itemService.create(any(ItemRequest.class))).thenReturn(ItemResponse.builder().id(500L).build());
        int imported = service.importJson(1L, 7L, parsed);

        assertThat(imported).isEqualTo(1);
        ArgumentCaptor<ItemRequest> ir = ArgumentCaptor.forClass(ItemRequest.class);
        verify(itemService).create(ir.capture());
        ItemRequest r = ir.getValue();
        assertThat(r.getBarcode()).isEqualTo("0123");
        assertThat(r.getBarcodeType()).isEqualTo("UPC");
        assertThat(r.getCategory()).isEqualTo(MediaCategory.AUDIO);
        assertThat(r.getFormat()).isEqualTo("CD");
        assertThat(r.getTitle()).isEqualTo(src.getTitle());
        assertThat(r.getSubtitle()).isEqualTo("Sub");
        assertThat(r.getDescription()).isEqualTo("Desc");
        assertThat(r.getCoverUrl()).isEqualTo("https://c/x.jpg");
        assertThat(r.getReleaseYear()).isEqualTo(1999);
        assertThat(r.getPublisher()).isEqualTo("Label");
        assertThat(r.getExternalId()).isEqualTo("mb-1");
        assertThat(r.getExternalSource()).isEqualTo("MUSICBRAINZ");
        assertThat(r.getMetadata()).isEqualTo(src.getMetadata());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ScanDraftPhotoRequest>> pr = ArgumentCaptor.forClass(List.class);
        verify(itemService).addPhotos(org.mockito.ArgumentMatchers.eq(500L), pr.capture());
        assertThat(pr.getValue()).extracting(ScanDraftPhotoRequest::getAngle).containsExactly("BACK", "FRONT");
        assertThat(pr.getValue()).extracting(ScanDraftPhotoRequest::getImageMimeType).containsExactly("image/jpeg", "image/png");
        assertThat(Base64.getDecoder().decode(pr.getValue().get(0).getImageBase64())).containsExactly(1, 1);
        assertThat(Base64.getDecoder().decode(pr.getValue().get(1).getImageBase64())).containsExactly(2, 2);

        ArgumentCaptor<CollectionEntryRequest> er = ArgumentCaptor.forClass(CollectionEntryRequest.class);
        verify(collectionService).addEntry(org.mockito.ArgumentMatchers.eq(1L), er.capture(), org.mockito.ArgumentMatchers.eq(7L));
        CollectionEntryRequest q = er.getValue();
        assertThat(q.getItemId()).isEqualTo(500L);
        assertThat(q.getCondition()).isEqualTo("MINT");
        assertThat(q.getNotes()).isEqualTo("n");
        assertThat(q.getLocation()).isEqualTo("Shelf");
        assertThat(q.getPurchasePrice()).isEqualByComparingTo("3.20");
        assertThat(q.getAcquisitionDate()).isEqualTo(LocalDate.of(2001, 2, 3));
    }

    @Test
    void importJson_unknownCollectionThrowsAndImportsNothing() {
        when(collectionRepository.findById(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.importJson(9L, 1L, new CollectionExport())).isInstanceOf(NotFoundException.class);
        verify(itemService, never()).create(any());
    }

    @Test
    void importJson_nullEntriesImportsZero() {
        collection("Mix");
        assertThat(service.importJson(1L, 1L, new CollectionExport())).isZero();
    }

    @Test
    void importJson_skipsBlankTitlesAndFailingEntries_andDefaultsBadCategoryAndFormat() {
        collection("Mix");
        ExportItem blank = ExportItem.builder().title(" ").build();
        ExportItem noItem = null;
        ExportItem boom = ExportItem.builder().title("Boom").category("AUDIO").build();
        ExportItem odd = ExportItem.builder().title("Odd").category("NOT_A_CATEGORY").format(" ").build();
        CollectionExport data = CollectionExport.builder().entries(new ArrayList<>(List.of(
                ExportEntry.builder().item(blank).build(),
                ExportEntry.builder().item(noItem).build(),
                ExportEntry.builder().item(boom).build(),
                ExportEntry.builder().item(odd).build()))).build();
        when(itemService.create(any(ItemRequest.class))).thenAnswer(inv -> {
            ItemRequest r = inv.getArgument(0);
            if ("Boom".equals(r.getTitle())) throw new IllegalStateException("db down");
            return ItemResponse.builder().id(2L).build();
        });

        int imported = service.importJson(1L, 1L, data);

        assertThat(imported).isEqualTo(1); // only "Odd" made it through
        ArgumentCaptor<ItemRequest> ir = ArgumentCaptor.forClass(ItemRequest.class);
        verify(itemService, org.mockito.Mockito.times(2)).create(ir.capture());
        ItemRequest oddReq = ir.getAllValues().get(1);
        assertThat(oddReq.getCategory()).isEqualTo(MediaCategory.OTHER);
        assertThat(oddReq.getFormat()).isEqualTo("Other");
        verify(itemService, never()).addPhotos(anyLong(), anyList());
    }

    // ---- XLSX ----

    private XSSFWorkbook readXlsx(byte[] bytes) throws IOException {
        return new XSSFWorkbook(new ByteArrayInputStream(bytes));
    }

    @Test
    void exportExcel_unknownCollectionThrowsNotFound() {
        when(collectionRepository.findById(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.exportExcel(9L)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void exportExcel_writesHeadersRowsAndPerKeyMetadataColumns_excludingDebug() throws Exception {
        collection("Rock/Pop: [Best]"); // illegal sheet-name characters
        Item a = item(10, "Abbey Road");
        a.setReleaseYear(1969);
        a.setBarcode("123");
        a.setMetadata("{\"boxOffice\":5,\"tracklist\":[\"x\",\"y\"],\"_debug\":{\"raw\":1}}");
        Item b = item(11, "Plain");
        CollectionEntry ea = entry(1, 10);
        ea.setPurchasePrice(new BigDecimal("12.50"));
        ea.setAcquisitionDate(LocalDate.of(2020, 3, 4));
        ea.setLocation("Shelf A");
        givenCollectionContains(List.of(ea, entry(2, 11)), List.of(a, b));

        byte[] bytes = service.exportExcel(1L);

        try (XSSFWorkbook wb = readXlsx(bytes)) {
            Sheet sheet = wb.getSheetAt(0);
            assertThat(sheet.getSheetName()).isEqualTo("Rock Pop   Best ");
            Row h = sheet.getRow(0);
            List<String> headers = new ArrayList<>();
            h.forEach(c -> headers.add(c.getStringCellValue()));
            assertThat(headers).startsWith("Cover", "Title", "Subtitle", "Category").endsWith("Cover URL")
                    .contains("Box Office", "Tracklist").doesNotContain("Debug", "_debug");
            assertThat(headers.indexOf("Box Office")).isLessThan(headers.indexOf("Tracklist")); // alphabetical

            Row r1 = sheet.getRow(1);
            assertThat(r1.getCell(headers.indexOf("Title")).getStringCellValue()).isEqualTo("Abbey Road");
            assertThat(r1.getCell(headers.indexOf("Category")).getStringCellValue()).isEqualTo("AUDIO");
            assertThat(r1.getCell(headers.indexOf("Release Year")).getNumericCellValue()).isEqualTo(1969.0);
            assertThat(r1.getCell(headers.indexOf("Purchase Price")).getNumericCellValue()).isEqualTo(12.5);
            assertThat(r1.getCell(headers.indexOf("Acquisition Date")).getStringCellValue()).isEqualTo("2020-03-04");
            assertThat(r1.getCell(headers.indexOf("Condition")).getStringCellValue()).isEqualTo("MINT");
            assertThat(r1.getCell(headers.indexOf("Location")).getStringCellValue()).isEqualTo("Shelf A");
            assertThat(r1.getCell(headers.indexOf("Tracklist")).getStringCellValue()).isEqualTo("x, y");
            assertThat(r1.getCell(headers.indexOf("Box Office")).getStringCellValue()).isEqualTo("5");

            Row r2 = sheet.getRow(2);
            assertThat(r2.getCell(headers.indexOf("Title")).getStringCellValue()).isEqualTo("Plain");
            assertThat(r2.getCell(headers.indexOf("Tracklist")).getStringCellValue()).isEmpty();
            assertThat(sheet.getRow(3)).isNull();
        }
    }

    @Test
    void exportExcel_emptyCollectionStillProducesHeaderOnlyWorkbook() throws Exception {
        collection("Empty");
        givenCollectionContains(List.of(), List.of());

        try (XSSFWorkbook wb = readXlsx(service.exportExcel(1L))) {
            assertThat(wb.getSheetAt(0).getPhysicalNumberOfRows()).isEqualTo(1);
            assertThat(wb.getSheetAt(0).getRow(0).getCell(1).getStringCellValue()).isEqualTo("Title");
        }
    }

    @Test
    void exportExcel_embedsLocalCoverThumbnail_andToleratesBrokenCovers() throws Exception {
        collection("Covers");
        Item ok = item(10, "HasCover");
        ok.setCoverUrl("/media/ok.png");
        Item broken = item(11, "BrokenCover");
        broken.setCoverUrl("/media/gone.png");
        Item notAnImage = item(12, "NotImage");
        notAnImage.setCoverUrl("/media/text.png");
        givenCollectionContains(List.of(entry(1, 10), entry(2, 11), entry(3, 12)), List.of(ok, broken, notAnImage));
        when(storageService.load("ok.png")).thenReturn(new ByteArrayResource(png(400, 200)));
        when(storageService.load("gone.png")).thenThrow(new RuntimeException("missing file"));
        when(storageService.load("text.png")).thenReturn(new ByteArrayResource("not an image".getBytes()));

        try (XSSFWorkbook wb = readXlsx(service.exportExcel(1L))) {
            assertThat(wb.getAllPictures()).hasSize(1);
            assertThat(wb.getSheetAt(0).getPhysicalNumberOfRows()).isEqualTo(4); // header + all 3 rows survive
            BufferedImage thumb = ImageIO.read(new ByteArrayInputStream(wb.getAllPictures().get(0).getData()));
            assertThat(thumb.getWidth()).isEqualTo(160); // downscaled to 160 px on the long edge
            assertThat(thumb.getHeight()).isEqualTo(80);
        }
    }

    @Test
    void exportExcel_fallsBackToFirstGalleryPhotoWhenNoCoverUrl() throws Exception {
        collection("Photos");
        Item i = item(10, "NoCover");
        givenCollectionContains(List.of(entry(1, 10)), List.of(i));
        when(photoRepository.findByItemIdOrderBySortOrderAscIdAsc(10L)).thenReturn(List.of(
                ItemPhoto.builder().id(1L).itemId(10L).storageKey("first.png").angle("FRONT").sortOrder(0).build()));
        when(storageService.load("first.png")).thenReturn(new ByteArrayResource(png(50, 50)));

        try (XSSFWorkbook wb = readXlsx(service.exportExcel(1L))) {
            assertThat(wb.getAllPictures()).hasSize(1);
        }
    }

    @Test
    void exportExcel_unparseableMetadataDoesNotFailExport() throws Exception {
        collection("Bad");
        Item i = item(10, "Weird");
        i.setMetadata("{not json");
        givenCollectionContains(List.of(entry(1, 10)), List.of(i));

        try (XSSFWorkbook wb = readXlsx(service.exportExcel(1L))) {
            assertThat(wb.getSheetAt(0).getRow(1).getCell(1).getStringCellValue()).isEqualTo("Weird");
        }
    }
}
