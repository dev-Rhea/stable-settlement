package com.payment.stablesettlement.domain.alert;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 대사 배치가 발견한 내부·외부 원장 불일치. 운영자가 확인해야 할 건으로 남긴다.
 * 같은 날짜·같은 결제·같은 분류는 한 번만 남는다(재실행·재전달 방어).
 */
@Entity
@Table(
    name = "operational_alert",
    uniqueConstraints = @UniqueConstraint(
        name = "uk_operational_alert",
        columnNames = {"reconciliation_date", "payment_reference", "mismatch_status"})
)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OperationalAlert {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "reconciliation_date", nullable = false)
    private LocalDate reconciliationDate;

    @Column(name = "payment_reference", nullable = false)
    private String paymentReference;

    @Column(name = "mismatch_status", nullable = false, length = 30)
    private String mismatchStatus;

    @Column(name = "internal_amount", precision = 20, scale = 2)
    private BigDecimal internalAmount;

    @Column(name = "external_amount", precision = 20, scale = 2)
    private BigDecimal externalAmount;

    @Column(length = 10)
    private String currency;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    public OperationalAlert(LocalDate reconciliationDate, String paymentReference, String mismatchStatus,
                            BigDecimal internalAmount, BigDecimal externalAmount, String currency, Clock clock) {
        this.reconciliationDate = reconciliationDate;
        this.paymentReference = paymentReference;
        this.mismatchStatus = mismatchStatus;
        this.internalAmount = internalAmount;
        this.externalAmount = externalAmount;
        this.currency = currency;
        this.createdAt = LocalDateTime.now(clock);
    }
}
