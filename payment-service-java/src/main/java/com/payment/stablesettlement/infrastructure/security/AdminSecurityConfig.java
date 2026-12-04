package com.payment.stablesettlement.infrastructure.security;

import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

/**
 * 운영 API(/api/v1/admin/**)는 일반 사용자 JWT 와 분리해 운영자 Basic Auth 로만 연다.
 * - 비밀번호는 bcrypt 해시로만 받는다. 해시가 설정되지 않으면 운영 API 전체를 막는다(fail-closed).
 * - 인증 전에 IP 별 요청 수를 제한한다(bcrypt 검증 비용을 이용한 무차별 대입·CPU 고갈 방지).
 */
@Configuration
public class AdminSecurityConfig {

    static final String ADMIN_PATHS = "/api/v1/admin/**";
    private static final String ADMIN_ROLE = "ADMIN";
    private static final Pattern BCRYPT = Pattern.compile("^\\$2[aby]?\\$\\d{2}\\$[./A-Za-z0-9]{53}$");

    @Bean
    @Order(1)
    public SecurityFilterChain adminSecurityFilterChain(
            HttpSecurity http,
            @Value("${admin.username:}") String username,
            @Value("${admin.password-hash:}") String passwordHash,
            @Value("${admin.rate-limit.requests-per-minute:30}") int requestsPerMinute) throws Exception {
        http
                .securityMatcher(ADMIN_PATHS)
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(basic -> basic.realmName("stable-settlement-admin"))
                .addFilterBefore(new AdminRateLimitFilter(requestsPerMinute), BasicAuthenticationFilter.class);

        if (username.isBlank() || passwordHash.isBlank()) {
            http.authorizeHttpRequests(auth -> auth.anyRequest().denyAll());
            return http.build();
        }

        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(new InMemoryUserDetailsManager(
                User.withUsername(username).password(requireBcrypt(passwordHash)).roles(ADMIN_ROLE).build()));
        provider.setPasswordEncoder(new BCryptPasswordEncoder());

        http
                .authenticationManager(new ProviderManager(provider))
                .authorizeHttpRequests(auth -> auth.anyRequest().hasRole(ADMIN_ROLE));
        return http.build();
    }

    /**
     * .env 에 따옴표 없이 넣어 '$' 뒤가 변수로 해석되면 해시가 잘린다. 그러면 모든 로그인이 조용히 401 이 되므로
     * 기동 시점에 바로 실패시킨다.
     */
    static String requireBcrypt(String passwordHash) {
        if (!BCRYPT.matcher(passwordHash).matches()) {
            throw new IllegalStateException(
                    "admin.password-hash is not a bcrypt hash (wrap it in single quotes in the .env file)");
        }
        return passwordHash;
    }
}
