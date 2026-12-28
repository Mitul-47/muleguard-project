package com.muleguard.switchcore;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Query API for persisted {@code WATCH} and {@code FREEZE} audit cases.
 */
@RestController
@RequestMapping("/api/cases")
public class CaseQueryRestController {

    private final FrozenCaseRepository caseRepository;

    public CaseQueryRestController(FrozenCaseRepository caseRepository) {
        this.caseRepository = caseRepository;
    }

    @GetMapping
    public List<FrozenCaseEntity> listCases(@RequestParam(required = false) String decision) {
        if (decision != null && !decision.isBlank()) {
            return caseRepository.findTop100ByDecisionOrderByCreatedAtDescIdDesc(decision.trim().toUpperCase());
        }
        return caseRepository.findTop100ByOrderByCreatedAtDescIdDesc();
    }

    @GetMapping("/{caseId}")
    public ResponseEntity<FrozenCaseEntity> getCase(@PathVariable String caseId) {
        return caseRepository.findByCaseId(caseId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }
}
