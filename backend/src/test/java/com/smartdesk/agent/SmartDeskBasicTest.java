package com.smartdesk.agent;

import com.smartdesk.agent.common.ApiResponse;
import com.smartdesk.agent.config.SmartDeskProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SmartDeskBasicTest {

    @Test
    void defaultPropertiesUseMockLlmAnd1024VectorDim() {
        SmartDeskProperties props = new SmartDeskProperties();
        assertThat(props.getLlm().isMockEnabled()).isTrue();
        assertThat(props.getRag().getEmbeddingDim()).isEqualTo(1024);
        assertThat(props.getRag().getRrfK()).isEqualTo(60);
    }

    @Test
    void apiResponseOkWrapsPayload() {
        ApiResponse<String> resp = ApiResponse.ok("ready");
        assertThat(resp.code()).isZero();
        assertThat(resp.data()).isEqualTo("ready");
        assertThat(resp.timestamp()).isPositive();
    }
}
