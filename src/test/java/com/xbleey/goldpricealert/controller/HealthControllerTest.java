package com.xbleey.goldpricealert.controller;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HealthControllerTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-02-06T12:00:00Z"), ZoneOffset.UTC);

    @Test
    void livenessShouldReturnUp() {
        HealthController controller = new HealthController(FIXED_CLOCK, null, null);

        Map<String, Object> response = controller.liveness();

        assertThat(response).containsEntry("status", "UP");
        assertThat(response).containsEntry("timestamp", "2026-02-06T12:00:00Z");
    }

    @Test
    void readinessShouldReturn503WhenComponentsAreUnconfigured() {
        HealthController controller = new HealthController(FIXED_CLOCK, null, null);

        ResponseEntity<Map<String, Object>> response = controller.readiness();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).containsEntry("status", "DOWN");
        Map<String, Object> checks = asMap(response.getBody().get("checks"));
        assertThat(asMap(checks.get("database"))).containsEntry("status", "DOWN");
        assertThat(asMap(checks.get("redis"))).containsEntry("status", "DOWN");
    }

    @Test
    void readinessShouldReturn200WhenBothDependenciesAreUp() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.isValid(2)).thenReturn(true);

        RedisConnectionFactory redisFactory = mock(RedisConnectionFactory.class);
        RedisConnection redisConnection = mock(RedisConnection.class);
        when(redisFactory.getConnection()).thenReturn(redisConnection);
        when(redisConnection.ping()).thenReturn("PONG");

        HealthController controller = new HealthController(FIXED_CLOCK, dataSource, redisFactory);

        ResponseEntity<Map<String, Object>> response = controller.readiness();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("status", "UP");
    }

    @Test
    void readinessShouldReturn503WithoutLeakingInternalExceptionDetails() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("Access denied for user 'root'@'10.140.0.2'"));

        RedisConnectionFactory redisFactory = mock(RedisConnectionFactory.class);
        when(redisFactory.getConnection()).thenThrow(new RuntimeException("Unable to connect to 10.140.0.2:6379"));

        HealthController controller = new HealthController(FIXED_CLOCK, dataSource, redisFactory);

        ResponseEntity<Map<String, Object>> response = controller.readiness();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).containsEntry("status", "DOWN");
        Map<String, Object> checks = asMap(response.getBody().get("checks"));
        assertThat(asMap(checks.get("database")).get("message").toString())
                .doesNotContain("10.140.0.2", "root", "SQLException");
        assertThat(asMap(checks.get("redis")).get("message").toString())
                .doesNotContain("10.140.0.2", "6379", "RuntimeException");
    }

    @Test
    void readinessShouldReturn503WhenRedisPingIsUnexpected() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.isValid(2)).thenReturn(true);

        RedisConnectionFactory redisFactory = mock(RedisConnectionFactory.class);
        RedisConnection redisConnection = mock(RedisConnection.class);
        when(redisFactory.getConnection()).thenReturn(redisConnection);
        when(redisConnection.ping()).thenReturn("ERR");

        HealthController controller = new HealthController(FIXED_CLOCK, dataSource, redisFactory);

        ResponseEntity<Map<String, Object>> response = controller.readiness();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).containsEntry("status", "DOWN");
        Map<String, Object> checks = asMap(response.getBody().get("checks"));
        assertThat(asMap(checks.get("redis"))).containsEntry("status", "DOWN");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }
}
