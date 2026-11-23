package com.payment.stablesettlement.infrastructure.kafka;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payment.stablesettlement.application.exception.InvalidEventException;
import com.payment.stablesettlement.application.service.OperationalAlertService;
import com.payment.stablesettlement.application.service.OperationalAlertService.Mismatch;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import lombok.RequiredArgsConstructor;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

/**
 * 대사 배치가 발행한 불일치 이벤트(RECONCILIATION_MISMATCH_DETECTED)를 구독해 운영 알림으로 남긴다.
 */
@Component
@RequiredArgsConstructor
public class ReconciliationMismatchConsumer {

    static final String GROUP_ID = "payment-ops-alert-group";

    private final OperationalAlertService alertService;
    private final ObjectMapper objectMapper;

    @KafkaListener(topics = "${reconciliation.events.topic:reconciliation-events}", groupId = GROUP_ID)
    public void consume(@Payload String payload) {
        alertService.record(parse(payload));
    }

    private Mismatch parse(String payload) {
        JsonNode node;
        try {
            node = objectMapper.readTree(payload);
        } catch (Exception e) {
            throw new InvalidEventException("대사 불일치 이벤트를 해석할 수 없습니다.", e);
        }
        String reference = text(node, "paymentReference");
        String status = text(node, "status");
        String date = text(node, "reconciliationDate");
        if (reference == null || status == null || date == null) {
            throw new InvalidEventException("대사 불일치 이벤트에 필수 값이 없습니다.");
        }
        try {
            return new Mismatch(LocalDate.parse(date), reference, status,
                decimal(node, "internalAmount"), decimal(node, "externalAmount"), text(node, "currency"));
        } catch (DateTimeParseException e) {
            throw new InvalidEventException("대사 날짜 형식이 올바르지 않습니다: " + date, e);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() || value.asText().isBlank() ? null : value.asText();
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isNumber() ? new BigDecimal(value.asText()) : null;
    }
}
