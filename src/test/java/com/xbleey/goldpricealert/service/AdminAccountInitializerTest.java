package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.model.AppUser;
import com.xbleey.goldpricealert.repository.AppUserStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminAccountInitializerTest {

    private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

    @Test
    void bootstrapsAdminOnlyWhenUserTableIsCompletelyEmpty() {
        AppUserStore userStore = mock(AppUserStore.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        when(userStore.count()).thenReturn(0L);
        when(passwordEncoder.encode("StrongPass123!")).thenReturn("{bcrypt}encoded");
        AdminAccountInitializer initializer = new AdminAccountInitializer(
                userStore,
                passwordEncoder,
                Clock.fixed(NOW, ZoneOffset.UTC),
                "SuperAdmin",
                "StrongPass123!"
        );

        initializer.run(new DefaultApplicationArguments());

        ArgumentCaptor<AppUser> captor = ArgumentCaptor.forClass(AppUser.class);
        verify(userStore).save(captor.capture());
        AppUser saved = captor.getValue();
        assertThat(saved.getUsername()).isEqualTo("superadmin");
        assertThat(saved.getPassword()).isEqualTo("{bcrypt}encoded");
        assertThat(saved.getRole()).isEqualTo("ADMIN");
        assertThat(saved.getEnabled()).isTrue();
    }

    @Test
    void doesNotRecreateAdminWhenOtherUsersExist() {
        AppUserStore userStore = mock(AppUserStore.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        when(userStore.count()).thenReturn(1L);
        AdminAccountInitializer initializer = new AdminAccountInitializer(
                userStore,
                passwordEncoder,
                Clock.fixed(NOW, ZoneOffset.UTC)
        );

        initializer.run(new DefaultApplicationArguments());

        verify(userStore, never()).save(any());
    }
}
