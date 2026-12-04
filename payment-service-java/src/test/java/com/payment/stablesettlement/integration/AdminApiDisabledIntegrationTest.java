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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** 운영자 비밀번호 해시를 설정하지 않으면 운영 API 는 어떤 자격 증명으로도 열리지 않는다 (fail-closed). */
@SpringBootTest(properties = {"admin.username=demo", "admin.password-hash="})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminApiDisabledIntegrationTest extends TestContainerConfig {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("해시가 없으면 Basic Auth 를 보내도 운영 API 가 막힌다")
    void adminApiIsClosedWithoutPasswordHash() throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString("demo:".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(get("/api/v1/admin/alerts").header(HttpHeaders.AUTHORIZATION, basic))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/admin/alerts").header(HttpHeaders.AUTHORIZATION, TestJwtHelper.bearerToken(1L)))
                .andExpect(status().isUnauthorized());
    }
}
