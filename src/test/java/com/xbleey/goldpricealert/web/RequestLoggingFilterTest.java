package com.xbleey.goldpricealert.web;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class RequestLoggingFilterTest {

    @Test
    void redactsSensitivePathsAndLogsHttpStatus() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(RequestLoggingFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            RequestLoggingFilter filter = new RequestLoggingFilter();
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/auth/login");
            request.setContentType(MediaType.APPLICATION_JSON_VALUE);
            request.setContent("{\"username\":\"admin\",\"password\":\"SuperSecret123!\"}".getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse response = new MockHttpServletResponse();

            filter.doFilter(request, response, (req, res) -> {
                req.getInputStream().readAllBytes();
                ((MockHttpServletResponse) res).setStatus(200);
            });

            String allLogs = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertThat(allLogs).doesNotContain("SuperSecret123!");
            assertThat(allLogs).contains("body=[REDACTED]");
            assertThat(allLogs).contains("status=200");
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void masksSensitiveFieldsInNonSensitivePathsAndQueryParams() {
        String body = RequestLoggingFilter.sanitizeBody(
                "{\"email\":\"a@b.com\",\"apiKey\":\"sk-12345\",\"password\":\"myPass\",\"nested\":\"ok\"}"
        );
        assertThat(body).doesNotContain("sk-12345", "myPass");
        assertThat(body).contains("\"email\":\"a@b.com\"");
        assertThat(body).contains("\"apiKey\":\"[REDACTED]\"");
        assertThat(body).contains("\"password\":\"[REDACTED]\"");

        String query = RequestLoggingFilter.sanitizeQuery("page=1&token=secret-token&password=abc");
        assertThat(query).doesNotContain("secret-token", "abc");
        assertThat(query).contains("page=1", "token=[REDACTED]", "password=[REDACTED]");
    }
}
