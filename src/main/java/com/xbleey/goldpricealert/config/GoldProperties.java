package com.xbleey.goldpricealert.config;

import jakarta.annotation.PostConstruct;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Duration;

@Data
@Component
@ConfigurationProperties(prefix = "gold")
public class GoldProperties {

    private URI apiUrl;
    private Duration fetchInterval = Duration.ofSeconds(60);
    private Duration maxBaselineLag = Duration.ofMinutes(15);
    private Duration apiErrorNotifyInterval = Duration.ofMinutes(10);
    private int snapshotRetentionDays = 90;

    @PostConstruct
    public void validate() {
        if (apiUrl == null) {
            throw new IllegalStateException("gold.api-url must be configured");
        }
        if (fetchInterval == null || fetchInterval.isZero() || fetchInterval.isNegative()) {
            throw new IllegalStateException("gold.fetch-interval must be > 0");
        }
        if (maxBaselineLag == null || maxBaselineLag.isNegative()) {
            throw new IllegalStateException("gold.max-baseline-lag must be >= 0");
        }
        if (apiErrorNotifyInterval == null || apiErrorNotifyInterval.isZero() || apiErrorNotifyInterval.isNegative()) {
            throw new IllegalStateException("gold.api-error-notify-interval must be > 0");
        }
        if (snapshotRetentionDays < 0) {
            throw new IllegalStateException("gold.snapshot-retention-days must be >= 0");
        }
    }
}
