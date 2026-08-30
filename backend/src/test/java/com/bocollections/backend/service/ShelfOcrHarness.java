package com.bocollections.backend.service;

import com.bocollections.backend.dto.thrift.RawItem;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Fast offline harness for {@link ShelfOcrService}'s segmentation + OCR pipeline — no Spring
 * context, no database, no network/AI call (see {@link ShelfOcrService#detectItems}). Exists
 * because every tuning experiment against the real backend took 5-15+ minutes (rebuild, restart,
 * wait on the background worker, wait on a real AI call) — this turns "change a constant, see the
 * effect" into a few-second loop. See the "Shelf OCR: Accuracy & Detection-Rate Experimentation
 * Plan" for how this fits into the broader tuning effort.
 * <p>
 * Run via the {@code ocrHarness} Gradle task (wires up the classpath and Tesseract's tessdata
 * path automatically), e.g.:
 * <pre>{@code
 * ./gradlew ocrHarness -Pphoto=/home/coder/BOCollections/samples/20260819_163802.jpg
 * ./gradlew ocrHarness -Pphoto=/home/coder/BOCollections/samples/20260819_163802.jpg -Pcsv=/tmp/out.csv
 * }</pre>
 * The optional {@code -Pcsv} path gets a `title,x,y,w,h,confidence` dump — feed that into the
 * same PIL-overlay rendering approach used throughout the OCR investigation to eyeball results
 * as a picture instead of a candidate list.
 */
public class ShelfOcrHarness {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: ShelfOcrHarness <photo-path> [csv-output-path]");
            System.exit(1);
        }
        Path photoPath = Path.of(args[0]);
        String tessdataPath = System.getenv().getOrDefault("OCR_TESSDATA_PATH", "/usr/share/tesseract-ocr/5/tessdata");

        ShelfOcrService service = new ShelfOcrService(null, null, tessdataPath);
        byte[] imageBytes = Files.readAllBytes(photoPath);

        long start = System.currentTimeMillis();
        ShelfOcrService.Detection detection = service.detectItems(imageBytes);
        long elapsedMs = System.currentTimeMillis() - start;

        List<RawItem> items = detection.items();
        System.out.printf(Locale.ROOT, "%s -> %d candidates in %dms%n", photoPath.getFileName(), items.size(), elapsedMs);
        for (int i = 0; i < items.size(); i++) {
            RawItem item = items.get(i);
            System.out.printf(Locale.ROOT, "%3d. [%s] \"%s\" (x=%.4f y=%.4f w=%.4f h=%.4f)%n",
                    i + 1, item.confidence(), item.title(),
                    item.bbox().getX(), item.bbox().getY(), item.bbox().getW(), item.bbox().getH());
        }

        if (args.length >= 2) {
            Path csvPath = Path.of(args[1]);
            try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(csvPath))) {
                out.println("title,x,y,w,h,confidence");
                for (RawItem item : items) {
                    out.printf(Locale.ROOT, "\"%s\",%.4f,%.4f,%.4f,%.4f,%s%n",
                            item.title().replace("\"", "'"),
                            item.bbox().getX(), item.bbox().getY(), item.bbox().getW(), item.bbox().getH(),
                            item.confidence());
                }
            }
            System.out.println("Wrote " + csvPath);
        }
    }
}
