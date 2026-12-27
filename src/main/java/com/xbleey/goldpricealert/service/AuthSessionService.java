package com.xbleey.goldpricealert.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

@Service
public class AuthSessionService {

    private static final Logger log = LoggerFactory.getLogger(AuthSessionService.class);
    private static final String SESSION_KEY_PREFIX = "gold:auth:session:";
    private static final String USER_SESSIONS_ID_PREFIX = "gold:auth:user-sessions:id:";
    private static final String USER_SESSIONS_NAME_PREFIX = "gold:auth:user-sessions:name:";
    private static final String LOGIN_FAIL_PREFIX = "gold:auth:login:fail:";
    private static final int TOKEN_BYTE_LENGTH = 32;
    private static final int DEFAULT_LOGIN_MAX_FAILURES = 10;
    private static final Duration DEFAULT_LOGIN_LOCK_WINDOW = Duration.ofMinutes(5);

    private final AuthenticationManager authenticationManager;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Duration sessionTtl;
    private final int loginMaxFailures;
    private final Duration loginLockWindow;
    private final SecureRandom secureRandom = new SecureRandom();

    @Autowired
    public AuthSessionService(
            AuthenticationManager authenticationManager,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            @Value("${gold.auth.session-ttl:1h}") Duration sessionTtl,
            @Value("${gold.auth.login-max-failures:10}") int loginMaxFailures,
            @Value("${gold.auth.login-lock-window:5m}") Duration loginLockWindow
    ) {
        this.authenticationManager = authenticationManager;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.sessionTtl = validatePositiveDuration(sessionTtl, "gold.auth.session-ttl");
        this.loginMaxFailures = Math.max(0, loginMaxFailures);
        this.loginLockWindow = loginLockWindow == null || loginLockWindow.isZero() || loginLockWindow.isNegative()
                ? DEFAULT_LOGIN_LOCK_WINDOW
                : loginLockWindow;
    }

    public AuthSessionService(
            AuthenticationManager authenticationManager,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            Duration sessionTtl
    ) {
        this(
                authenticationManager,
                redisTemplate,
                objectMapper,
                clock,
                sessionTtl,
                DEFAULT_LOGIN_MAX_FAILURES,
                DEFAULT_LOGIN_LOCK_WINDOW
        );
    }

