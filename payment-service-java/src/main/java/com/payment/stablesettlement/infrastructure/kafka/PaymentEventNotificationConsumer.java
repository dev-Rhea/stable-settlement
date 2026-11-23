package com.payment.stablesettlement.infrastructure.kafka;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payment.stablesettlement.application.exception.InvalidEventException;
import com.payment.stablesettlement.application.service.PaymentEventType;
import com.payment.stablesettlement.application.service.PaymentNotificationService;
import com.payment.stablesettlement.application.service.PaymentNotificationService.PaymentEvent;
import com.payment.stablesettlement.infrastructure.config.KafkaProducerConfig;
import java.math.BigDecimal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

/**
 * Outbox가 발행한 결제 이벤트(payment-events)를 구독해 사용자 알림으로 남긴다.
 * 정산 컨슈머(Python)와 다른 컨슈머 그룹이므로 같은 이벤트를 각자 받는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentEventNotificationConsumer {

    static final String GROUP_ID = "payment-notification-group";

    private final PaymentNotificationService notificationService;
    private final ObjectMapper objectMapper;

    @KafkaListener(topics = KafkaProducerConfig.PAYMENT_EVENTS_TOPIC, groupId = GROUP_ID)
    public void consume(@Payload String payload,
                        @Header(name = "event-type", required = false) byte[] eventTypeHeader,
                        @Header(name = KafkaHeaders.RECEIVED_KEY, required = false) String key) {
        PaymentEventType eventType = parseEventType(eventTypeHeader, key);
        PaymentEvent event = parsePayload(payload, key);

        int created = notificationService.record(eventType, event);
        log.info("Payment notification recorded: reference={}, type={}, created={}",
            event.paymentReference(), eventType, created);
    }

    private static PaymentEventType parseEventType(byte[] header, String key) {
        if (header == null) {
            throw new InvalidEventException("결제 이벤트에 event-type 헤더가 없습니다: key=" + key);
        }
        String value = new String(header, java.nio.charset.StandardCharsets.UTF_8);
        try {
            return PaymentEventType.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw new InvalidEventException("알 수 없는 결제 이벤트 종류입니다: " + value, e);
        }
    }

    private PaymentEvent parsePayload(String payload, String key) {
        JsonNode node;
        try {
            node = objectMapper.readTree(payload);
        } catch (Exception e) {
            throw new InvalidEventException("결제 이벤트를 해석할 수 없습니다: key=" + key, e);
        }
        String reference = text(node, "paymentReference");
        Long senderId = number(node, "senderId");
        Long receiverId = number(node, "receiverId");
        JsonNode amount = node.get("amount");
        String currency = text(node, "currency");
        if (reference == null || senderId == null || receiverId == null || amount == null
            || !amount.isNumber() || currency == null) {
            throw new InvalidEventException("결제 이벤트에 필수 값이 없습니다: key=" + key);
        }
        return new PaymentEvent(reference, senderId, receiverId, new BigDecimal(amount.asText()), currency,
            text(node, "failureReason"));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() || value.asText().isBlank() ? null : value.asText();
    }

    private static Long number(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.canConvertToLong() ? value.asLong() : null;
    }
}
