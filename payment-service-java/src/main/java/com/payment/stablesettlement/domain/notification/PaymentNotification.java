package com.payment.stablesettlement.domain.notification;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Clock;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 결제 이벤트로 사용자에게 남기는 알림. 같은 결제의 같은 사건은 사용자마다 한 번만 남는다
 * (Kafka at-least-once 재전달 방어: payment_reference + event_type + user_id 유니크).
 */
@Entity
@Table(
    name = "payment_notification",
    uniqueConstraints = @UniqueConstraint(
        name = "uk_payment_notification",
        columnNames = {"payment_reference", "event_type", "user_id"}),
    indexes = @Index(name = "idx_payment_notification_user", columnList = "user_id, created_at")
)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentNotification {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "payment_reference", nullable = false)
    private String paymentReference;

    @Column(name = "event_type", nullable = false, length = 40)
    private String eventType;

    @Column(nullable = false, length = 500)
    private String message;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    public PaymentNotification(Long userId, String paymentReference, String eventType, String message,
                               Clock clock) {
        this.userId = userId;
        this.paymentReference = paymentReference;
        this.eventType = eventType;
        this.message = message;
        this.createdAt = LocalDateTime.now(clock);
    }
}
