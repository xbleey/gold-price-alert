package com.xbleey.goldpricealert.controller;

import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import com.xbleey.goldpricealert.service.GoldPriceFetcher;
import com.xbleey.goldpricealert.service.GoldPriceHistory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
public class FetchPriceController {

    private final GoldPriceFetcher fetcher;
    private final GoldPriceHistory history;

    public FetchPriceController(GoldPriceFetcher fetcher, GoldPriceHistory history) {
        this.fetcher = fetcher;
        this.history = history;
    }

    @PostMapping("/price/fetch")
    public ResponseEntity<Map<String, Object>> triggerFetchPost() {
        return doTriggerFetch();
    }

    @GetMapping("/price")
    public ResponseEntity<Map<String, Object>> triggerFetch() {
        return doTriggerFetch();
    }

    @GetMapping("/history")
    public List<GoldPriceSnapshot> history(@RequestParam(name = "length", defaultValue = "100") int length) {
        if (length <= 0) {
            throw new IllegalArgumentException("length must be > 0");
        }
        int clamped = Math.min(length, GoldPriceHistory.MAX_RECENT_LIMIT);
        return history.getRecent(clamped);
    }

    private ResponseEntity<Map<String, Object>> doTriggerFetch() {
        Optional<GoldPriceSnapshot> snapshot = fetcher.fetchOnce();
        if (snapshot.isEmpty()) {
            return ApiResponses.error(HttpStatus.SERVICE_UNAVAILABLE, "failed", "failed to fetch gold price");
        }
        GoldPriceSnapshot value = snapshot.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("fetchedAt", value.fetchedAt() == null ? null : value.fetchedAt().toString());
        body.put("price", value.price());
        body.put("symbol", value.getSymbol());
        return ResponseEntity.ok(body);
    }
}
