package com.bocollections.backend.config;

/** Which vision call is being made — lets each Ollama endpoint pull a different model per task. */
public enum VisionTask {
    VERIFY, EXTRACT,
    /** Whole-image shelf-mode item detection (title + grid-cell position + category/format) —
     * see ThriftService.THRIFT_PROMPT. Uses Claude specifically: confirmed live that Gemini and
     * every Ollama model tried hallucinate badly on dense shelf photos, while Claude doesn't. */
    SHELF_DETECT
}
