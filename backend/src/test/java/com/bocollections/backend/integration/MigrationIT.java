package com.bocollections.backend.integration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every Flyway migration applies cleanly to an empty Postgres 15 database, and the resulting schema
 * passes Hibernate's {@code ddl-auto: validate}. Both happen while the Spring context starts, so a
 * broken migration or an entity/schema mismatch fails this class (and every other integration
 * test) at context load. The assertions below pin down that the checks really ran.
 */
class MigrationIT extends AbstractIntegrationTest {

    @Autowired Flyway flyway;
    @Autowired Environment environment;
    @Autowired JdbcTemplate jdbc;

    @Test
    void everyMigrationOnTheClasspathIsAppliedSuccessfully() throws IOException {
        List<String> migrationFiles = migrationVersionsOnClasspath();
        assertThat(migrationFiles).as("migration files found").isNotEmpty();

        MigrationInfo[] applied = flyway.info().applied();
        assertThat(applied)
                .as("no migration may be failed, pending or out of order")
                .allSatisfy(m -> assertThat(m.getState()).as("%s %s", m.getVersion(), m.getDescription())
                        .isEqualTo(MigrationState.SUCCESS));
        assertThat(flyway.info().pending()).as("pending migrations").isEmpty();
        assertThat(Arrays.stream(applied).map(m -> m.getVersion().getVersion()).toList())
                .as("applied versions match the V*__*.sql files")
                .containsExactlyInAnyOrderElementsOf(migrationFiles);
    }

    @Test
    void hibernateValidatesTheMigratedSchema() {
        // If someone switches this to update/create, Hibernate would quietly patch the schema and
        // a missing migration would go unnoticed here and fail in production instead.
        assertThat(environment.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
    }

    @Test
    void seedDataFromMigrationsIsPresent() {
        // V15 seeds the singleton settings row that registration depends on.
        Boolean registrationEnabled = jdbc.queryForObject(
                "SELECT registration_enabled FROM app_settings WHERE id = 1", Boolean.class);
        assertThat(registrationEnabled).isTrue();
    }

    private static List<String> migrationVersionsOnClasspath() throws IOException {
        Resource[] resources = new PathMatchingResourcePatternResolver()
                .getResources("classpath*:db/migration/V*__*.sql");
        return Arrays.stream(resources)
                .map(Resource::getFilename)
                .filter(Objects::nonNull)
                .map(name -> name.substring(1, name.indexOf("__")).replace('_', '.'))
                .distinct()
                .toList();
    }
}
