package com.payment.stablesettlement.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payment.stablesettlement.application.service.PgClient;
import com.payment.stablesettlement.domain.hold.BalanceHold;
import com.payment.stablesettlement.domain.hold.BalanceHoldRepository;
import com.payment.stablesettlement.domain.hold.HoldStatus;
import com.payment.stablesettlement.domain.payment.Payment;
import com.payment.stablesettlement.domain.payment.PaymentRepository;
import com.payment.stablesettlement.domain.payment.PaymentStatus;
import com.payment.stablesettlement.domain.user.UserBalance;
import com.payment.stablesettlement.domain.user.UserBalanceRepository;
import com.payment.stablesettlement.interfaces.dto.PaymentRequest;
import com.payment.stablesettlement.interfaces.dto.pg.PgCallbackRequest;
import com.payment.stablesettlement.interfaces.dto.pg.PgResult;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 잔액이 부족해지는 경합 상황에서 동시 결제·동시 콜백이 잔액을 어긋나게 하지 않는지 검증한다.
 *
 * <p>기존 동시성 테스트는 잔액이 넉넉해 초과 결제 여부를 확인하지 못했다. 여기서는 잔액보다 많은
 * 요청을 한꺼번에 보내 가예약이 잔액을 넘지 않는지, 이어서 승인·거절·중복 콜백을 동시에 보내도
 * 최종 잔액과 두 계정 합계가 정확히 맞는지 확인한다. 레이트 리밋은 측정 대상이 아니므로 크게 둔다.
 */
