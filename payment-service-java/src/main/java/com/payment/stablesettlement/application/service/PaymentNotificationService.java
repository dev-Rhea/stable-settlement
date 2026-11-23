package com.payment.stablesettlement.application.service;

import com.payment.stablesettlement.domain.notification.PaymentNotification;
import com.payment.stablesettlement.domain.notification.PaymentNotificationRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * 결제 이벤트를 사용자 알림으로 남긴다. 결제 완료는 보낸 사람과 받는 사람 모두에게,
 * 나머지(접수·실패·타임아웃)는 보낸 사람에게만 남긴다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentNotificationService {

    private final PaymentNotificationRepository notificationRepository;
    private final Clock clock;

    public record PaymentEvent(String paymentReference, Long senderId, Long receiverId,
                               BigDecimal amount, String currency, String failureReason) {}

    /** @return 새로 남긴 알림 수(이미 남긴 건은 세지 않는다) */
    @Transactional
    public int record(PaymentEventType eventType, PaymentEvent event) {
        int created = 0;
        for (Recipient recipient : recipientsOf(eventType, event)) {
            if (save(event.paymentReference(), eventType, recipient)) {
                created++;
            }
        }
        return created;
    }

    @Transactional(readOnly = true)
    public List<PaymentNotification> recentNotifications(Long userId) {
        return notificationRepository.findTop50ByUserIdOrderByCreatedAtDescIdDesc(userId);
    }

    private boolean save(String paymentReference, PaymentEventType eventType, Recipient recipient) {
        if (notificationRepository.existsByPaymentReferenceAndEventTypeAndUserId(
                paymentReference, eventType.name(), recipient.userId())) {
            return false;
        }
        try {
            notificationRepository.saveAndFlush(new PaymentNotification(
                recipient.userId(), paymentReference, eventType.name(), recipient.message(), clock));
            return true;
        } catch (DataIntegrityViolationException e) {
            // 같은 이벤트가 동시에 두 번 처리된 경우 — 유니크 제약이 최종 방어선
            log.debug("Notification already recorded: reference={}, type={}, user={}",
                paymentReference, eventType, recipient.userId());
            return false;
        }
    }

    private record Recipient(Long userId, String message) {}

    private static List<Recipient> recipientsOf(PaymentEventType eventType, PaymentEvent event) {
        String money = event.amount().stripTrailingZeros().toPlainString() + " " + event.currency();
        List<Recipient> recipients = new ArrayList<>();
        switch (eventType) {
            case PAYMENT_PENDING -> recipients.add(new Recipient(event.senderId(),
                "결제 요청이 접수됐어요(" + money + "). PG 승인을 기다리는 중이에요."));
            case PAYMENT_COMPLETED -> {
                recipients.add(new Recipient(event.senderId(), money + " 결제가 완료됐어요."));
                recipients.add(new Recipient(event.receiverId(), money + "을(를) 받았어요."));
            }
            case PAYMENT_FAILED -> recipients.add(new Recipient(event.senderId(),
                money + " 결제가 실패했어요"
                    + (StringUtils.hasText(event.failureReason()) ? ": " + event.failureReason() : "")
                    + ". 가예약된 금액은 해제됐어요."));
            case PAYMENT_TIMEOUT -> recipients.add(new Recipient(event.senderId(),
                "PG 응답이 없어 " + money + " 결제가 취소됐어요. 가예약된 금액은 해제됐어요."));
        }
        return recipients;
    }
}
