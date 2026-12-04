package payment.mockpg.config;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class SchedulerConfig {

    /**
     * 종료(배포) 시 아직 실행되지 않은 결정·콜백은 버린다. 기본 정책은 종료 후에도 지연 작업을 실행하는데,
     * 그 시점엔 DataSource 가 이미 닫혀 결정을 기록할 수 없다. 버려진 거래는 RECEIVED 로 남고,
     * 결제 서비스의 PENDING 재조회가 타임아웃으로 정리한다(실제 PG 장애와 같은 경로).
     */
    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService pgCallbackScheduler() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(4);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }
}
