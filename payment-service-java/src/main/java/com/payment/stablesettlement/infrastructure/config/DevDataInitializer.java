package com.payment.stablesettlement.infrastructure.config;

import com.payment.stablesettlement.domain.user.UserBalance;
import com.payment.stablesettlement.domain.user.UserBalanceRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

@Profile("dev")
@Component
@RequiredArgsConstructor
public class DevDataInitializer implements ApplicationRunner {

    private final UserBalanceRepository userBalanceRepository;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        seedUser(1L, new BigDecimal("1000.00"));
        seedUser(2L, new BigDecimal("5000.00"));
    }

    private void seedUser(Long userId, BigDecimal balance) {
        if (userBalanceRepository.findByUserId(userId).isEmpty()) {
            userBalanceRepository.save(new UserBalance(userId, balance, "USDT"));
        }
    }
}