    public AuthSession login(String username, String password) {
        String normalizedUsername = normalizeUsername(username);
        String validatedPassword = validatePassword(password);
        checkLoginRateLimit(normalizedUsername);

        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(normalizedUsername, validatedPassword)
            );
        } catch (AuthenticationException ex) {
            recordLoginFailure(normalizedUsername);
            throw ex;
        }
        clearLoginFailures(normalizedUsername);

        Instant loginAt = clock.instant();
        Instant expiresAt = loginAt.plus(sessionTtl);
        String token = generateToken();
        String role = resolveRole(authentication.getAuthorities());
        String authenticatedUsername = authentication.getName();
        Long userId = resolveUserId(authentication);
        SessionState state = new SessionState(userId, authenticatedUsername, role, loginAt, expiresAt);
        persistSession(token, state);
        return new AuthSession(token, userId, authenticatedUsername, role, loginAt, expiresAt);
    }

    public Optional<AuthSession> getSession(String token) {
        String normalizedToken = normalizeToken(token);
        if (normalizedToken == null) {
            return Optional.empty();
        }
        try {
            ValueOperations<String, String> valueOps = redisTemplate.opsForValue();
            if (valueOps == null) {
                return Optional.empty();
            }
            String cached = valueOps.get(sessionKey(normalizedToken));
            if (cached == null || cached.isBlank()) {
                return Optional.empty();
            }
            SessionState state = objectMapper.readValue(cached, SessionState.class);
            if (state == null || state.username() == null || state.username().isBlank()) {
                redisTemplate.delete(sessionKey(normalizedToken));
                return Optional.empty();
            }
            if (state.expiresAt() != null && !state.expiresAt().isAfter(clock.instant())) {
                redisTemplate.delete(sessionKey(normalizedToken));
                removeTokenFromIndexes(normalizedToken, state.userId(), state.username());
                return Optional.empty();
            }
            return Optional.of(new AuthSession(
                    normalizedToken,
                    state.userId(),
                    state.username(),
                    state.role(),
                    state.loginAt(),
                    state.expiresAt()
            ));
        } catch (JacksonException ex) {
            log.warn("Failed to parse auth session from redis", ex);
            redisTemplate.delete(sessionKey(normalizedToken));
            return Optional.empty();
        } catch (Exception ex) {
            log.warn("Failed to read auth session from redis", ex);
            return Optional.empty();
        }
    }

    public boolean logout(String token) {
        String normalizedToken = normalizeToken(token);
        if (normalizedToken == null) {
            return false;
        }
        try {
            SessionState existing = readSessionStateBestEffort(normalizedToken);
            boolean deleted = Boolean.TRUE.equals(redisTemplate.delete(sessionKey(normalizedToken)));
            if (existing != null) {
                removeTokenFromIndexes(normalizedToken, existing.userId(), existing.username());
            }
            return deleted;
        } catch (Exception ex) {
            throw new IllegalStateException("failed to clear auth session from redis", ex);
        }
    }

    public void revokeUserSessions(Long userId, String username) {
        if (redisTemplate == null) {
            return;
        }
        try {
            SetOperations<String, String> setOps = redisTemplate.opsForSet();
            if (setOps == null) {
                return;
            }
            Set<String> tokens = new LinkedHashSet<>();
            List<String> indexKeys = new ArrayList<>();
            if (userId != null) {
                String idKey = userSessionsIdKey(userId);
                indexKeys.add(idKey);
                Set<String> byId = setOps.members(idKey);
                if (byId != null) {
                    tokens.addAll(byId);
                }
            }
            if (username != null && !username.isBlank()) {
                String nameKey = userSessionsNameKey(username.trim().toLowerCase(Locale.ROOT));
                indexKeys.add(nameKey);
                Set<String> byName = setOps.members(nameKey);
                if (byName != null) {
                    tokens.addAll(byName);
                }
            }
            List<String> keysToDelete = new ArrayList<>(tokens.size() + indexKeys.size());
            for (String token : tokens) {
                if (token != null && !token.isBlank()) {
                    keysToDelete.add(sessionKey(token.trim()));
                }
            }
            keysToDelete.addAll(indexKeys);
            if (!keysToDelete.isEmpty()) {
                redisTemplate.delete(keysToDelete);
            }
        } catch (Exception ex) {
            log.warn("Failed to revoke user sessions from redis: userId={} username={}", userId, username, ex);
        }
    }

    public Authentication toAuthentication(AuthSession session) {
        if (session == null) {
            throw new IllegalArgumentException("session must not be null");
        }
        String role = normalizeRole(session.role());
        List<SimpleGrantedAuthority> authorities = List.of(
                new SimpleGrantedAuthority("ROLE_" + role)
        );
        AuthenticatedUser principal = new AuthenticatedUser(session.userId(), session.username(), role);
        return UsernamePasswordAuthenticationToken.authenticated(principal, null, authorities);
    }

    private void persistSession(String token, SessionState state) {
        try {
            redisTemplate.opsForValue().set(
                    sessionKey(token),
                    objectMapper.writeValueAsString(state),
                    sessionTtl
            );
            indexUserSession(token, state.userId(), state.username());
        } catch (Exception ex) {
            throw new IllegalStateException("failed to persist auth session to redis", ex);
        }
    }

    private void indexUserSession(String token, Long userId, String username) {
        try {
            SetOperations<String, String> setOps = redisTemplate.opsForSet();
            if (setOps == null) {
                return;
            }
            if (userId != null) {
                String idKey = userSessionsIdKey(userId);
                setOps.add(idKey, token);
                redisTemplate.expire(idKey, sessionTtl);
            }
            if (username != null && !username.isBlank()) {
                String nameKey = userSessionsNameKey(username.trim().toLowerCase(Locale.ROOT));
                setOps.add(nameKey, token);
                redisTemplate.expire(nameKey, sessionTtl);
            }
        } catch (Exception ex) {
            log.warn("Failed to index auth session in redis", ex);
        }
    }

    private void removeTokenFromIndexes(String token, Long userId, String username) {
        try {
            SetOperations<String, String> setOps = redisTemplate.opsForSet();
            if (setOps == null) {
                return;
            }
            if (userId != null) {
                setOps.remove(userSessionsIdKey(userId), token);
            }
            if (username != null && !username.isBlank()) {
                setOps.remove(userSessionsNameKey(username.trim().toLowerCase(Locale.ROOT)), token);
            }
        } catch (Exception ex) {
            log.warn("Failed to remove token from user session index", ex);
        }
    }

    private SessionState readSessionStateBestEffort(String token) {
        try {
            ValueOperations<String, String> valueOps = redisTemplate.opsForValue();
            if (valueOps == null) {
                return null;
            }
            String cached = valueOps.get(sessionKey(token));
            if (cached == null || cached.isBlank()) {
                return null;
            }
            return objectMapper.readValue(cached, SessionState.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private void checkLoginRateLimit(String normalizedUsername) {
        if (loginMaxFailures <= 0 || redisTemplate == null) {
            return;
        }
        try {
            ValueOperations<String, String> valueOps = redisTemplate.opsForValue();
            if (valueOps == null) {
                return;
            }
            String raw = valueOps.get(loginFailKey(normalizedUsername));
            if (raw != null && !raw.isBlank()) {
                long failures = Long.parseLong(raw.trim());
                if (failures >= loginMaxFailures) {
                    throw new AuthRateLimitException("too many failed login attempts, please try again later");
                }
            }
        } catch (AuthRateLimitException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Failed to check login rate limit in redis", ex);
        }
    }

    private void recordLoginFailure(String normalizedUsername) {
        if (loginMaxFailures <= 0 || redisTemplate == null) {
            return;
        }
        try {
            ValueOperations<String, String> valueOps = redisTemplate.opsForValue();
            if (valueOps == null) {
                return;
            }
            String key = loginFailKey(normalizedUsername);
            Long count = valueOps.increment(key);
            if (count != null && count == 1L) {
                redisTemplate.expire(key, loginLockWindow);
            }
        } catch (Exception ex) {
            log.warn("Failed to record login failure in redis", ex);
        }
    }

    private void clearLoginFailures(String normalizedUsername) {
        if (loginMaxFailures <= 0 || redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.delete(loginFailKey(normalizedUsername));
        } catch (Exception ex) {
            log.warn("Failed to clear login failures in redis", ex);
        }
    }

    private String generateToken() {
        byte[] bytes = new byte[TOKEN_BYTE_LENGTH];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private Long resolveUserId(Authentication authentication) {
        if (authentication == null) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        if (principal instanceof DatabaseUserDetailsService.AppUserDetails userDetails) {
            return userDetails.getUserId();
        }
        if (principal instanceof AuthenticatedUser authenticatedUser) {
            return authenticatedUser.userId();
        }
        return null;
    }

    private String normalizeUsername(String username) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("username must not be blank");
        }
        return username.trim().toLowerCase(Locale.ROOT);
    }

    private String validatePassword(String password) {
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("password must not be blank");
        }
        return password;
    }

    private String normalizeToken(String token) {
        if (token == null) {
            return null;
        }
        String normalized = token.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    private String resolveRole(Collection<? extends GrantedAuthority> authorities) {
        if (authorities == null || authorities.isEmpty()) {
            return "USER";
        }
        for (GrantedAuthority authority : authorities) {
            if (authority == null) {
                continue;
            }
            String value = authority.getAuthority();
            if (value != null && value.startsWith("ROLE_") && value.length() > "ROLE_".length()) {
                return value.substring("ROLE_".length()).toUpperCase(Locale.ROOT);
            }
        }
        return "USER";
    }

    private String normalizeRole(String role) {
        if (role == null || role.isBlank()) {
            return "USER";
        }
        return role.trim().toUpperCase(Locale.ROOT);
    }

    private String sessionKey(String token) {
        return SESSION_KEY_PREFIX + token;
    }

    private String userSessionsIdKey(Long userId) {
        return USER_SESSIONS_ID_PREFIX + userId;
    }

    private String userSessionsNameKey(String username) {
        return USER_SESSIONS_NAME_PREFIX + username;
    }

    private String loginFailKey(String username) {
        return LOGIN_FAIL_PREFIX + username;
    }

    private Duration validatePositiveDuration(Duration ttl, String propertyName) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException(propertyName + " must be > 0");
        }
        return ttl;
    }

    private record SessionState(
            Long userId,
            String username,
            String role,
            Instant loginAt,
            Instant expiresAt
    ) {
    }

    public record AuthSession(
            String token,
            Long userId,
            String username,
            String role,
            Instant loginAt,
            Instant expiresAt
    ) {
    }
}
