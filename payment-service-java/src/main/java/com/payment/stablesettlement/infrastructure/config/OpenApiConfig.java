package com.payment.stablesettlement.infrastructure.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    private static final String BEARER_SCHEME = "bearerAuth";
    public static final String ADMIN_BASIC_SCHEME = "adminBasic";

    @Bean
    public OpenAPI openAPI() {
        return new OpenAPI()
                .info(new Info()
                        .title("Stable Settlement API")
                        .description("Stablecoin 기반 실시간 결제 및 정산 시스템. " +
                                "1. POST /api/v1/auth/token?userId=1 으로 토큰 발급 후 Authorize 버튼에 입력하세요. " +
                                "운영 API(대사 결과·LLM 분석·운영 알림)는 adminBasic 계정으로 조회합니다.")
                        .version("1.0.0"))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_SCHEME))
                .components(new Components()
                        .addSecuritySchemes(BEARER_SCHEME, new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT"))
                        .addSecuritySchemes(ADMIN_BASIC_SCHEME, new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("basic")
                                .description("운영 API(/api/v1/admin/**) 전용 운영자 계정")));
    }
}
