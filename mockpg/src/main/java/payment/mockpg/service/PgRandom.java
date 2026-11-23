package payment.mockpg.service;

import java.util.concurrent.ThreadLocalRandom;
import org.springframework.stereotype.Component;

/** Mock PG의 확률 판정에 쓰는 난수. 테스트에서 결과를 고정할 수 있게 분리했다. */
@Component
public class PgRandom {

    public double nextDouble() {
        return ThreadLocalRandom.current().nextDouble();
    }

    public long nextLong(long origin, long bound) {
        return ThreadLocalRandom.current().nextLong(origin, bound);
    }
}
