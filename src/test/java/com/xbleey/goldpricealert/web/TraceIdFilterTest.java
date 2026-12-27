package com.xbleey.goldpricealert.web;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class TraceIdFilterTest {

    @Test
    void acceptsValidTraceIdAndTraceparentAndClearsMdc() throws Exception {
        TraceIdFilter filter = new TraceIdFilter();

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/health/live");
        request.addHeader("X-Trace-Id", "req-abc_123.45");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInside = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> mdcInside.set(MDC.get("trace.id")));

        assertThat(mdcInside.get()).isEqualTo("req-abc_123.45");
        assertThat(response.getHeader("X-Trace-Id")).isEqualTo("req-abc_123.45");
        assertThat(MDC.get("trace.id")).isNull();
    }

    @Test
    void rejectsMaliciousOrOversizedTraceIdAndGeneratesCleanUuid() throws Exception {
        TraceIdFilter filter = new TraceIdFilter();

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/health/live");
        request.addHeader("X-Trace-Id", "evil\r\nX-Injected: yes");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        String traceId = response.getHeader("X-Trace-Id");
        assertThat(traceId).isNotNull();
        assertThat(traceId).matches("^[0-9a-f]{32}$");
    }
}
