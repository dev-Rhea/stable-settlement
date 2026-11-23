package payment.mockpg.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "mock-pg")
public class MockProperties {

    private final ApprovalDelay approvalDelay = new ApprovalDelay();
    private final Callback callback = new Callback();
    private double approvalProbability = 0.9;

    @Getter
    @Setter
    public static class ApprovalDelay {
        private long minMs = 500;
        private long maxMs = 5000;
    }

    /**
     * 실제 PG에서 일어나는 콜백 이상 상황 재현. 기본값 0 이면 콜백은 항상 정확히 한 번 간다.
     * dropProbability: 결정은 하되 콜백을 보내지 않는다(결제 서비스는 상태 재조회로 결과를 가져가야 한다).
     * duplicateProbability: 같은 결과의 콜백을 duplicateDelayMs 뒤에 한 번 더 보낸다.
     */
    @Getter
    @Setter
    public static class Callback {
        private double dropProbability = 0.0;
        private double duplicateProbability = 0.0;
        private long duplicateDelayMs = 1000;
    }
}
