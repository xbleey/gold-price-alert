package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.model.AppUser;
import com.xbleey.goldpricealert.repository.AppUserStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Service
public class AppUserService {

    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[a-z0-9._-]{3,64}$");
    private static final Set<String> ALLOWED_ROLES = Set.of("ADMIN", "USER");
    private static final int PASSWORD_MIN_LENGTH = 8;
    private static final int PASSWORD_MAX_LENGTH = 128;

    private final AppUserStore userStore;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;
    private final AuthSessionService authSessionService;

    @Autowired
    public AppUserService(
            AppUserStore userStore,
            PasswordEncoder passwordEncoder,
            Clock clock,
            AuthSessionService authSessionService
    ) {
        this.userStore = userStore;
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
        this.authSessionService = authSessionService;
    }

    public AppUserService(AppUserStore userStore, PasswordEncoder passwordEncoder, Clock clock) {
        this(userStore, passwordEncoder, clock, null);
    }

    public List<AppUser> listUsers() {
        return userStore.findAll();
    }

    public AppUser getById(Long id) {
        validateId(id);
        return userStore.findById(id)
                .orElseThrow(() -> new NoSuchElementException("user not found: id=" + id));
    }

    public AppUser create(String username, String rawPassword, String role, Boolean enabled) {
        String normalizedUsername = normalizeUsername(username);
        ensureUsernameNotExists(normalizedUsername, null);
        String normalizedRole = normalizeRole(role, "USER");
        String validatedPassword = validatePassword(rawPassword);

        Instant now = clock.instant();
        AppUser user = new AppUser();
        user.setUsername(normalizedUsername);
        user.setPassword(passwordEncoder.encode(validatedPassword));
        user.setRole(normalizedRole);
        user.setEnabled(enabled == null ? Boolean.TRUE : enabled);
        user.setCreatedAt(now);
        user.setUpdatedAt(now);

        try {
            return userStore.save(user);
        } catch (DuplicateKeyException ex) {
            throw new IllegalArgumentException("username already exists: " + normalizedUsername, ex);
        }
    }

    public AppUser update(Long id, String username, String rawPassword, String role, Boolean enabled) {
        return update(id, username, rawPassword, role, enabled, null);
    }

    public AppUser update(
            Long id,
            String username,
            String rawPassword,
            String role,
            Boolean enabled,
            String operatorUsername
    ) {
        validateId(id);
        if (username == null && rawPassword == null && role == null && enabled == null) {
            throw new IllegalArgumentException("at least one field (username/password/role/enabled) must be provided");
        }

        AppUser existing = userStore.findById(id)
                .orElseThrow(() -> new NoSuchElementException("user not found: id=" + id));

        String originalUsername = existing.getUsername();
        String originalRole = existing.getRole();
        boolean wasEnabledAdmin = isEnabledAdmin(existing);

        String nextUsername = originalUsername;
        String nextRole = originalRole;
        Boolean nextEnabled = existing.getEnabled();

        if (username != null) {
            nextUsername = normalizeUsername(username);
            ensureUsernameNotExists(nextUsername, id);
        }
        if (role != null) {
            nextRole = normalizeRole(role, "USER");
        }
        if (enabled != null) {
            nextEnabled = enabled;
        }

        if (isSameOperator(originalUsername, operatorUsername) && Boolean.FALSE.equals(nextEnabled)) {
            throw new IllegalArgumentException("cannot disable currently authenticated user");
        }
        boolean willRemainEnabledAdmin = "ADMIN".equalsIgnoreCase(nextRole) && Boolean.TRUE.equals(nextEnabled);
        if (wasEnabledAdmin && !willRemainEnabledAdmin && userStore.countEnabledAdmins() <= 1) {
            throw new IllegalArgumentException("cannot disable or demote the last enabled admin user");
        }

        boolean shouldRevokeSessions = false;
        if (username != null && !Objects.equals(originalUsername, nextUsername)) {
            existing.setUsername(nextUsername);
            shouldRevokeSessions = true;
        }
        if (rawPassword != null) {
            String validatedPassword = validatePassword(rawPassword);
            existing.setPassword(passwordEncoder.encode(validatedPassword));
            shouldRevokeSessions = true;
        }
        if (role != null && !Objects.equals(originalRole, nextRole)) {
            existing.setRole(nextRole);
            shouldRevokeSessions = true;
        }
        if (enabled != null) {
            existing.setEnabled(nextEnabled);
            if (Boolean.FALSE.equals(nextEnabled)) {
                shouldRevokeSessions = true;
            }
        }
        existing.setUpdatedAt(clock.instant());

        try {
            userStore.update(existing);
        } catch (DuplicateKeyException ex) {
            throw new IllegalArgumentException("username already exists: " + existing.getUsername(), ex);
        }

        if (shouldRevokeSessions && authSessionService != null) {
            authSessionService.revokeUserSessions(existing.getId(), originalUsername);
            if (!Objects.equals(originalUsername, existing.getUsername())) {
                authSessionService.revokeUserSessions(existing.getId(), existing.getUsername());
            }
        }
        return existing;
    }

