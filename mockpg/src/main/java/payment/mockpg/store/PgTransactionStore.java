package payment.mockpg.store;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import payment.mockpg.domain.PgTransaction;

/** Mock PG 의 거래 원장. 대사 배치가 내려받는 일일 거래 CSV 의 원천이다. */
public interface PgTransactionStore {

    /** 접수(RECEIVED) 상태의 새 거래를 기록한다. */
    void save(PgTransaction transaction);

    /** 승인/거절 결정을 기록한다. 이미 결정된 거래면 IllegalStateException. */
    void saveDecision(PgTransaction transaction);

    Optional<PgTransaction> find(String pgTransactionId);

    /** 결정 시각이 zone 기준 date 에 속하는 결정 완료 거래를 결정 시각순으로 돌려준다. */
    List<PgTransaction> findDecidedOn(LocalDate date, ZoneId zone);
}
