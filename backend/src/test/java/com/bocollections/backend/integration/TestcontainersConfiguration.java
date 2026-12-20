package com.bocollections.backend.integration;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Throwaway infrastructure for integration tests: Postgres, Redis and RabbitMQ, each on a random
 * host port. Never touches the docker-compose dev stack (5433/6380/5672) or the dev
 * {@code collections} database. Images match docker-compose.yml so nothing new is pulled.
 *
 * <p>The containers are beans, so they live as long as the Spring context that owns them. Spring's
 * test-context cache reuses that context (and these containers) across every test class with the
 * same configuration; see {@link AbstractIntegrationTest}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    static final String RABBIT_USER = "collections";
    static final String RABBIT_PASSWORD = "collections";

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer(DockerImageName.parse("postgres:15-alpine"));
    }

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redisContainer() {
        return new GenericContainer<>(DockerImageName.parse("redis:8.0-alpine")).withExposedPorts(6379);
    }

    /** No @ServiceConnection: Boot only offers one for the dedicated testcontainers-rabbitmq
     * module, so the connection properties are registered by {@link #rabbitProperties}. */
    @Bean
    GenericContainer<?> rabbitContainer() {
        return new GenericContainer<>(DockerImageName.parse("rabbitmq:4.0-management-alpine"))
                .withExposedPorts(5672)
                // guest/guest only works from localhost inside the container, so set a real user.
                .withEnv("RABBITMQ_DEFAULT_USER", RABBIT_USER)
                .withEnv("RABBITMQ_DEFAULT_PASS", RABBIT_PASSWORD)
                .waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));
    }

    @Bean
    DynamicPropertyRegistrar rabbitProperties(@Qualifier("rabbitContainer") GenericContainer<?> rabbitContainer) {
        return registry -> {
            registry.add("spring.rabbitmq.host", rabbitContainer::getHost);
            registry.add("spring.rabbitmq.port", () -> rabbitContainer.getMappedPort(5672));
            registry.add("spring.rabbitmq.username", () -> RABBIT_USER);
            registry.add("spring.rabbitmq.password", () -> RABBIT_PASSWORD);
        };
    }
}
