package com.payment.stablesettlement.interfaces.controller;

import com.payment.stablesettlement.application.service.ReconciliationQueryService;
import com.payment.stablesettlement.infrastructure.config.OpenApiConfig;
import com.payment.stablesettlement.interfaces.dto.ApiResponse;
import com.payment.stablesettlement.interfaces.dto.admin.OperationalAlertResponse;
import com.payment.stablesettlement.interfaces.dto.admin.ReconciliationAnalysisResponse;
import com.payment.stablesettlement.interfaces.dto.admin.ReconciliationSummaryResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
@Tag(name = "운영: 대사 결과 조회", description = """
        대사 배치는 API 로 실행하지 않는다. 매일 00:30 UTC 에 전날(UTC) 거래를 자동 대사하고,
        불일치가 있으면 정산 프로세서가 Claude 로 원인을 분석한다. 이 API 는 그 결과를 읽기 전용으로 조회한다.
        인증: 운영자 Basic Auth (일반 사용자 JWT 로는 접근할 수 없음). 시각은 모두 UTC(Z) 로 응답한다.""")
@SecurityRequirement(name = OpenApiConfig.ADMIN_BASIC_SCHEME)
public class AdminReconciliationController {

    private final ReconciliationQueryService queryService;

    @GetMapping("/reconciliation/{date}")
    @Operation(summary = "일별 대사 요약", description = "분류별 건수와 MATCHED 가 아닌 불일치 목록(최대 200건).")
    public ResponseEntity<ApiResponse<ReconciliationSummaryResponse>> summary(
            @Parameter(description = "대사 기준일 (UTC, yyyy-MM-dd)", example = "2026-12-01")
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return ResponseEntity.ok(ApiResponse.success(ReconciliationSummaryResponse.from(queryService.summary(date))));
    }

    @GetMapping("/reconciliation/{date}/analysis")
    @Operation(summary = "LLM 불일치 분석 결과", description = "최신순 최대 10건. 분석에 실패한 경우 status=FAILED 와 오류가 남는다.")
    public ResponseEntity<ApiResponse<List<ReconciliationAnalysisResponse>>> analysis(
            @Parameter(description = "대사 기준일 (UTC, yyyy-MM-dd)", example = "2026-12-01")
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        List<ReconciliationAnalysisResponse> analyses = queryService.analyses(date).stream()
                .map(ReconciliationAnalysisResponse::from)
                .toList();
        return ResponseEntity.ok(ApiResponse.success(analyses));
    }

    @GetMapping("/alerts")
    @Operation(summary = "운영 알림 목록", description = "대사 불일치로 생성된 운영 알림. date 를 생략하면 최근 100건.")
    public ResponseEntity<ApiResponse<List<OperationalAlertResponse>>> alerts(
            @Parameter(description = "대사 기준일 (UTC, yyyy-MM-dd)")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        List<OperationalAlertResponse> alerts = queryService.alerts(date).stream()
                .map(OperationalAlertResponse::from)
                .toList();
        return ResponseEntity.ok(ApiResponse.success(alerts));
    }
}
