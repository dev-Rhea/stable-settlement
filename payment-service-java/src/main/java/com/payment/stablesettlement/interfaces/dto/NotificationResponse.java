package com.payment.stablesettlement.interfaces.dto;

import com.payment.stablesettlement.domain.notification.PaymentNotification;
import java.time.LocalDateTime;

public record NotificationResponse(
    Long id,
    String paymentReference,
    String eventType,
    String message,
    LocalDateTime createdAt
) {
    public static NotificationResponse from(PaymentNotification notification) {
        return new NotificationResponse(notification.getId(), notification.getPaymentReference(),
            notification.getEventType(), notification.getMessage(), notification.getCreatedAt());
    }
}
