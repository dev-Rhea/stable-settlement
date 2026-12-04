package com.payment.stablesettlement.interfaces.dto.admin;

import com.payment.stablesettlement.domain.alert.OperationalAlert;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;

public record OperationalAlertResponse(
        Long id,
        LocalDate reconciliationDate,
        String paymentReference,
        String mismatchStatus,
        BigDecimal internalAmount,
        BigDecimal externalAmount,
        String currency,
        OffsetDateTime createdAt
) {
    public static OperationalAlertResponse from(OperationalAlert alert) {
        return new OperationalAlertResponse(
                alert.getId(),
                alert.getReconciliationDate(),
                alert.getPaymentReference(),
                alert.getMismatchStatus(),
                alert.getInternalAmount(),
                alert.getExternalAmount(),
                alert.getCurrency(),
                UtcTimes.fromSystemZone(alert.getCreatedAt()));
    }
}
