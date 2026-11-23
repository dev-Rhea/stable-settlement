package com.payment.stablesettlement.domain.notification;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentNotificationRepository extends JpaRepository<PaymentNotification, Long> {

    boolean existsByPaymentReferenceAndEventTypeAndUserId(String paymentReference, String eventType, Long userId);

    List<PaymentNotification> findTop50ByUserIdOrderByCreatedAtDescIdDesc(Long userId);
}
