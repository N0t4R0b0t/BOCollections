package com.bocollections.backend.config;

/** Which vision call is being made — lets each Ollama endpoint pull a different model per task. */
public enum VisionTask {
    VERIFY, EXTRACT,
    /** Text-only: interpret already-OCR'd raw text into structured items — see ShelfOcrService.
     * Called with an empty media list, unlike the other tasks. */
    OCR_INTERPRET
}
