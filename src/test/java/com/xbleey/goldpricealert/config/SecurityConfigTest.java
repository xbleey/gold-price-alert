package com.xbleey.goldpricealert.config;

import com.xbleey.goldpricealert.web.BearerTokenAuthenticationFilter;
import org.junit.jupiter.api.Test;
import org.springframework.stereotype.Component;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityConfigTest {

    @Test
    void bearerTokenFilterIsNotSpringComponentToAvoidDoubleServletRegistration() {
        assertThat(BearerTokenAuthenticationFilter.class.isAnnotationPresent(Component.class)).isFalse();
    }
}
