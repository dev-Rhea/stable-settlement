package payment.mockpg.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import payment.mockpg.config.MockProperties;
import payment.mockpg.domain.PgTransaction;
import payment.mockpg.domain.PgTransactionStatus;
import payment.mockpg.dto.PgApprovalRequest;
import payment.mockpg.store.InMemoryPgTransactionStore;
import payment.mockpg.store.PgTransactionStore;

/**
 * Mock PG가 실제 PG에서 일어나는 콜백 유실·중복을 재현하는지 검증한다.
 * 결제 서비스의 멱등 처리와 PENDING 재조회, 대사 배치가 이 시나리오를 상대로 동작한다.
 */
class PgApprovalServiceTest {

    private InMemoryPgTransactionStore store;
    private PgCallbackSender callbackSender;
    private ScheduledExecutorService scheduler;
    private PgRandom random;
    private MockProperties properties;
    private PgApprovalService service;

    @BeforeEach
    void setUp() {
        store = new InMemoryPgTransactionStore();
        callbackSender = mock(PgCallbackSender.class);
        scheduler = mock(ScheduledExecutorService.class);
        random = mock(PgRandom.class);
        properties = new MockProperties();
        properties.setApprovalProbability(0.9);
        properties.getCallback().setDropProbability(0.05);
        properties.getCallback().setDuplicateProbability(0.1);
        properties.getCallback().setDuplicateDelayMs(800);
        service = new PgApprovalService(store, callbackSender, scheduler, properties, random);
    }

    @Test
    void 일반_경우에는_결정_후_콜백을_한_번_보낸다() {
        givenRolls(0.5, 0.5, 0.5); // 승인 / 유실 아님 / 중복 아님

        String id = approveAndRunScheduled();

        verify(callbackSender, times(1)).sendCallback(any(), eq(true));
        assertThat(store.find(id).orElseThrow().getStatus()).isEqualTo(PgTransactionStatus.APPROVED);
    }

    @Test
    void 콜백_유실이면_결정만_하고_콜백은_보내지_않는다() {
        givenRolls(0.5, 0.01); // 승인 / 유실

        String id = approveAndRunScheduled();

        verify(callbackSender, never()).sendCallback(any(), anyBoolean());
        // 결제 서비스가 PENDING 재조회로 결과를 가져갈 수 있어야 한다
        assertThat(service.findStatus(id).orElseThrow().status()).isEqualTo(PgTransactionStatus.APPROVED);
    }

    @Test
    void 중복이면_같은_결과의_콜백을_한_번_더_보낸다() {
        givenRolls(0.95, 0.5, 0.05); // 거절 / 유실 아님 / 중복

        approveAndRunScheduled();

        verify(callbackSender, times(2)).sendCallback(any(), eq(false));
    }

    @Test
    void 확률을_0으로_두면_유실도_중복도_없다() {
        properties.getCallback().setDropProbability(0.0);
        properties.getCallback().setDuplicateProbability(0.0);
        givenRolls(0.5, 0.0, 0.0);

        approveAndRunScheduled();

        verify(callbackSender, times(1)).sendCallback(any(), eq(true));
    }

    private void givenRolls(Double first, Double... rest) {
        when(random.nextDouble()).thenReturn(first, rest);
        when(random.nextLong(anyLong(), anyLong())).thenReturn(1000L);
    }

    /** 승인을 요청하고, 예약된 작업(결정·콜백·중복 콜백)을 차례로 실행한다. */
    private String approveAndRunScheduled() {
        String id = service.approve(new PgApprovalRequest("PAY-1", new BigDecimal("100.00"), "USDT"));

        List<Runnable> executed = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler, org.mockito.Mockito.atLeast(0)).schedule(task.capture(), anyLong(), any(TimeUnit.class));
            List<Runnable> pending = task.getAllValues().stream().filter(r -> !executed.contains(r)).toList();
            if (pending.isEmpty()) {
                break;
            }
            pending.forEach(r -> {
                executed.add(r);
                r.run();
            });
        }
        return id;
    }

    @Test
    void 결정은_콜백을_보내기_전에_저장소에_기록한다() {
        PgTransactionStore persistentStore = storeReturningReceivedTransaction();
        givenRolls(0.5, 0.5, 0.5);

        runScheduledDecision(persistentStore);

        InOrder order = inOrder(persistentStore, callbackSender);
        order.verify(persistentStore).saveDecision(argThat(
            transaction -> transaction.getStatus() == PgTransactionStatus.APPROVED));
        order.verify(callbackSender).sendCallback(any(), eq(true));
    }

    @Test
    void 결정_저장에_실패하면_콜백을_보내지_않고_예약_작업도_예외로_끝나지_않는다() {
        PgTransactionStore persistentStore = storeReturningReceivedTransaction();
        doThrow(new IllegalStateException("db down")).when(persistentStore).saveDecision(any());
        givenRolls(0.5, 0.5, 0.5);

        // 예약 작업의 예외는 ScheduledFuture 에 묻혀 로그 없이 사라지므로, 작업 안에서 처리돼야 한다.
        assertThatCode(() -> runScheduledDecision(persistentStore)).doesNotThrowAnyException();
        verify(callbackSender, never()).sendCallback(any(), anyBoolean());
    }

    private PgTransactionStore storeReturningReceivedTransaction() {
        PgTransactionStore persistentStore = mock(PgTransactionStore.class);
        when(persistentStore.find(any())).thenAnswer(invocation -> Optional.of(
            new PgTransaction(invocation.getArgument(0), "PAY-1",
                new BigDecimal("10.00"), "USDT", Instant.now())));
        return persistentStore;
    }

    private void runScheduledDecision(PgTransactionStore persistentStore) {
        PgApprovalService persistentService =
            new PgApprovalService(persistentStore, callbackSender, scheduler, properties, random);
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        persistentService.approve(new PgApprovalRequest("PAY-1", new BigDecimal("10.00"), "USDT"));
        verify(scheduler).schedule(task.capture(), anyLong(), eq(TimeUnit.MILLISECONDS));
        task.getValue().run();
    }
}
