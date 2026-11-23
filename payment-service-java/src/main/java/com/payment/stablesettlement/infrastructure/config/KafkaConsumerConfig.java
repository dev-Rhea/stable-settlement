package com.payment.stablesettlement.infrastructure.config;

import com.payment.stablesettlement.application.exception.InvalidEventException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * 리스너 공통 에러 처리. Boot가 이 빈을 기본 리스너 컨테이너에 연결한다.
 * DB 오류 등은 잠시 뒤 재시도하고, 해석할 수 없는 메시지는 재시도 없이 건너뛴다.
 */
@Configuration
public class KafkaConsumerConfig {

    @Bean
    public CommonErrorHandler kafkaErrorHandler(
        @Value("${kafka.consumer.retry-interval-ms:1000}") long retryIntervalMs,
        @Value("${kafka.consumer.max-retries:3}") long maxRetries) {
        DefaultErrorHandler handler = new DefaultErrorHandler(new FixedBackOff(retryIntervalMs, maxRetries));
        handler.addNotRetryableExceptions(InvalidEventException.class);
        return handler;
    }
}
