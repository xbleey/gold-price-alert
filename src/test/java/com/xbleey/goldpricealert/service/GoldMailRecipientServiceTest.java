package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.model.GoldMailRecipient;
import com.xbleey.goldpricealert.repository.GoldMailRecipientStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GoldMailRecipientServiceTest {

    private static final Instant NOW = Instant.parse("2026-05-01T10:00:00Z");

    @Test
    void createNormalizesAndValidatesEmail() {
        GoldMailRecipientStore store = mock(GoldMailRecipientStore.class);
        when(store.findByEmail("alice@example.com")).thenReturn(Optional.empty());
        when(store.save(any(GoldMailRecipient.class))).thenAnswer(inv -> {
            GoldMailRecipient r = inv.getArgument(0, GoldMailRecipient.class);
            r.setId(1L);
            return r;
        });
        GoldMailRecipientService service = new GoldMailRecipientService(store, Clock.fixed(NOW, ZoneOffset.UTC));

        GoldMailRecipient created = service.create("  Alice@Example.COM ", null);
        assertThat(created.getEmail()).isEqualTo("alice@example.com");
        assertThat(created.getEnabled()).isTrue();

        assertThatThrownBy(() -> service.create("not-an-email", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid email format");
    }

    @Test
    void listEnabledEmailsDeduplicatesAndTrims() {
        GoldMailRecipientStore store = mock(GoldMailRecipientStore.class);
        GoldMailRecipient r1 = new GoldMailRecipient();
        r1.setEmail("a@example.com");
        GoldMailRecipient r2 = new GoldMailRecipient();
        r2.setEmail(" a@example.com ");
        GoldMailRecipient r3 = new GoldMailRecipient();
        r3.setEmail("b@example.com");
        when(store.findEnabled()).thenReturn(List.of(r1, r2, r3));
        GoldMailRecipientService service = new GoldMailRecipientService(store, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(service.listEnabledEmails()).containsExactly("a@example.com", "b@example.com");
    }
}
