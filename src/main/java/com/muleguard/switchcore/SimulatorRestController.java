package com.muleguard.switchcore;

import com.muleguard.bank.BankLedgerService;
import com.muleguard.config.MuleGuardProperties;
import com.muleguard.simulator.BackgroundTrafficGenerator;
import com.muleguard.simulator.RedTeamAttackService;
import com.muleguard.simulator.RedTeamAttackService.AttackExecutionResult;
import com.muleguard.simulator.RedTeamAttackService.AttackType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;

/**
 * REST API for controlling background traffic, triggering Red-Team attacks,
 * and exposing configured bank IDs to the frontend.
 */
@RestController
@RequestMapping("/api")
public class SimulatorRestController {

    public record AttackRequest(AttackType type, BigDecimal amountInr, String sourceBank) {
    }

    public record ToggleRequest(Boolean enabled) {
    }

    public record ToggleResponse(boolean running, int targetTps, long totalAttempted, long totalSucceeded) {
    }

    public record BanksConfigResponse(int bankCount, List<String> banks) {
    }

    private final BankLedgerService ledgerService;
    private final BackgroundTrafficGenerator trafficGenerator;
    private final RedTeamAttackService attackService;
    private final MuleGuardProperties properties;

    public SimulatorRestController(
            BankLedgerService ledgerService,
            BackgroundTrafficGenerator trafficGenerator,
            RedTeamAttackService attackService,
            MuleGuardProperties properties) {
        this.ledgerService = ledgerService;
        this.trafficGenerator = trafficGenerator;
        this.attackService = attackService;
        this.properties = properties;
    }

    @PostMapping("/simulator/attack")
    public AttackExecutionResult triggerAttack(@RequestBody(required = false) AttackRequest request) {
        AttackType type = (request != null && request.type() != null)
                ? request.type()
                : AttackType.SMURFING;
        BigDecimal amount = (request != null) ? request.amountInr() : null;
        String sourceBank = (request != null) ? request.sourceBank() : null;
        return attackService.triggerAttack(type, amount, sourceBank);
    }

    @PostMapping("/simulator/toggle")
    public ToggleResponse toggleSimulator(@RequestBody(required = false) ToggleRequest request) {
        boolean running;
        if (request != null && request.enabled() != null) {
            trafficGenerator.setRunning(request.enabled());
            running = request.enabled();
        } else {
            running = trafficGenerator.toggle();
        }
        return new ToggleResponse(
                running,
                properties.getSim().getTargetTps(),
                trafficGenerator.getTotalAttempted(),
                trafficGenerator.getTotalSucceeded());
    }

    @GetMapping("/config/banks")
    public BanksConfigResponse getBanksConfig() {
        List<String> banks = ledgerService.getBankIds();
        return new BanksConfigResponse(banks.size(), banks);
    }
}
