package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.model.AppUser;
import com.xbleey.goldpricealert.repository.AppUserStore;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Locale;

@Service
public class DatabaseUserDetailsService implements UserDetailsService {

    private final AppUserStore userStore;

    public DatabaseUserDetailsService(AppUserStore userStore) {
        this.userStore = userStore;
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        String normalizedUsername = normalizeUsername(username);
        AppUser user = userStore.findByUsername(normalizedUsername)
                .orElseThrow(() -> new UsernameNotFoundException("user not found: " + normalizedUsername));
        String role = normalizeRole(user.getRole());
        return new AppUserDetails(
                user.getId(),
                user.getUsername(),
                user.getPassword(),
                List.of(new SimpleGrantedAuthority("ROLE_" + role)),
                Boolean.TRUE.equals(user.getEnabled())
        );
    }

    private String normalizeUsername(String username) {
        if (username == null || username.isBlank()) {
            throw new UsernameNotFoundException("username must not be blank");
        }
        return username.trim().toLowerCase(Locale.ROOT);
    }

    private String normalizeRole(String role) {
        if (role == null || role.isBlank()) {
            return "USER";
        }
        return role.trim().toUpperCase(Locale.ROOT);
    }

    public static final class AppUserDetails implements UserDetails {

        private final Long userId;
        private final String username;
        private final String password;
        private final List<GrantedAuthority> authorities;
        private final boolean enabled;

        public AppUserDetails(
                Long userId,
                String username,
                String password,
                Collection<? extends GrantedAuthority> authorities,
                boolean enabled
        ) {
            this.userId = userId;
            this.username = username;
            this.password = password;
            this.authorities = List.copyOf(authorities);
            this.enabled = enabled;
        }

        public Long getUserId() {
            return userId;
        }

        @Override
        public Collection<? extends GrantedAuthority> getAuthorities() {
            return authorities;
        }

        @Override
        public String getPassword() {
            return password;
        }

        @Override
        public String getUsername() {
            return username;
        }

        @Override
        public boolean isEnabled() {
            return enabled;
        }
    }
}
