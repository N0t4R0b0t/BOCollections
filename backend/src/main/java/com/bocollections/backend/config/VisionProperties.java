package com.bocollections.backend.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Vision endpoints, tried in order — first one that responds wins. Each endpoint may be an
 * Ollama box, a Gemini API key, or an Anthropic API key (see {@code provider}); mixing them lets
 * one act as a failover for another. Endpoints may only have some vision models pulled/available, so
 * per-task overrides let one endpoint use a different model than another for the same task.
 * Marking one endpoint {@code primary: true} moves it to the front of the failover order
 * regardless of its position in the list; with none marked, list order wins as before. When
 * `endpoints` is empty, VisualScanService falls back to a single legacy Ollama endpoint built
 * from spring.ai.ollama.base-url + app.vision.*-model, so existing single-box setups keep
 * working unchanged.
 *
 * {@code onlyForTasks} scopes an endpoint to specific {@link VisionTask}s (empty/unset = eligible
 * for every task, the default). Lets a paid endpoint like Anthropic/Claude — needed specifically
 * for SHELF_DETECT's dense-photo accuracy — stay out of the failover chain for VERIFY/EXTRACT
 * (single-item scan mode), where a free Gemini/Ollama endpoint works fine and costs nothing.
 */
@Component
@ConfigurationProperties(prefix = "app.vision")
@Data
public class VisionProperties {

    private List<Endpoint> endpoints = List.of();

    @Data
    public static class Endpoint {
        private String name;
        private VisionProvider provider = VisionProvider.OLLAMA;
        private boolean primary = false;
        private String baseUrl;
        private String apiKey;
        private String model;
        private String verifyModel;
        private String extractModel;
        private String shelfDetectModel;
        private List<VisionTask> onlyForTasks = List.of();

        public String modelFor(VisionTask task) {
            String override = switch (task) {
                case VERIFY -> verifyModel;
                case EXTRACT -> extractModel;
                case SHELF_DETECT -> shelfDetectModel;
            };
            return override != null ? override : model;
        }

        public boolean eligibleFor(VisionTask task) {
            return onlyForTasks.isEmpty() || onlyForTasks.contains(task);
        }
    }
}
