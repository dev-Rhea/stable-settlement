package com.payment.stablesettlement.domain.alert;

import java.time.LocalDate;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OperationalAlertRepository extends JpaRepository<OperationalAlert, Long> {

    boolean existsByReconciliationDateAndPaymentReferenceAndMismatchStatus(
        LocalDate reconciliationDate, String paymentReference, String mismatchStatus);

    List<OperationalAlert> findTop100ByOrderByReconciliationDateDescIdDesc();

    List<OperationalAlert> findTop100ByReconciliationDateOrderByIdDesc(LocalDate reconciliationDate);
}
