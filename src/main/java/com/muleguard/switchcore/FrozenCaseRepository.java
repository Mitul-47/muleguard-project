package com.muleguard.switchcore;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface FrozenCaseRepository extends JpaRepository<FrozenCaseEntity, Long> {

    Optional<FrozenCaseEntity> findByCaseId(String caseId);

    List<FrozenCaseEntity> findTop100ByOrderByCreatedAtDesc();

    List<FrozenCaseEntity> findTop100ByDecisionOrderByCreatedAtDesc(String decision);
}
