package com.payment.stablesettlement.integration;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 운영에서는 Caddy 가 TLS 를 끝내고 HTTP 로 전달한다. X-Forwarded-* 를 따르지 않으면
 * Swagger 의 서버 주소가 http:// 가 되어, https 페이지에서 "Try it out" 이 혼합 콘텐츠로 차단된다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OpenApiBehindProxyIntegrationTest extends TestContainerConfig {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("리버스 프록시가 https 로 받은 요청이면 OpenAPI 서버 주소도 https 다")
    void serverUrlFollowsForwardedProto() throws Exception {
        mockMvc.perform(get("/v3/api-docs")
                        .header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Host", "demo.example.test")
                        .header("X-Forwarded-Port", "443"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.servers[0].url").value("https://demo.example.test"));
    }
}
