package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.model.AppUser;
import com.xbleey.goldpricealert.repository.AppUserStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AppUserServiceTest {

    private static final Instant NOW = Instant.parse("2026-02-17T12:00:00Z");

    @Test
    void createShouldNormalizeUsernameEncodePasswordAndPersist() {
        AppUserStore store = mock(AppUserStore.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        when(store.findByUsername("admin")).thenReturn(Optional.empty());
        when(passwordEncoder.encode("admin1234")).thenReturn("{bcrypt}encoded-password");
        when(store.save(any(AppUser.class))).thenAnswer(invocation -> {
            AppUser user = invocation.getArgument(0, AppUser.class);
            user.setId(1L);
            return user;
        });
        AppUserService service = new AppUserService(store, passwordEncoder, clock);

        AppUser created = service.create(" Admin ", "admin1234", "ADMIN", true);

        assertThat(created.getId()).isEqualTo(1L);
        assertThat(created.getUsername()).isEqualTo("admin");
        assertThat(created.getPassword()).isEqualTo("{bcrypt}encoded-password");
        assertThat(created.getRole()).isEqualTo("ADMIN");
        assertThat(created.getEnabled()).isTrue();
        assertThat(created.getCreatedAt()).isEqualTo(NOW);
        assertThat(created.getUpdatedAt()).isEqualTo(NOW);
    }

    @Test
    void createShouldRejectShortPasswordAndDuplicateUsername() {
        AppUserStore store = mock(AppUserStore.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        AppUser existing = new AppUser();
        existing.setId(1L);
        existing.setUsername("admin");
        when(store.findByUsername("admin")).thenReturn(Optional.of(existing));
        when(store.findByUsername("newuser")).thenReturn(Optional.empty());
        AppUserService service = new AppUserService(store, passwordEncoder, clock);

        assertThatThrownBy(() -> service.create("admin", "admin1234", "ADMIN", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("username already exists");

        assertThatThrownBy(() -> service.create("newuser", "1234", "USER", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("between 8 and 128");
    }

    @Test
    void updateShouldApplyProvidedFieldsAndRevokeSessions() {
        AppUserStore store = mock(AppUserStore.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        AuthSessionService sessionService = mock(AuthSessionService.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        AppUser existing = new AppUser();
        existing.setId(2L);
        existing.setUsername("user");
        existing.setPassword("{bcrypt}old");
        existing.setRole("USER");
        existing.setEnabled(true);
        when(store.findById(2L)).thenReturn(Optional.of(existing));
        when(store.findByUsername("new-user")).thenReturn(Optional.empty());
        when(passwordEncoder.encode("new-password")).thenReturn("{bcrypt}new");
        AppUserService service = new AppUserService(store, passwordEncoder, clock, sessionService);

        AppUser updated = service.update(2L, "new-user", "new-password", "ADMIN", false, "admin");

        ArgumentCaptor<AppUser> captor = ArgumentCaptor.forClass(AppUser.class);
        verify(store).update(captor.capture());
        AppUser persisted = captor.getValue();
        assertThat(updated).isSameAs(existing);
        assertThat(persisted.getUsername()).isEqualTo("new-user");
        assertThat(persisted.getPassword()).isEqualTo("{bcrypt}new");
        assertThat(persisted.getRole()).isEqualTo("ADMIN");
        assertThat(persisted.getEnabled()).isFalse();
        assertThat(persisted.getUpdatedAt()).isEqualTo(NOW);
        verify(sessionService).revokeUserSessions(2L, "user");
        verify(sessionService).revokeUserSessions(2L, "new-user");
    }

    @Test
    void updateAndDeleteShouldProtectSelfAndLastEnabledAdmin() {
        AppUserStore store = mock(AppUserStore.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        AppUser admin = new AppUser();
        admin.setId(1L);
        admin.setUsername("admin");
        admin.setRole("ADMIN");
        admin.setEnabled(true);
        when(store.findById(1L)).thenReturn(Optional.of(admin));
        when(store.countEnabledAdmins()).thenReturn(1L);
        AppUserService service = new AppUserService(store, passwordEncoder, clock);

        assertThatThrownBy(() -> service.delete(1L, "admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currently authenticated user");

        assertThatThrownBy(() -> service.delete(1L, "other-admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("last enabled admin");

        assertThatThrownBy(() -> service.update(1L, null, null, null, false, "admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currently authenticated user");

        assertThatThrownBy(() -> service.update(1L, null, null, "USER", null, "other-admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("last enabled admin");
    }

    @Test
    void deleteShouldDelegateToStoreAndRevokeSessions() {
        AppUserStore store = mock(AppUserStore.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        AuthSessionService sessionService = mock(AuthSessionService.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        AppUser user = new AppUser();
        user.setId(3L);
        user.setUsername("normaluser");
        user.setRole("USER");
        user.setEnabled(true);
        when(store.findById(3L)).thenReturn(Optional.of(user));
        when(store.deleteById(3L)).thenReturn(1);
        AppUserService service = new AppUserService(store, passwordEncoder, clock, sessionService);

        boolean deleted = service.delete(3L, "admin");

        assertThat(deleted).isTrue();
        verify(store).deleteById(3L);
        verify(sessionService).revokeUserSessions(3L, "normaluser");
    }
}
