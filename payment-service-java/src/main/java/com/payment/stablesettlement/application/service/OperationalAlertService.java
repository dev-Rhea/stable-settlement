package com.payment.stablesettlement.application.service;

import com.payment.stablesettlement.domain.alert.OperationalAlert;
import com.payment.stablesettlement.domain.alert.OperationalAlertRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 대사 불일치를 운영 알림으로 남긴다. 테이블에 기록하고, 분류별 카운터
 * (reconciliation.mismatch.alerts)를 올려 모니터링에서 경보를 걸 수 있게 한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OperationalAlertService {

    private final OperationalAlertRepository alertRepository;
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    public record Mismatch(LocalDate reconciliationDate, String paymentReference, String status,
                           BigDecimal internalAmount, BigDecimal externalAmount, String currency) {}

    /** @return 새로 남겼으면 true, 이미 남긴 건이면 false */
    @Transactional
    public boolean record(Mismatch mismatch) {
        if (alertRepository.existsByReconciliationDateAndPaymentReferenceAndMismatchStatus(
                mismatch.reconciliationDate(), mismatch.paymentReference(), mismatch.status())) {
            return false;
        }
        try {
            alertRepository.saveAndFlush(new OperationalAlert(
                mismatch.reconciliationDate(), mismatch.paymentReference(), mismatch.status(),
                mismatch.internalAmount(), mismatch.externalAmount(), mismatch.currency(), clock));
        } catch (DataIntegrityViolationException e) {
            return false;
        }

        meterRegistry.counter("reconciliation.mismatch.alerts", "status", mismatch.status()).increment();
        log.warn("Reconciliation mismatch alert: date={}, reference={}, status={}, internal={}, external={}",
            mismatch.reconciliationDate(), mismatch.paymentReference(), mismatch.status(),
            mismatch.internalAmount(), mismatch.externalAmount());
        return true;
    }
}
