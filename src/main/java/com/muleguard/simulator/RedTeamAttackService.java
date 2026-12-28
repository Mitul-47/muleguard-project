package com.muleguard.simulator;

import com.muleguard.bank.BankAccount;
import com.muleguard.bank.BankAccount.AccountStatus;
import com.muleguard.bank.BankLedgerService;
import com.muleguard.bank.BankLedgerService.TransferResult;
import com.muleguard.bank.BankLedgerService.TransferStatus;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Injects Red-Team AML attack topologies across dynamically configured banks
 * using the exact same {@link BankLedgerService#executeTransfer} pipeline.
 */
@Service
public class RedTeamAttackService {

    public enum AttackType {
        SMURFING,
        CIRCULAR_LAYERING,
        DORMANT_MULE,
        TIME_DELAYED_DRIP
    }

    public record AttackExecutionResult(
            AttackType attackType,
            BigDecimal totalAmountInr,
            int hopCount,
            int executedCount,
            int blockedCount,
            List<String> banksInvolved,
            List<String> eventIds,
            String summary) {
    }

    private final BankLedgerService ledgerService;
    private final ScheduledExecutorService dripExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "muleguard-redteam-drip");
        t.setDaemon(true);
        return t;
    });

    public RedTeamAttackService(BankLedgerService ledgerService) {
        this.ledgerService = ledgerService;
    }

    @PreDestroy
    public void shutdown() {
        dripExecutor.shutdownNow();
    }

    public AttackExecutionResult triggerAttack(AttackType type, BigDecimal totalAmountInr, String preferredSourceBank) {
        BigDecimal amount = (totalAmountInr == null || totalAmountInr.compareTo(BigDecimal.ZERO) <= 0)
                ? BigDecimal.valueOf(500_000L)
                : totalAmountInr.setScale(2, RoundingMode.HALF_UP);

        return switch (type) {
            case SMURFING -> executeSmurfing(amount, preferredSourceBank);
            case CIRCULAR_LAYERING -> executeCircularLayering(amount, preferredSourceBank);
            case DORMANT_MULE -> executeDormantMule(amount, preferredSourceBank);
            case TIME_DELAYED_DRIP -> executeTimeDelayedDrip(amount, preferredSourceBank, 150L);
        };
    }

    private AttackExecutionResult executeSmurfing(BigDecimal totalAmount, String preferredBank) {
        List<String> banks = ledgerService.getBankIds();
        int chunks = totalAmount.compareTo(BigDecimal.valueOf(200_000L)) >= 0 ? 15 : 10;
        List<BigDecimal> chunkAmounts = splitWithJitter(totalAmount, chunks, 0.20, ThreadLocalRandom.current());

        String originBank = pickBank(banks, preferredBank, 0);
        String anchorBank = pickDifferentBank(banks, originBank);
        BankAccount origin = pickActiveAccount(originBank, totalAmount);
        BankAccount anchorMule = pickActiveAccount(anchorBank, BigDecimal.ZERO, origin);

        List<String> otherBanks = new ArrayList<>();
        for (String b : banks) {
            if (!b.equals(originBank)) {
                otherBanks.add(b);
            }
        }
        if (otherBanks.isEmpty()) {
            otherBanks.add(originBank);
        }

        // Pool of distinct intermediate mule accounts across multiple banks so one freeze
        // does not prematurely abort the remaining jittered legs
        int muleCount = Math.min(5, Math.max(2, otherBanks.size()));
        List<BankAccount> intermediateMules = new ArrayList<>(muleCount);
        for (int m = 0; m < muleCount; m++) {
            String mb = otherBanks.get(m % otherBanks.size());
            BankAccount candidate = pickActiveAccount(mb, BigDecimal.ZERO, origin);
            if (candidate != null && !intermediateMules.contains(candidate)) {
                intermediateMules.add(candidate);
            }
        }
        if (intermediateMules.isEmpty() && anchorMule != null) {
            intermediateMules.add(anchorMule);
        }

        List<String> eventIds = new ArrayList<>();
        Set<String> banksInvolved = new LinkedHashSet<>();
        int executed = 0;
        int blocked = 0;

        // 1. Initial IMPS seed transfer (originBank -> anchorBank, zero self-loop)
        if (origin != null && anchorMule != null) {
            TransferResult seed = ledgerService.executeTransfer(
                    origin.getBankId(), origin.getAccountId(),
                    anchorMule.getBankId(), anchorMule.getAccountId(),
                    totalAmount, "IMPS");
            eventIds.add(seed.eventId());
            banksInvolved.add(origin.getBankId());
            banksInvolved.add(anchorMule.getBankId());
            if (seed.status() == TransferStatus.SUCCESS) {
                executed++;
            } else if (seed.status() == TransferStatus.BLOCKED_FROZEN) {
                blocked++;
            }
        }

        // 2. Jittered cross-bank relay legs across distinct intermediate mule tokens (zero self-loops)
        for (int i = 0; i < chunks; i++) {
            BigDecimal legAmt = chunkAmounts.get(i);
            BankAccount mule = intermediateMules.get(i % intermediateMules.size());
            String srcBank = pickDifferentBank(banks, mule.getBankId());
            String dstBank = pickDifferentBank(banks, mule.getBankId());
            BankAccount src = pickActiveAccount(srcBank, legAmt, mule);
            BankAccount collector = pickActiveAccount(dstBank, BigDecimal.ZERO, mule);

            if (src != null) {
                TransferResult inLeg = ledgerService.executeTransfer(
                        src.getBankId(), src.getAccountId(),
                        mule.getBankId(), mule.getAccountId(),
                        legAmt, "UPI");
                eventIds.add(inLeg.eventId());
                banksInvolved.add(src.getBankId());
                banksInvolved.add(mule.getBankId());
                if (inLeg.status() == TransferStatus.SUCCESS) {
                    executed++;
                } else if (inLeg.status() == TransferStatus.BLOCKED_FROZEN) {
                    blocked++;
                }
            }

            if (collector != null) {
                TransferResult outLeg = ledgerService.executeTransfer(
                        mule.getBankId(), mule.getAccountId(),
                        collector.getBankId(), collector.getAccountId(),
                        legAmt, "IMPS");
                eventIds.add(outLeg.eventId());
                banksInvolved.add(mule.getBankId());
                banksInvolved.add(collector.getBankId());
                if (outLeg.status() == TransferStatus.SUCCESS) {
                    executed++;
                } else if (outLeg.status() == TransferStatus.BLOCKED_FROZEN) {
                    blocked++;
                }
            }
        }

        return new AttackExecutionResult(
                AttackType.SMURFING,
                totalAmount,
                (chunks * 2) + 1,
                executed,
                blocked,
                List.copyOf(banksInvolved),
                eventIds,
                "Smurfing seed ₹" + totalAmount + " (" + originBank + " -> " + anchorBank
                        + ") + " + chunks + " jittered cross-bank legs across "
                        + intermediateMules.size() + " intermediate mules");
    }

    /**
     * Splits {@code totalAmount} into {@code chunks} randomized legs with {@code ±jitterFraction}
     * variance while guaranteeing the leg amounts sum exactly to {@code totalAmount}.
     */
    public static List<BigDecimal> splitWithJitter(
            BigDecimal totalAmount,
            int chunks,
            double jitterFraction,
            ThreadLocalRandom rng) {
        if (chunks <= 1) {
            return List.of(totalAmount.setScale(2, RoundingMode.HALF_UP));
        }
        double[] weights = new double[chunks];
        double sumWeights = 0.0;
        for (int i = 0; i < chunks; i++) {
            double factor = 1.0 + (rng.nextDouble() * 2.0 - 1.0) * jitterFraction;
            weights[i] = Math.max(0.1, factor);
            sumWeights += weights[i];
        }

        List<BigDecimal> result = new ArrayList<>(chunks);
        BigDecimal allocated = BigDecimal.ZERO;
        for (int i = 0; i < chunks - 1; i++) {
            BigDecimal leg = totalAmount
                    .multiply(BigDecimal.valueOf(weights[i] / sumWeights))
                    .setScale(2, RoundingMode.HALF_UP);
            result.add(leg);
            allocated = allocated.add(leg);
        }
        result.add(totalAmount.subtract(allocated).setScale(2, RoundingMode.HALF_UP));
        return result;
    }

    private AttackExecutionResult executeCircularLayering(BigDecimal totalAmount, String preferredBank) {
        List<String> banks = ledgerService.getBankIds();
        int ringSize = Math.min(4, Math.max(2, banks.size()));
        int startIdx = (preferredBank != null && banks.contains(preferredBank))
                ? banks.indexOf(preferredBank)
                : 0;

        List<BankAccount> ring = new ArrayList<>(ringSize);
        for (int i = 0; i < ringSize; i++) {
            String bankId = banks.get((startIdx + i) % banks.size());
            BankAccount acc = pickActiveAccount(bankId, i == 0 ? totalAmount : BigDecimal.ZERO);
            if (acc != null) {
                ring.add(acc);
            }
        }
        if (ring.size() < 2) {
            return new AttackExecutionResult(AttackType.CIRCULAR_LAYERING, totalAmount, 0, 0, 0,
                    List.of(), List.of(), "Insufficient accounts for circular layering");
        }

        BigDecimal hopAmount = totalAmount.min(ring.get(0).getBalance());
        List<String> eventIds = new ArrayList<>();
        Set<String> banksInvolved = new LinkedHashSet<>();
        int executed = 0;
        int blocked = 0;

        for (int i = 0; i < ring.size(); i++) {
            BankAccount from = ring.get(i);
            BankAccount to = ring.get((i + 1) % ring.size());
            BigDecimal amt = hopAmount.multiply(BigDecimal.valueOf(Math.pow(0.98, i)))
                    .setScale(2, RoundingMode.HALF_UP);

            TransferResult res = ledgerService.executeTransfer(
                    from.getBankId(), from.getAccountId(),
                    to.getBankId(), to.getAccountId(),
                    amt, "IMPS");
            eventIds.add(res.eventId());
            banksInvolved.add(from.getBankId());
            banksInvolved.add(to.getBankId());
            if (res.status() == TransferStatus.SUCCESS) {
                executed++;
            } else if (res.status() == TransferStatus.BLOCKED_FROZEN) {
                blocked++;
            }
        }

        return new AttackExecutionResult(
                AttackType.CIRCULAR_LAYERING,
                totalAmount,
                ring.size(),
                executed,
                blocked,
                List.copyOf(banksInvolved),
                eventIds,
                "Circular layering ring across " + ring.size() + " hops");
    }

    private AttackExecutionResult executeDormantMule(BigDecimal totalAmount, String preferredBank) {
        List<String> banks = ledgerService.getBankIds();
        String muleBank = pickBank(banks, preferredBank, 0);
        BankAccount mule = pickOldestActiveAccount(muleBank);

        int burstHops = 6;
        BigDecimal hopAmt = totalAmount.divide(BigDecimal.valueOf(burstHops), 2, RoundingMode.HALF_UP);

        List<String> eventIds = new ArrayList<>();
        Set<String> banksInvolved = new LinkedHashSet<>();
        banksInvolved.add(muleBank);
        int executed = 0;
        int blocked = 0;

        // Sudden inbound + immediate outbound pass-through from dormant mule
        for (int i = 0; i < burstHops; i++) {
            String srcBank = banks.get((i + 1) % banks.size());
            String dstBank = banks.get((i + 2) % banks.size());
            BankAccount src = pickActiveAccount(srcBank, hopAmt, mule);
            BankAccount dst = pickActiveAccount(dstBank, BigDecimal.ZERO, mule);
            if (src == null || dst == null) {
                continue;
            }

            TransferResult inRes = ledgerService.executeTransfer(
                    src.getBankId(), src.getAccountId(),
                    mule.getBankId(), mule.getAccountId(),
                    hopAmt, "IMPS");
            eventIds.add(inRes.eventId());
            banksInvolved.add(src.getBankId());
            if (inRes.status() == TransferStatus.SUCCESS) {
                executed++;
            } else if (inRes.status() == TransferStatus.BLOCKED_FROZEN) {
                blocked++;
            }

            TransferResult outRes = ledgerService.executeTransfer(
                    mule.getBankId(), mule.getAccountId(),
                    dst.getBankId(), dst.getAccountId(),
                    hopAmt.multiply(BigDecimal.valueOf(0.95)).setScale(2, RoundingMode.HALF_UP),
                    "NEFT");
            eventIds.add(outRes.eventId());
            banksInvolved.add(dst.getBankId());
            if (outRes.status() == TransferStatus.SUCCESS) {
                executed++;
            } else if (outRes.status() == TransferStatus.BLOCKED_FROZEN) {
                blocked++;
            }
        }

        return new AttackExecutionResult(
                AttackType.DORMANT_MULE,
                totalAmount,
                burstHops * 2,
                executed,
                blocked,
                List.copyOf(banksInvolved),
                eventIds,
                "Dormant mule awakening burst on " + muleBank);
    }

    public AttackExecutionResult executeTimeDelayedDrip(
            BigDecimal totalAmount,
            String preferredBank,
            long delayBetweenDripsMs) {

        List<String> banks = ledgerService.getBankIds();
        int drips = 6;
        BigDecimal dripAmt = totalAmount.divide(BigDecimal.valueOf(drips), 2, RoundingMode.HALF_UP);

        String srcBank = pickBank(banks, preferredBank, 0);
        String dstBank = pickDifferentBank(banks, srcBank);
        BankAccount src = pickActiveAccount(srcBank, dripAmt);
        BankAccount dst = pickActiveAccount(dstBank, BigDecimal.ZERO, src);

        if (src == null || dst == null) {
            return new AttackExecutionResult(AttackType.TIME_DELAYED_DRIP, totalAmount, 0, 0, 0,
                    List.of(), List.of(), "No eligible accounts for drip attack");
        }

        List<String> eventIds = new ArrayList<>();
        int executed = 0;
        int blocked = 0;

        // Fire first drip immediately; schedule remaining drips
        TransferResult first = ledgerService.executeTransfer(
                src.getBankId(), src.getAccountId(),
                dst.getBankId(), dst.getAccountId(),
                dripAmt, "UPI");
        eventIds.add(first.eventId());
        if (first.status() == TransferStatus.SUCCESS) {
            executed++;
        } else if (first.status() == TransferStatus.BLOCKED_FROZEN) {
            blocked++;
        }

        for (int i = 1; i < drips; i++) {
            long delay = delayBetweenDripsMs * i;
            if (delay <= 0L) {
                TransferResult res = ledgerService.executeTransfer(
                        src.getBankId(), src.getAccountId(),
                        dst.getBankId(), dst.getAccountId(),
                        dripAmt, "UPI");
                eventIds.add(res.eventId());
                if (res.status() == TransferStatus.SUCCESS) {
                    executed++;
                } else if (res.status() == TransferStatus.BLOCKED_FROZEN) {
                    blocked++;
                }
            } else {
                dripExecutor.schedule(() -> ledgerService.executeTransfer(
                        src.getBankId(), src.getAccountId(),
                        dst.getBankId(), dst.getAccountId(),
                        dripAmt, "UPI"), delay, TimeUnit.MILLISECONDS);
            }
        }

        return new AttackExecutionResult(
                AttackType.TIME_DELAYED_DRIP,
                totalAmount,
                drips,
                executed,
                blocked,
                List.of(src.getBankId(), dst.getBankId()),
                eventIds,
                "Time-delayed drip (" + drips + " x ₹" + dripAmt + ") from " + srcBank + " -> " + dstBank);
    }

    private String pickBank(List<String> banks, String preferredBank, int fallbackIndex) {
        if (preferredBank != null && banks.contains(preferredBank)) {
            return preferredBank;
        }
        return banks.get(fallbackIndex % banks.size());
    }

    private String pickDifferentBank(List<String> banks, String excludeBank) {
        for (String b : banks) {
            if (!b.equals(excludeBank)) {
                return b;
            }
        }
        return excludeBank;
    }

    private BankAccount pickActiveAccount(String bankId, BigDecimal minBalance, BankAccount... exclude) {
        List<BankAccount> accounts = ledgerService.getAccounts(bankId);
        if (accounts.isEmpty()) {
            return null;
        }
        Set<BankAccount> excluded = Set.of(exclude);
        int start = ThreadLocalRandom.current().nextInt(accounts.size());
        BankAccount fallback = null;
        for (int i = 0; i < accounts.size(); i++) {
            BankAccount acc = accounts.get((start + i) % accounts.size());
            if (excluded.contains(acc) || acc.getStatus() != AccountStatus.ACTIVE) {
                continue;
            }
            if (fallback == null) {
                fallback = acc;
            }
            if (acc.getBalance().compareTo(minBalance) >= 0) {
                return acc;
            }
        }
        return fallback;
    }

    private BankAccount pickOldestActiveAccount(String bankId) {
        List<BankAccount> accounts = ledgerService.getAccounts(bankId);
        BankAccount oldest = null;
        for (BankAccount acc : accounts) {
            if (acc.getStatus() == AccountStatus.ACTIVE
                    && (oldest == null || acc.getCreatedEpochSec() < oldest.getCreatedEpochSec())) {
                oldest = acc;
            }
        }
        return oldest != null ? oldest : pickActiveAccount(bankId, BigDecimal.ZERO);
    }
}
