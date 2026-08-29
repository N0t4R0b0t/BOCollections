package com.bocollections.backend.service;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for ShelfOcrService's segmentation math — the row-band and column-boundary
 * detection that stands in for a vision LLM's (unreliable, per this session's live testing)
 * bounding-box guess. Deterministic, synthetic images only; no Tesseract/AI call involved, so
 * these run anywhere without the native OCR install.
 */
class ShelfOcrServiceTest {

    private final ShelfOcrService service =
            new ShelfOcrService(null, null, "/unused/for/these/tests");

    // --- findItemBands ---

    @Test
    void findItemBands_separatesBusyRowsFromBlankRows() {
        // 60px tall: rows 0-9 blank, 10-29 busy (striped), 30-39 blank, 40-59 busy (striped).
        BufferedImage img = new BufferedImage(40, 60, BufferedImage.TYPE_INT_RGB);
        fillUniform(img, 0, 10, 200);
        fillStriped(img, 10, 30);
        fillUniform(img, 30, 40, 200);
        fillStriped(img, 40, 60);

        List<int[]> bands = service.findItemBands(img);

        assertThat(bands).hasSize(2);
        assertThat(bands.get(0)[0]).isCloseTo(10, org.assertj.core.data.Offset.offset(1));
        assertThat(bands.get(0)[1]).isCloseTo(30, org.assertj.core.data.Offset.offset(1));
        assertThat(bands.get(1)[0]).isCloseTo(40, org.assertj.core.data.Offset.offset(1));
        assertThat(bands.get(1)[1]).isCloseTo(60, org.assertj.core.data.Offset.offset(1));
    }

    @Test
    void findItemBands_ignoresBandsShorterThanMinHeight() {
        // A single busy row surrounded by blank — too short to count as a real item band.
        BufferedImage img = new BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB);
        fillUniform(img, 0, 14, 200);
        fillStriped(img, 14, 16); // 2px — well under MIN_BAND_HEIGHT
        fillUniform(img, 16, 30, 200);

        assertThat(service.findItemBands(img)).isEmpty();
    }

    @Test
    void findItemBands_allBlankImageHasNoBands() {
        BufferedImage img = new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB);
        fillUniform(img, 0, 40, 180);

        assertThat(service.findItemBands(img)).isEmpty();
    }

    // --- findColumnBoundaries ---

    @Test
    void findColumnBoundaries_findsEdgesBetweenDistinctStripes() {
        // Three side-by-side "spines" of different brightness: [0,40) dark, [40,80) light,
        // [80,120) dark again — sharp brightness transitions at x=40 and x=80. Stripes wider than
        // the minimum candidate spacing (proportional to image width) so they aren't merged away.
        BufferedImage img = new BufferedImage(120, 20, BufferedImage.TYPE_INT_RGB);
        fillColumnRange(img, 0, 40, 30);
        fillColumnRange(img, 40, 80, 220);
        fillColumnRange(img, 80, 120, 30);

        List<Integer> boundaries = service.findColumnBoundaries(img, 0, 20);

        // Always brackets with 0 and width.
        assertThat(boundaries.getFirst()).isZero();
        assertThat(boundaries.getLast()).isEqualTo(120);
        // A real boundary lands close to each transition.
        assertThat(boundaries).anyMatch(b -> Math.abs(b - 40) <= 2);
        assertThat(boundaries).anyMatch(b -> Math.abs(b - 80) <= 2);
    }

    @Test
    void findColumnBoundaries_uniformImageHasNoInteriorBoundaries() {
        BufferedImage img = new BufferedImage(120, 20, BufferedImage.TYPE_INT_RGB);
        fillColumnRange(img, 0, 120, 150);

        List<Integer> boundaries = service.findColumnBoundaries(img, 0, 20);

        assertThat(boundaries).containsExactly(0, 120);
    }

    // --- test image helpers ---

    private void fillUniform(BufferedImage img, int yStart, int yEnd, int gray) {
        int rgb = (gray << 16) | (gray << 8) | gray;
        for (int y = yStart; y < yEnd; y++) {
            for (int x = 0; x < img.getWidth(); x++) {
                img.setRGB(x, y, rgb);
            }
        }
    }

    /** Alternating black/white vertical stripes — high row-to-row and column-to-column pixel
     * variance, standing in for a row of real, visually busy spines. */
    private void fillStriped(BufferedImage img, int yStart, int yEnd) {
        for (int y = yStart; y < yEnd; y++) {
            for (int x = 0; x < img.getWidth(); x++) {
                int gray = (x / 3) % 2 == 0 ? 20 : 235;
                img.setRGB(x, y, (gray << 16) | (gray << 8) | gray);
            }
        }
    }

    private void fillColumnRange(BufferedImage img, int xStart, int xEnd, int gray) {
        int rgb = (gray << 16) | (gray << 8) | gray;
        for (int y = 0; y < img.getHeight(); y++) {
            for (int x = xStart; x < xEnd; x++) {
                img.setRGB(x, y, rgb);
            }
        }
    }
}