@SpringBootTest(properties = {
    "rate-limit.capacity=1000",
    "rate-limit.refill-tokens=1000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(PaymentConcurrencyIntegrationTest.StubPgClientConfig.class)
class PaymentConcurrencyIntegrationTest extends TestContainerConfig {

    private static final Logger log = LoggerFactory.getLogger(PaymentConcurrencyIntegrationTest.class);

    private static final long SENDER = 1L;
    private static final long RECEIVER = 2L;
    private static final BigDecimal SENDER_BALANCE = new BigDecimal("1000.00");
    private static final BigDecimal RECEIVER_BALANCE = new BigDecimal("5000.00");
    private static final BigDecimal AMOUNT = new BigDecimal("100.00");
    private static final int REQUESTS = 50;
    private static final int AFFORDABLE = 10; // 1000 / 100

    @TestConfiguration
    static class StubPgClientConfig {

        @Bean
        @Primary
        PgClient stubPgClient() {
            return new PgClient() {
                @Override
                public String requestApproval(String paymentReference, BigDecimal amount, String currency) {
                    return "PGTX-" + paymentReference;
                }

                @Override
                public Optional<PgResult> queryResult(String pgTransactionId) {
                    return Optional.empty();
                }
            };
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserBalanceRepository userBalanceRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private BalanceHoldRepository balanceHoldRepository;

    @Autowired
    private RedissonClient redissonClient;

    @BeforeEach
    void setUp() {
        redissonClient.getKeys().deleteByPattern("rate-limit:*");
        paymentRepository.deleteAll();
        balanceHoldRepository.deleteAll();
        userBalanceRepository.deleteAll();

        userBalanceRepository.save(new UserBalance(SENDER, SENDER_BALANCE, "USDT"));
        userBalanceRepository.save(new UserBalance(RECEIVER, RECEIVER_BALANCE, "USDT"));
    }

    @Test
    @DisplayName("잔액보다 많은 동시 결제 요청은 잔액만큼만 가예약된다")
    void concurrentPaymentsNeverHoldMoreThanBalance() throws Exception {
        List<String> accepted = requestPaymentsConcurrently("OVER");

        UserBalance sender = balanceOf(SENDER);
        assertThat(accepted).hasSize(AFFORDABLE);
        assertThat(sender.getBalance()).isEqualByComparingTo(SENDER_BALANCE);
        assertThat(sender.getHeldAmount()).isEqualByComparingTo(SENDER_BALANCE);
        assertThat(sender.getAvailableBalance()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(paymentsIn(PaymentStatus.PENDING)).hasSize(AFFORDABLE);
        assertThat(holdsIn(HoldStatus.HELD)).hasSize(AFFORDABLE);
    }

    @Test
    @DisplayName("승인·거절·중복 콜백이 동시에 와도 최종 잔액과 두 계정 합계가 맞는다")
    void concurrentCallbacksSettleExactly() throws Exception {
        List<String> accepted = requestPaymentsConcurrently("CB");
        assertThat(accepted).hasSize(AFFORDABLE);

        // 절반은 승인, 절반은 거절. 모든 콜백을 두 번씩 동시에 보낸다(PG 중복 콜백 재현).
        List<String> approved = accepted.subList(0, AFFORDABLE / 2);
        List<String> rejected = accepted.subList(AFFORDABLE / 2, AFFORDABLE);
        List<Callable<Integer>> callbacks = new ArrayList<>();
        for (int copy = 0; copy < 2; copy++) {
            approved.forEach(ref -> callbacks.add(() -> sendCallback(ref, PgResult.APPROVED)));
            rejected.forEach(ref -> callbacks.add(() -> sendCallback(ref, PgResult.REJECTED)));
        }
        Map<Integer, Long> callbackStatuses = countByStatus(runConcurrently(callbacks));
        log.info("[concurrency] callbacks={} statuses={}", callbacks.size(), callbackStatuses);

        BigDecimal moved = AMOUNT.multiply(BigDecimal.valueOf(approved.size()));
        UserBalance sender = balanceOf(SENDER);
        UserBalance receiver = balanceOf(RECEIVER);

        assertThat(sender.getBalance()).isEqualByComparingTo(SENDER_BALANCE.subtract(moved));
        assertThat(sender.getHeldAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(receiver.getBalance()).isEqualByComparingTo(RECEIVER_BALANCE.add(moved));
        assertThat(sender.getBalance().add(receiver.getBalance()))
            .isEqualByComparingTo(SENDER_BALANCE.add(RECEIVER_BALANCE));

        assertThat(paymentsIn(PaymentStatus.COMPLETED)).hasSize(approved.size());
        assertThat(paymentsIn(PaymentStatus.FAILED)).hasSize(rejected.size());
        assertThat(holdsIn(HoldStatus.CAPTURED)).hasSize(approved.size());
        assertThat(holdsIn(HoldStatus.RELEASED)).hasSize(rejected.size());
        assertThat(holdsIn(HoldStatus.HELD)).isEmpty();
    }

    /** 잔액보다 많은 결제를 동시에 요청하고, 202로 접수된 결제 참조 목록을 돌려준다. */
    private List<String> requestPaymentsConcurrently(String prefix) throws Exception {
        List<String> references = IntStream.range(0, REQUESTS)
            .mapToObj(i -> "PAY-" + prefix + "-" + i)
            .toList();
        List<Callable<Integer>> requests = references.stream()
            .<Callable<Integer>>map(ref -> () -> requestPayment(ref))
            .toList();

        long started = System.nanoTime();
        List<Integer> statuses = runConcurrently(requests);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        log.info("[concurrency] requests={} elapsedMs={} statuses={}", REQUESTS, elapsedMs, countByStatus(statuses));

        List<String> accepted = new ArrayList<>();
        for (int i = 0; i < references.size(); i++) {
            if (statuses.get(i) == 202) {
                accepted.add(references.get(i));
            }
        }
        return accepted;
    }

    private int requestPayment(String reference) throws Exception {
        PaymentRequest request = new PaymentRequest(reference, SENDER, RECEIVER, AMOUNT, "USDT");
        return mockMvc.perform(post("/api/v1/payments")
                .header("Authorization", TestJwtHelper.bearerToken(SENDER))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
            .andReturn().getResponse().getStatus();
    }

    private int sendCallback(String reference, PgResult result) throws Exception {
        PgCallbackRequest callback = new PgCallbackRequest("PGTX-" + reference, result,
            result == PgResult.REJECTED ? "card declined" : null);
        return mockMvc.perform(post("/internal/pg-callback")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(callback)))
            .andReturn().getResponse().getStatus();
    }

    /** 모든 작업을 한 시점에 동시에 출발시키고, 입력 순서대로 결과를 돌려준다. */
    private static List<Integer> runConcurrently(List<Callable<Integer>> tasks) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> task : tasks) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return task.call();
                }));
            }
            ready.await();
            start.countDown();

            List<Integer> results = new ArrayList<>();
            for (Future<Integer> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private static Map<Integer, Long> countByStatus(List<Integer> statuses) {
        return statuses.stream().collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
    }

    private UserBalance balanceOf(long userId) {
        return userBalanceRepository.findByUserId(userId).orElseThrow();
    }

    private List<Payment> paymentsIn(PaymentStatus status) {
        return paymentRepository.findAll().stream().filter(p -> p.getStatus() == status).toList();
    }

    private List<BalanceHold> holdsIn(HoldStatus status) {
        return balanceHoldRepository.findAll().stream().filter(h -> h.getStatus() == status).toList();
    }
}
