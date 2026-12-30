package com.harucut.entitlement.repository;

import com.harucut.entitlement.entity.UsageLedger;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UsageLedgerRepository extends JpaRepository<UsageLedger, Long> {
}
