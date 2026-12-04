package payment.mockpg.store;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import payment.mockpg.domain.PgTransaction;

/** 서비스 단위 테스트용 메모리 원장. 운영은 JdbcPgTransactionStore(MySQL)를 쓴다. */
public class InMemoryPgTransactionStore implements PgTransactionStore {

    private final Map<String, PgTransaction> transactions = new ConcurrentHashMap<>();
    private final Set<String> decidedIds = ConcurrentHashMap.newKeySet();

    @Override
    public void save(PgTransaction transaction) {
        transactions.put(transaction.getPgTransactionId(), transaction);
    }

    @Override
    public void saveDecision(PgTransaction transaction) {
        // JdbcPgTransactionStore 의 조건부 UPDATE 와 같은 약속: 있는 거래에 한 번만 기록한다.
        // (서비스가 저장된 객체를 직접 decide() 하므로 상태 대신 기록 여부로 판단한다.)
        String id = transaction.getPgTransactionId();
        if (!transactions.containsKey(id) || !decidedIds.add(id)) {
            throw new IllegalStateException("Transaction not found or already decided: " + id);
        }
        transactions.put(id, transaction);
    }

    @Override
    public Optional<PgTransaction> find(String pgTransactionId) {
        return Optional.ofNullable(transactions.get(pgTransactionId));
    }

    @Override
    public List<PgTransaction> findDecidedOn(LocalDate date, ZoneId zone) {
        return transactions.values().stream()
            .filter(transaction -> transaction.getDecidedAt() != null)
            .filter(transaction -> transaction.getDecidedAt().atZone(zone).toLocalDate().equals(date))
            .sorted(Comparator.comparing(PgTransaction::getDecidedAt))
            .toList();
    }
}
