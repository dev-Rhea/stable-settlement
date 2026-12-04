package payment.mockpg.service;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import payment.mockpg.config.MockProperties;
import payment.mockpg.domain.PgTransaction;
import payment.mockpg.domain.PgTransactionStatus;
import payment.mockpg.dto.PgApprovalRequest;
import payment.mockpg.dto.PgStatusResponse;
import payment.mockpg.store.PgTransactionStore;

@Slf4j
@Service
@RequiredArgsConstructor
public class PgApprovalService {

    private final PgTransactionStore transactionStore;
    private final PgCallbackSender pgCallbackSender;
    private final ScheduledExecutorService pgCallbackScheduler;
    private final MockProperties properties;
    private final PgRandom random;

    public String approve(PgApprovalRequest request) {
        String pgTransactionId = "PGTX-" + UUID.randomUUID();
        PgTransaction transaction = new PgTransaction(
            pgTransactionId, request.paymentReference(), request.amount(),
            request.currency(), Instant.now()
        );

        transactionStore.save(transaction);

        long delayMs = randomDelayMs();
        pgCallbackScheduler.schedule(() -> runLogged("decision", pgTransactionId,
            () -> decideAndCallback(pgTransactionId)), delayMs, TimeUnit.MILLISECONDS);

        log.info("PG approval requested: pgTransactionID = {}, paymentReference = {}, delayMs = {}", pgTransactionId, request.paymentReference(), delayMs);

        return pgTransactionId;
    }

    public Optional<PgStatusResponse> findStatus(String pgTransactionId) {
        return transactionStore.find(pgTransactionId)
            .map(transaction -> new PgStatusResponse(
                transaction.getPgTransactionId(),
                transaction.getPaymentReference(),
                transaction.getStatus()));
    }

    private long randomDelayMs() {
        long min = properties.getApprovalDelay().getMinMs();
        long max = properties.getApprovalDelay().getMaxMs();
        if(min >= max) {
            return min;
        }

        return random.nextLong(min, max);
    }

    private void decideAndCallback(String pgTransactionId) {
        transactionStore.find(pgTransactionId).ifPresent(transaction -> {
            boolean approved = random.nextDouble() < properties.getApprovalProbability();
            PgTransactionStatus decision = approved ? PgTransactionStatus.APPROVED : PgTransactionStatus.REJECTED;
            transaction.decide(decision);
            // 콜백보다 먼저 기록해야, 콜백을 받은 결제 서비스의 재조회·대사가 결정된 상태를 본다.
            transactionStore.saveDecision(transaction);

            MockProperties.Callback callback = properties.getCallback();
            if (random.nextDouble() < callback.getDropProbability()) {
                log.warn("Simulating lost callback: pgTransactionId = {}, decision = {}", pgTransactionId, decision);
                return;
            }

            pgCallbackSender.sendCallback(transaction, approved);

            if (random.nextDouble() < callback.getDuplicateProbability()) {
                log.warn("Simulating duplicate callback: pgTransactionId = {}, delayMs = {}",
                    pgTransactionId, callback.getDuplicateDelayMs());
                pgCallbackScheduler.schedule(() -> runLogged("duplicate callback", pgTransactionId,
                        () -> pgCallbackSender.sendCallback(transaction, approved)),
                    callback.getDuplicateDelayMs(), TimeUnit.MILLISECONDS);
            }
        });
    }

    /**
     * 예약 작업의 예외는 ScheduledFuture 에 담긴 채 아무도 꺼내지 않아 로그 없이 사라진다.
     * 원장 DB 장애 등으로 결정을 기록하지 못하면 거래는 RECEIVED 로 남고, 결제 서비스의 PENDING 재조회가
     * 타임아웃으로 정리한다. 원인 추적을 위해 여기서 남긴다.
     */
    private void runLogged(String task, String pgTransactionId, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.error("PG scheduled {} failed: pgTransactionId = {}", task, pgTransactionId, e);
        }
    }
}
