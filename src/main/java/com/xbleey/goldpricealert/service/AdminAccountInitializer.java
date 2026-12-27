package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.model.AppUser;
import com.xbleey.goldpricealert.repository.AppUserStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Locale;

@Component
public class AdminAccountInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminAccountInitializer.class);
    private static final String DEFAULT_ADMIN_USERNAME = "admin";
    private static final String DEFAULT_ADMIN_PASSWORD = "admin";

    private final AppUserStore userStore;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;
    private final String initialAdminUsername;
    private final String initialAdminPassword;

    @Autowired
    public AdminAccountInitializer(
            AppUserStore userStore,
            PasswordEncoder passwordEncoder,
            Clock clock,
            @Value("${gold.auth.initial-admin-username:admin}") String initialAdminUsername,
            @Value("${gold.auth.initial-admin-password:admin}") String initialAdminPassword
    ) {
        this.userStore = userStore;
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
        this.initialAdminUsername = initialAdminUsername == null || initialAdminUsername.isBlank()
                ? DEFAULT_ADMIN_USERNAME
                : initialAdminUsername.trim().toLowerCase(Locale.ROOT);
        this.initialAdminPassword = initialAdminPassword == null || initialAdminPassword.isBlank()
                ? DEFAULT_ADMIN_PASSWORD
                : initialAdminPassword;
    }

    public AdminAccountInitializer(AppUserStore userStore, PasswordEncoder passwordEncoder, Clock clock) {
        this(userStore, passwordEncoder, clock, DEFAULT_ADMIN_USERNAME, DEFAULT_ADMIN_PASSWORD);
    }

    @Override
    public void run(ApplicationArguments args) {
        // 仅在 app_user 表完全为空时初始化默认管理员，避免删除或重命名 admin 后重启自动复活
        if (userStore.count() > 0) {
            return;
        }
        Instant now = clock.instant();
        AppUser admin = new AppUser();
        admin.setUsername(initialAdminUsername);
        admin.setPassword(passwordEncoder.encode(initialAdminPassword));
        admin.setRole("ADMIN");
        admin.setEnabled(Boolean.TRUE);
        admin.setCreatedAt(now);
        admin.setUpdatedAt(now);
        try {
            userStore.save(admin);
            log.info("Bootstrap admin account created: username={}", initialAdminUsername);
            if (DEFAULT_ADMIN_PASSWORD.equals(initialAdminPassword) || initialAdminPassword.length() < 8) {
                log.warn("Bootstrap admin account is using a weak/default password; please change it immediately.");
            }
        } catch (DuplicateKeyException ex) {
            log.info("Bootstrap admin account already exists: username={}", initialAdminUsername);
        }
    }
}
