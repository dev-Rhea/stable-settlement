package com.payment.stablesettlement.domain.alert;

import java.time.LocalDate;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OperationalAlertRepository extends JpaRepository<OperationalAlert, Long> {

    boolean existsByReconciliationDateAndPaymentReferenceAndMismatchStatus(
        LocalDate reconciliationDate, String paymentReference, String mismatchStatus);
}
