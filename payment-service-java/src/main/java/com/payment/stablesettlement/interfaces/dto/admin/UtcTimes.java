package com.payment.stablesettlement.interfaces.dto.admin;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** DB 의 시간대 없는 DATETIME 을 오프셋이 붙은 시각으로 응답한다 (KST 로 오해하지 않도록). */
final class UtcTimes {

    private UtcTimes() {
    }

    /** 다른 모듈(대사 배치·정산 프로세서)은 UTC 로 기록한다. */
    static OffsetDateTime fromUtc(LocalDateTime utc) {
        return utc == null ? null : utc.atOffset(ZoneOffset.UTC);
    }

    /** 결제 서비스는 시스템 시간대 Clock 으로 기록한다 (운영 컨테이너는 UTC). */
    static OffsetDateTime fromSystemZone(LocalDateTime local) {
        return local == null ? null : local.atZone(ZoneId.systemDefault()).toOffsetDateTime()
                .withOffsetSameInstant(ZoneOffset.UTC);
    }
}
