package com.payment.stablesettlement.interfaces.controller;

import com.payment.stablesettlement.application.service.PaymentNotificationService;
import com.payment.stablesettlement.interfaces.dto.ApiResponse;
import com.payment.stablesettlement.interfaces.dto.NotificationResponse;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 로그인한 사용자 본인의 최근 결제 알림(최대 50건)을 돌려준다. */
@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
public class NotificationController {

    private final PaymentNotificationService notificationService;

    @GetMapping
    public ResponseEntity<ApiResponse<List<NotificationResponse>>> getMyNotifications(
            @AuthenticationPrincipal Long authenticatedUserId) {
        List<NotificationResponse> notifications = notificationService.recentNotifications(authenticatedUserId)
            .stream()
            .map(NotificationResponse::from)
            .toList();
        return ResponseEntity.ok(ApiResponse.success(notifications));
    }
}
