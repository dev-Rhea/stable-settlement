package com.payment.stablesettlement.application.exception;

/**
 * 구독한 이벤트를 해석할 수 없거나 필수 값이 없을 때 던진다. 다시 받아도 결과가 같으므로
 * Kafka 에러 핸들러가 재시도하지 않고 건너뛴다.
 */
public class InvalidEventException extends RuntimeException {

    public InvalidEventException(String message) {
        super(message);
    }

    public InvalidEventException(String message, Throwable cause) {
        super(message, cause);
    }
}
