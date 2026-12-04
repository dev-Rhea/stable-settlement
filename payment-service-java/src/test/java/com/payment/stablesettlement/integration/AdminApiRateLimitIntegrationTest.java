package com.payment.stablesettlement.integration;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 운영 API 의 Basic Auth 는 요청마다 bcrypt 를 계산한다. 인증 전에 IP 별 요청 수를 제한해
 * 무차별 대입과 CPU 고갈로 결제 API 가 느려지는 것을 막는다.
 */
@SpringBootTest(properties = "admin.rate-limit.requests-per-minute=3")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminApiRateLimitIntegrationTest extends TestContainerConfig {

    @DynamicPropertySource
    static void adminCredentials(DynamicPropertyRegistry registry) {
        registry.add("admin.username", () -> "ops");
        registry.add("admin.password-hash", () -> new BCryptPasswordEncoder(4).encode("secret"));
    }

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("같은 IP 에서 분당 한도를 넘으면 인증을 시도하기 전에 429 로 거절한다")
    void rejectsAfterLimitBeforeAuthentication() throws Exception {
        String wrong = "Basic " + Base64.getEncoder().encodeToString("ops:wrong".getBytes(StandardCharsets.UTF_8));
        String right = "Basic " + Base64.getEncoder().encodeToString("ops:secret".getBytes(StandardCharsets.UTF_8));

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/v1/admin/alerts").header(HttpHeaders.AUTHORIZATION, wrong)
                            .header("X-Forwarded-For", "203.0.113.7"))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(get("/api/v1/admin/alerts").header(HttpHeaders.AUTHORIZATION, right)
                        .header("X-Forwarded-For", "203.0.113.7"))
                .andExpect(status().isTooManyRequests());

        // 다른 IP 는 영향을 받지 않는다.
        mockMvc.perform(get("/api/v1/admin/alerts").header(HttpHeaders.AUTHORIZATION, right)
                        .header("X-Forwarded-For", "198.51.100.9"))
                .andExpect(status().isOk());
    }
}
