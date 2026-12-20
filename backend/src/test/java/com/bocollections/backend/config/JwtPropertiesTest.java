package com.bocollections.backend.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtPropertiesTest {

    private static final String BUILT_IN_DEFAULT = "change-me-in-production-at-least-256-bits-long-secret-key";
    /** What the LXC installer generates: `openssl rand -hex 32`, 64 characters. */
    private static final String HEX_32 = "3f2a9c1d8e7b6a5f4e3d2c1b0a9f8e7d6c5b4a39281706f5e4d3c2b1a0f9e8d7";

    private static JwtProperties props(String secret, String... profiles) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profiles);
        JwtProperties props = new JwtProperties();
        props.setEnvironment(env);
        props.setSecret(secret);
        return props;
    }

    @Test
    void builtInDefaultFailsWithoutLocalProfile() {
        assertThatThrownBy(() -> props(BUILT_IN_DEFAULT).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("placeholder default")
                .hasMessageContaining("JWT_SECRET");
    }

    @Test
    void builtInDefaultFailsUnderOtherProfiles() {
        assertThatThrownBy(() -> props(BUILT_IN_DEFAULT, "prod").afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void shortSecretFails() {
        assertThatThrownBy(() -> props("a".repeat(31)).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("31 bytes");
    }

    @Test
    void lengthIsCountedInUtf8Bytes() {
        // 16 two-byte characters are 32 bytes, which is enough for HS256.
        assertThat(JwtProperties.secretProblem("é".repeat(16))).isNull();
    }

    @Test
    void missingOrBlankSecretFails() {
        assertThatThrownBy(() -> props(null).afterPropertiesSet()).hasMessageContaining("not set");
        assertThatThrownBy(() -> props("   ").afterPropertiesSet()).hasMessageContaining("not set");
    }

    @Test
    void randomSecretOfAtLeast32BytesPasses() {
        assertThatCode(() -> props(HEX_32).afterPropertiesSet()).doesNotThrowAnyException();
        assertThatCode(() -> props("x".repeat(32)).afterPropertiesSet()).doesNotThrowAnyException();
    }

    @Test
    void localProfileAllowsDefaultAndShortSecrets() {
        assertThatCode(() -> props(BUILT_IN_DEFAULT, "local").afterPropertiesSet()).doesNotThrowAnyException();
        assertThatCode(() -> props("short", "local").afterPropertiesSet()).doesNotThrowAnyException();
        assertThatCode(() -> props(BUILT_IN_DEFAULT, "dev", "local").afterPropertiesSet()).doesNotThrowAnyException();
    }
}
