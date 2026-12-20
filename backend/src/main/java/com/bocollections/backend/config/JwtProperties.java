package com.bocollections.backend.config;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

@Component
@ConfigurationProperties(prefix = "app.jwt")
@Data
@Slf4j
public class JwtProperties implements InitializingBean, EnvironmentAware {

    /** Prefix of the placeholder default in application.yml, which is public in the repo. */
    static final String INSECURE_DEFAULT_PREFIX = "change-me-in-production";
    /** HS256 needs a key of at least 256 bits. */
    static final int MIN_SECRET_BYTES = 32;
    static final String LOCAL_PROFILE = "local";

    private String secret;
    private long accessTokenExpiryMs = 3_600_000;
    private long refreshTokenExpiryMs = 604_800_000;

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    /**
     * Runs after binding and before any consumer (JwtProvider) gets this bean, so a bad secret
     * stops startup instead of signing tokens with a key anyone can read in the repo.
     */
    @Override
    public void afterPropertiesSet() {
        boolean local = environment != null && environment.acceptsProfiles(Profiles.of(LOCAL_PROFILE));
        String problem = secretProblem(secret);
        if (problem == null) {
            return;
        }
        if (local) {
            log.warn("app.jwt.secret {}. Allowed only because the 'local' profile is active.", problem);
            return;
        }
        throw new IllegalStateException(
                "Refusing to start: app.jwt.secret " + problem + ". Set the JWT_SECRET environment "
                        + "variable to a random value of at least " + MIN_SECRET_BYTES + " bytes, "
                        + "e.g. `openssl rand -hex 32`, or run with the 'local' profile for development.");
    }

    /** Returns why the secret is unsafe, or null when it is acceptable. */
    static String secretProblem(String secret) {
        if (secret == null || secret.isBlank()) {
            return "is not set";
        }
        if (secret.startsWith(INSECURE_DEFAULT_PREFIX)) {
            return "is the built-in placeholder default, which is published in the repository";
        }
        int bytes = secret.getBytes(StandardCharsets.UTF_8).length;
        if (bytes < MIN_SECRET_BYTES) {
            return "is " + bytes + " bytes long, shorter than the required " + MIN_SECRET_BYTES;
        }
        return null;
    }
}
