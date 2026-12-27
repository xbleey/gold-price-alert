package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import com.xbleey.goldpricealert.repository.GoldPriceSnapshotStore;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Component
public class GoldPriceHistory {

    public static final int MAX_RECENT_LIMIT = 1000;

    private final GoldPriceSnapshotStore store;
    private final Object writeLock = new Object();

    public GoldPriceHistory(GoldPriceSnapshotStore store) {
        this.store = store;
    }

    public void add(GoldPriceSnapshot snapshot) {
        synchronized (writeLock) {
            store.save(snapshot);
        }
    }

    public boolean addIfPriceChanged(GoldPriceSnapshot snapshot) {
        synchronized (writeLock) {
            Optional<GoldPriceSnapshot> latest = latest();
            if (latest.isPresent() && samePrice(latest.get(), snapshot)) {
                return false;
            }
            store.save(snapshot);
            return true;
        }
    }

    public Optional<GoldPriceSnapshot> findSnapshotAtOrBefore(Instant target) {
        return store.findSnapshotAtOrBefore(target);
    }

    public Optional<GoldPriceSnapshot> latest() {
        List<GoldPriceSnapshot> recent = store.findRecentDesc(1);
        if (recent.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(recent.getFirst());
    }

    public List<GoldPriceSnapshot> getAll() {
        return store.findAllAsc();
    }

    public List<GoldPriceSnapshot> getRecent(int limit) {
        int safeLimit = Math.min(Math.max(0, limit), MAX_RECENT_LIMIT);
        if (safeLimit == 0) {
            return List.of();
        }
        List<GoldPriceSnapshot> recent = store.findRecentDesc(safeLimit);
        if (recent.isEmpty()) {
            return List.of();
        }
        return List.copyOf(recent);
    }

    public int cleanupOlderThan(Instant cutoff) {
        synchronized (writeLock) {
            return store.deleteOlderThan(cutoff);
        }
    }

    private static boolean samePrice(GoldPriceSnapshot left, GoldPriceSnapshot right) {
        if (left == null || right == null) {
            return false;
        }
        BigDecimal leftPrice = left.price();
        BigDecimal rightPrice = right.price();
        if (leftPrice == null || rightPrice == null) {
            return false;
        }
        return leftPrice.compareTo(rightPrice) == 0;
    }
}
