package com.bocollections.backend.service;

import org.springframework.util.MimeTypeUtils;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * {@code VisualScanService.parseMime} is package-private and the services call it on the mocked
 * bean when storing photos (it would return null from a mock and NPE). This helper lives in the
 * service package only so integration tests can stub it.
 */
public final class VisualScanServiceTestStubs {

    private VisualScanServiceTestStubs() {}

    public static void stubParseMime(VisualScanService mock) {
        when(mock.parseMime(any())).thenReturn(MimeTypeUtils.IMAGE_JPEG);
    }
}
