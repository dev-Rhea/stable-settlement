package com.payment.stablesettlement.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

class AdminSecurityConfigTest {

    @Test
    @DisplayName("bcrypt 해시는 그대로 받아들인다 ($2a/$2b/$2y)")
    void acceptsBcryptHashes() {
        String hash = new BCryptPasswordEncoder(4).encode("pw");
        assertThatCode(() -> AdminSecurityConfig.requireBcrypt(hash)).doesNotThrowAnyException();
        assertThatCode(() -> AdminSecurityConfig.requireBcrypt(hash.replaceFirst("^\\$2a", "\\$2y")))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("따옴표 없이 넣어 잘린 해시나 평문은 기동 시점에 거부한다 (조용히 항상 401 이 되는 것을 방지)")
    void rejectsTruncatedOrPlainValues() {
        assertThatThrownBy(() -> AdminSecurityConfig.requireBcrypt("$2a$14"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> AdminSecurityConfig.requireBcrypt("plain-password"))
                .isInstanceOf(IllegalStateException.class);
    }
}