    public boolean delete(Long id) {
        return delete(id, null);
    }

    public boolean delete(Long id, String operatorUsername) {
        validateId(id);
        Optional<AppUser> existingOpt = userStore.findById(id);
        if (existingOpt.isEmpty()) {
            return false;
        }
        AppUser existing = existingOpt.get();
        if (isSameOperator(existing.getUsername(), operatorUsername)) {
            throw new IllegalArgumentException("cannot delete currently authenticated user");
        }
        if (isEnabledAdmin(existing) && userStore.countEnabledAdmins() <= 1) {
            throw new IllegalArgumentException("cannot delete the last enabled admin user");
        }
        boolean deleted = userStore.deleteById(id) > 0;
        if (deleted && authSessionService != null) {
            authSessionService.revokeUserSessions(existing.getId(), existing.getUsername());
        }
        return deleted;
    }

    private boolean isEnabledAdmin(AppUser user) {
        return user != null
                && "ADMIN".equalsIgnoreCase(user.getRole())
                && Boolean.TRUE.equals(user.getEnabled());
    }

    private boolean isSameOperator(String targetUsername, String operatorUsername) {
        if (targetUsername == null || operatorUsername == null || operatorUsername.isBlank()) {
            return false;
        }
        return targetUsername.equalsIgnoreCase(operatorUsername.trim());
    }

    private void validateId(Long id) {
        if (id == null || id <= 0) {
            throw new IllegalArgumentException("id must be > 0");
        }
    }

    private void ensureUsernameNotExists(String username, Long currentId) {
        userStore.findByUsername(username).ifPresent(found -> {
            if (currentId == null || !Objects.equals(currentId, found.getId())) {
                throw new IllegalArgumentException("username already exists: " + username);
            }
        });
    }

    private String normalizeUsername(String username) {
        if (username == null) {
            throw new IllegalArgumentException("username must not be null");
        }
        String normalized = username.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("username must not be blank");
        }
        if (!USERNAME_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException(
                    "username must match " + USERNAME_PATTERN.pattern() + " and length between 3 and 64"
            );
        }
        return normalized;
    }

    private String validatePassword(String password) {
        if (password == null) {
            throw new IllegalArgumentException("password must not be null");
        }
        if (password.isBlank()) {
            throw new IllegalArgumentException("password must not be blank");
        }
        if (password.length() < PASSWORD_MIN_LENGTH || password.length() > PASSWORD_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "password length must be between " + PASSWORD_MIN_LENGTH + " and " + PASSWORD_MAX_LENGTH
            );
        }
        return password;
    }

    private String normalizeRole(String role, String defaultRole) {
        String value = role;
        if (value == null || value.isBlank()) {
            value = defaultRole;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_ROLES.contains(normalized)) {
            throw new IllegalArgumentException("role must be one of " + ALLOWED_ROLES);
        }
        return normalized;
    }
}
