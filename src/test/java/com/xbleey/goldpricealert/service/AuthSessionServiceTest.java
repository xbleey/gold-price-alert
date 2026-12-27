package com.xbleey.goldpricealert.service;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthSessionServiceTest {

    private static final Instant NOW = Instant.parse("2026-02-18T12:00:00Z");

    @Test
    void loginShouldPersistSessionWithUserIdAndIndexToRedis() {
        AuthenticationManager authenticationManager = mock(AuthenticationManager.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        @SuppressWarnings("unchecked")
        SetOperations<String, String> setOps = mock(SetOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.opsForSet()).thenReturn(setOps);
        DatabaseUserDetailsService.AppUserDetails principal = new DatabaseUserDetailsService.AppUserDetails(
                7L,
                "admin",
                "{bcrypt}hash",
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")),
                true
        );
        Authentication authenticated = UsernamePasswordAuthenticationToken.authenticated(
                principal,
                null,
                principal.getAuthorities()
        );
        when(authenticationManager.authenticate(any(Authentication.class))).thenReturn(authenticated);
        AuthSessionService service = new AuthSessionService(
                authenticationManager,
                redisTemplate,
                objectMapper(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofHours(12)
        );

        AuthSessionService.AuthSession session = service.login(" Admin ", "admin1234");

        ArgumentCaptor<Authentication> authenticationCaptor = ArgumentCaptor.forClass(Authentication.class);
        verify(authenticationManager).authenticate(authenticationCaptor.capture());
        Authentication captured = authenticationCaptor.getValue();
        assertThat(captured.getName()).isEqualTo("admin");
        assertThat(captured.getCredentials()).isEqualTo("admin1234");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> valueCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(keyCaptor.capture(), valueCaptor.capture(), eq(Duration.ofHours(12)));
        assertThat(keyCaptor.getValue()).isEqualTo("gold:auth:session:" + session.token());
        assertThat(session.token().length()).isGreaterThanOrEqualTo(43);
        assertThat(valueCaptor.getValue()).contains("\"userId\":7", "\"username\":\"admin\"");
        assertThat(session.userId()).isEqualTo(7L);
        assertThat(session.username()).isEqualTo("admin");
        assertThat(session.role()).isEqualTo("ADMIN");
        assertThat(session.loginAt()).isEqualTo(NOW);
        assertThat(session.expiresAt()).isEqualTo(NOW.plus(Duration.ofHours(12)));
        verify(setOps).add("gold:auth:user-sessions:id:7", session.token());
        verify(setOps).add("gold:auth:user-sessions:name:admin", session.token());
    }

    @Test
    void getSessionShouldReturnSessionWhenTokenExistsAndRejectExpiredSession() {
        AuthenticationManager authenticationManager = mock(AuthenticationManager.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);
        when(ops.get("gold:auth:session:token-1")).thenReturn("""
                {"userId":7,"username":"admin","role":"ADMIN","loginAt":"2026-02-18T12:00:00Z","expiresAt":"2026-02-18T13:00:00Z"}
                """);
        when(ops.get("gold:auth:session:token-expired")).thenReturn("""
                {"userId":7,"username":"admin","role":"ADMIN","loginAt":"2026-02-18T10:00:00Z","expiresAt":"2026-02-18T11:59:59Z"}
                """);
        AuthSessionService service = new AuthSessionService(
                authenticationManager,
                redisTemplate,
                objectMapper(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofHours(12)
        );

        Optional<AuthSessionService.AuthSession> session = service.getSession("token-1");

        assertThat(session).isPresent();
        assertThat(session.get().token()).isEqualTo("token-1");
        assertThat(session.get().userId()).isEqualTo(7L);
        assertThat(session.get().username()).isEqualTo("admin");
        assertThat(session.get().role()).isEqualTo("ADMIN");

        assertThat(service.getSession("token-expired")).isEmpty();
        verify(redisTemplate).delete("gold:auth:session:token-expired");
    }

    @Test
    void logoutShouldDeleteRedisSession() {
        AuthenticationManager authenticationManager = mock(AuthenticationManager.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.delete("gold:auth:session:token-2")).thenReturn(true);
        AuthSessionService service = new AuthSessionService(
                authenticationManager,
                redisTemplate,
                objectMapper(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofHours(12)
        );

        boolean revoked = service.logout(" token-2 ");

        assertThat(revoked).isTrue();
        verify(redisTemplate).delete("gold:auth:session:token-2");
    }

    @Test
    void revokeUserSessionsDeletesAllIndexedTokens() {
        AuthenticationManager authenticationManager = mock(AuthenticationManager.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        SetOperations<String, String> setOps = mock(SetOperations.class);
        when(redisTemplate.opsForSet()).thenReturn(setOps);
        when(setOps.members("gold:auth:user-sessions:id:7")).thenReturn(Set.of("tok-a", "tok-b"));
        when(setOps.members("gold:auth:user-sessions:name:admin")).thenReturn(Set.of("tok-b", "tok-c"));
        AuthSessionService service = new AuthSessionService(
                authenticationManager,
                redisTemplate,
                objectMapper(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofHours(12)
        );

        service.revokeUserSessions(7L, "Admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<String>> keysCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(redisTemplate).delete(keysCaptor.capture());
        assertThat(keysCaptor.getValue()).containsExactlyInAnyOrder(
                "gold:auth:session:tok-a",
                "gold:auth:session:tok-b",
                "gold:auth:session:tok-c",
                "gold:auth:user-sessions:id:7",
                "gold:auth:user-sessions:name:admin"
        );
    }

    @Test
    void loginEnforcesRateLimitAfterMaxFailures() {
        AuthenticationManager authenticationManager = mock(AuthenticationManager.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get("gold:auth:login:fail:admin")).thenReturn("10");
        AuthSessionService service = new AuthSessionService(
                authenticationManager,
                redisTemplate,
                objectMapper(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofHours(1),
                10,
                Duration.ofMinutes(5)
        );

        assertThatThrownBy(() -> service.login("admin", "wrong-password"))
                .isInstanceOf(AuthRateLimitException.class)
                .hasMessageContaining("too many failed login attempts");

        when(valueOps.get("gold:auth:login:fail:alice")).thenReturn(null);
        when(valueOps.increment("gold:auth:login:fail:alice")).thenReturn(1L);
        when(authenticationManager.authenticate(any(Authentication.class)))
                .thenThrow(new BadCredentialsException("bad"));

        assertThatThrownBy(() -> service.login("alice", "wrong-password"))
                .isInstanceOf(BadCredentialsException.class);
        verify(redisTemplate).expire("gold:auth:login:fail:alice", Duration.ofMinutes(5));
    }

    private ObjectMapper objectMapper() {
        return JsonMapper.builder().build();
    }
}
