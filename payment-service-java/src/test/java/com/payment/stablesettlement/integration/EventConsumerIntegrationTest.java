package com.payment.stablesettlement.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.payment.stablesettlement.domain.alert.OperationalAlert;
import com.payment.stablesettlement.domain.alert.OperationalAlertRepository;
import com.payment.stablesettlement.domain.notification.PaymentNotification;
import com.payment.stablesettlement.domain.notification.PaymentNotificationRepository;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 결제 이벤트(payment-events)와 대사 불일치 이벤트(reconciliation-events)를 실제 Kafka에서
 * 구독해 사용자 알림·운영 알림으로 남기는지 검증한다. 이전에는 두 토픽 모두 이를 구독하는 쪽이
 * 없었다(결제 이벤트는 Python 정산 컨슈머가 COMPLETED만 처리).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EventConsumerIntegrationTest extends TestContainerConfig {

    private static final Duration WAIT = Duration.ofSeconds(20);

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private PaymentNotificationRepository notificationRepository;

    @Autowired
    private OperationalAlertRepository alertRepository;

    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        notificationRepository.deleteAll();
        alertRepository.deleteAll();
    }

    @Test
    @DisplayName("결제 완료 이벤트는 보낸 사람과 받는 사람에게 알림을 남기고, 중복 전달돼도 한 번만 남긴다")
    void completedPaymentNotifiesBothSidesOnce() throws Exception {
        String payload = paymentPayload("PAY-NOTI-1", "COMPLETED", "");

        publishPaymentEvent("PAY-NOTI-1", "PAYMENT_COMPLETED", payload);
        publishPaymentEvent("PAY-NOTI-1", "PAYMENT_COMPLETED", payload); // at-least-once 재전달

        await().atMost(WAIT).untilAsserted(() ->
            assertThat(notificationsOf("PAY-NOTI-1")).extracting(PaymentNotification::getUserId)
                .containsExactlyInAnyOrder(1L, 2L));
        Thread.sleep(1_000); // 두 번째 메시지까지 처리될 시간을 둔다
        assertThat(notificationsOf("PAY-NOTI-1")).hasSize(2);
    }

    @Test
    @DisplayName("결제 실패 이벤트는 보낸 사람에게만 실패 사유와 함께 알린다")
    void failedPaymentNotifiesSenderWithReason() {
        publishPaymentEvent("PAY-NOTI-2", "PAYMENT_FAILED", paymentPayload("PAY-NOTI-2", "FAILED", "card declined"));

        await().atMost(WAIT).untilAsserted(() -> {
            List<PaymentNotification> notifications = notificationsOf("PAY-NOTI-2");
            assertThat(notifications).singleElement().satisfies(n -> {
                assertThat(n.getUserId()).isEqualTo(1L);
                assertThat(n.getMessage()).contains("card declined");
            });
        });
    }

    @Test
    @DisplayName("해석할 수 없는 결제 이벤트는 건너뛰고 뒤 메시지를 처리한다")
    void malformedPaymentEventIsSkipped() {
        publishPaymentEvent("PAY-BAD", "PAYMENT_COMPLETED", "not-json");
        publishPaymentEvent("PAY-NOTI-3", "PAYMENT_PENDING", paymentPayload("PAY-NOTI-3", "PENDING", ""));

        await().atMost(WAIT).untilAsserted(() -> assertThat(notificationsOf("PAY-NOTI-3")).hasSize(1));
        assertThat(notificationsOf("PAY-BAD")).isEmpty();
    }

    @Test
    @DisplayName("본인 알림만 조회된다")
    void listsOnlyOwnNotifications() throws Exception {
        publishPaymentEvent("PAY-NOTI-4", "PAYMENT_COMPLETED", paymentPayload("PAY-NOTI-4", "COMPLETED", ""));
        await().atMost(WAIT).untilAsserted(() -> assertThat(notificationsOf("PAY-NOTI-4")).hasSize(2));

        mockMvc.perform(get("/api/v1/notifications").header("Authorization", TestJwtHelper.bearerToken(2L)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.length()").value(1))
            .andExpect(jsonPath("$.data[0].paymentReference").value("PAY-NOTI-4"))
            .andExpect(jsonPath("$.data[0].eventType").value("PAYMENT_COMPLETED"));
    }

    @Test
    @DisplayName("대사 불일치 이벤트를 운영 알림으로 남기고, 같은 건이 다시 와도 한 번만 남긴다")
    void reconciliationMismatchBecomesOperationalAlertOnce() throws Exception {
        String payload = """
            {"eventType":"RECONCILIATION_MISMATCH_DETECTED","reconciliationDate":"2026-11-21",
             "paymentReference":"PAY-RECON-1","status":"EXTERNAL_ONLY",
             "internalAmount":null,"externalAmount":100.00,"currency":"USDT"}
            """;

        publishReconciliationEvent("PAY-RECON-1", payload);
        publishReconciliationEvent("PAY-RECON-1", payload);

        await().atMost(WAIT).untilAsserted(() -> assertThat(alertRepository.findAll())
            .singleElement().satisfies(alert -> {
                assertThat(alert.getPaymentReference()).isEqualTo("PAY-RECON-1");
                assertThat(alert.getMismatchStatus()).isEqualTo("EXTERNAL_ONLY");
            }));
        Thread.sleep(1_000);
        assertThat(alertRepository.findAll()).hasSize(1);
    }

    private void publishPaymentEvent(String key, String eventType, String payload) {
        ProducerRecord<String, String> record = new ProducerRecord<>("payment-events", key, payload);
        record.headers().add("event-type", eventType.getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(record).join();
    }

    private void publishReconciliationEvent(String key, String payload) {
        ProducerRecord<String, String> record = new ProducerRecord<>("reconciliation-events", key, payload);
        record.headers().add("event-type", "RECONCILIATION_MISMATCH_DETECTED".getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(record).join();
    }

    private static String paymentPayload(String reference, String status, String failureReason) {
        return """
            {"paymentReference":"%s","senderId":1,"receiverId":2,"amount":100.00,"currency":"USDT",
             "status":"%s","pgTransactionId":"PGTX-%s","failureReason":"%s","transactionSignature":""}
            """.formatted(reference, status, reference, failureReason);
    }

    private List<PaymentNotification> notificationsOf(String reference) {
        return notificationRepository.findAll().stream()
            .filter(n -> n.getPaymentReference().equals(reference))
            .toList();
    }

    @SuppressWarnings("unused")
    private List<OperationalAlert> alerts() {
        return alertRepository.findAll();
    }
}
