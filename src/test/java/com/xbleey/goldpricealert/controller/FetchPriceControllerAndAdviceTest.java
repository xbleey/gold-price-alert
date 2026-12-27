package com.xbleey.goldpricealert.controller;

import com.xbleey.goldpricealert.service.GoldPriceFetcher;
import com.xbleey.goldpricealert.service.GoldPriceHistory;
import com.xbleey.goldpricealert.service.GoldThresholdStore;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FetchPriceControllerAndAdviceTest {

    @Test
    void priceFetchFailureReturns503AndHistoryClampsMaxLimitAndRejectsNonPositive() throws Exception {
        GoldPriceFetcher fetcher = mock(GoldPriceFetcher.class);
        GoldPriceHistory history = mock(GoldPriceHistory.class);
        GoldThresholdStore thresholdStore = mock(GoldThresholdStore.class);
        when(fetcher.fetchOnce()).thenReturn(Optional.empty());
        when(history.getRecent(GoldPriceHistory.MAX_RECENT_LIMIT)).thenReturn(List.of());
        when(thresholdStore.setThreshold(BigDecimal.ZERO))
                .thenThrow(new IllegalArgumentException("threshold must be > 0"));

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(
                        new FetchPriceController(fetcher, history),
                        new GoldThresholdController(thresholdStore)
                )
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mockMvc.perform(post("/price/fetch"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("failed"));

        mockMvc.perform(get("/history").param("length", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("bad_request"));

        mockMvc.perform(get("/history").param("length", "999999"))
                .andExpect(status().isOk());
        verify(history).getRecent(GoldPriceHistory.MAX_RECENT_LIMIT);

        mockMvc.perform(post("/threshold").param("value", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("bad_request"))
                .andExpect(jsonPath("$.message").value("threshold must be > 0"));
    }
}
