package com.payment.stablesettlement.infrastructure.kms;

import com.payment.stablesettlement.application.service.TransactionSigner;
import com.payment.stablesettlement.application.service.TransactionSigningService;
import com.payment.stablesettlement.domain.signing.SigningKeyRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.services.kms.KmsClient;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * KMS 사용 여부에 따라 올바른 TransactionSigner 구현이 선택되는지 검증한다.
 *
 * <p>컴포넌트 스캔은 패키지 순서(application → infrastructure)로 빈을 등록하므로,
 * 서명 서비스가 KmsConfig 보다 먼저 평가된다. 이 순서를 그대로 재현해
 * 등록 순서에 의존하는 조건(@ConditionalOnBean)이 끼어들지 않았는지 확인한다.
 */
class TransactionSignerSelectionTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withBean(SigningKeyRepository.class, () -> mock(SigningKeyRepository.class))
            .withBean(Clock.class, Clock::systemUTC)
            .withPropertyValues(
                    "kms.region=ap-northeast-2",
                    "kms.key-id=alias/test-key",
                    "kms.endpoint-override=")
            // 실제 컴포넌트 스캔 순서와 동일하게 서명 서비스 → 암호화기 → NoOp → KmsConfig 순으로 등록
            .withUserConfiguration(
                    TransactionSigningService.class,
                    KmsEnvelopeEncryptor.class,
                    NoOpTransactionSigner.class,
                    KmsConfig.class);

    @Test
    @DisplayName("kms.enabled=true 이면 KMS 기반 서명 서비스가 선택된다")
    void selectsKmsSignerWhenKmsEnabled() {
        contextRunner
                .withPropertyValues("kms.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(KmsClient.class);
                    assertThat(context).hasSingleBean(KmsEnvelopeEncryptor.class);
                    assertThat(context).hasSingleBean(TransactionSigner.class);
                    assertThat(context.getBean(TransactionSigner.class))
                            .isInstanceOf(TransactionSigningService.class);
                });
    }

    @Test
    @DisplayName("kms.enabled=false 이면 NoOp 서명기가 선택되고 KMS 빈은 만들어지지 않는다")
    void selectsNoOpSignerWhenKmsDisabled() {
        contextRunner
                .withPropertyValues("kms.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(KmsClient.class);
                    assertThat(context).doesNotHaveBean(KmsEnvelopeEncryptor.class);
                    assertThat(context.getBean(TransactionSigner.class))
                            .isInstanceOf(NoOpTransactionSigner.class);
                });
    }

    @Test
    @DisplayName("kms.enabled 설정이 없으면 NoOp 서명기가 선택된다")
    void selectsNoOpSignerWhenKmsPropertyMissing() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(TransactionSigner.class))
                    .isInstanceOf(NoOpTransactionSigner.class);
        });
    }
}
