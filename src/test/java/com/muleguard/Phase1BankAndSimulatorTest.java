package com.muleguard;

import com.muleguard.bank.BankAccount;
import com.muleguard.bank.BankAccount.AccountStatus;
import com.muleguard.bank.BankLedgerService;
import com.muleguard.bank.BankLedgerService.TransferResult;
import com.muleguard.bank.BankLedgerService.TransferStatus;
import com.muleguard.config.MuleGuardProperties;
import com.muleguard.simulator.BackgroundTrafficGenerator;
import com.muleguard.simulator.BackgroundTrafficGenerator.SampledTransfer;
import com.muleguard.simulator.BackgroundTrafficGenerator.TrafficTier;
import com.muleguard.simulator.RedTeamAttackService;
import com.muleguard.simulator.RedTeamAttackService.AttackExecutionResult;
import com.muleguard.simulator.RedTeamAttackService.AttackType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Phase1BankAndSimulatorTest {

    private MuleGuardProperties defaultProps(int bankCount, int accountsPerBank) {
        MuleGuardProperties props = new MuleGuardProperties();
        props.getSim().setBankCount(bankCount);
        props.getSim().setAccountsPerBank(accountsPerBank);
        return props;
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 6, 10})
    void bankCountWorksDynamicallyFor3And6And10Banks(int bankCount) {
        BankLedgerService ledger = new BankLedgerService(defaultProps(bankCount, 50));

        List<String> banks = ledger.getBankIds();
        assertEquals(bankCount, banks.size());
        assertEquals("BANK_A", banks.get(0));
        assertEquals("BANK_" + (char) ('A' + bankCount - 1), banks.get(bankCount - 1));

        for (String bankId : banks) {
            List<BankAccount> accounts = ledger.getAccounts(bankId);
            assertEquals(50, accounts.size());
            assertFalse(ledger.getBusinessAccounts(bankId).isEmpty());
            for (BankAccount account : accounts) {
                assertEquals(bankId, account.getBankId());
                assertTrue(account.getBalance().compareTo(BigDecimal.valueOf(50_000L)) >= 0);
                assertTrue(account.getBalance().compareTo(BigDecimal.valueOf(500_000L)) <= 0);
            }
        }
    }

    @Test
    void frozenAccountBlocksOutboundTransfersAndNeverAutoUnfreezes() {
        BankLedgerService ledger = new BankLedgerService(defaultProps(3, 10));
        BankAccount frozenSender = ledger.getAccounts("BANK_A").get(0);
        BankAccount receiver = ledger.getAccounts("BANK_B").get(0);

        BigDecimal initialReceiverBalance = receiver.getBalance();
        BigDecimal initialSenderBalance = frozenSender.getBalance();

        assertTrue(ledger.freezeAccount("BANK_A", frozenSender.getAccountId()));
        assertEquals(AccountStatus.FROZEN, frozenSender.getStatus());

        TransferResult result = ledger.executeTransfer(
                "BANK_A", frozenSender.getAccountId(),
                "BANK_B", receiver.getAccountId(),
                BigDecimal.valueOf(1_000L),
                "UPI");

        assertEquals(TransferStatus.BLOCKED_FROZEN, result.status());
        assertEquals(AccountStatus.FROZEN, frozenSender.getStatus());
        assertEquals(0, initialSenderBalance.compareTo(frozenSender.getBalance()));
        assertEquals(0, initialReceiverBalance.compareTo(receiver.getBalance()));
    }

    @Test
    void balancesNeverGoNegativeUnderConcurrentLoad() throws InterruptedException {
        BankLedgerService ledger = new BankLedgerService(defaultProps(4, 20));
        int threads = 8;
        int transfersPerThread = 1_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);

        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    startLatch.await();
                    ThreadLocalRandom rng = ThreadLocalRandom.current();
                    List<String> banks = ledger.getBankIds();
                    for (int i = 0; i < transfersPerThread; i++) {
                        String fromBank = banks.get(rng.nextInt(banks.size()));
                        String toBank = banks.get(rng.nextInt(banks.size()));
                        List<BankAccount> fromList = ledger.getAccounts(fromBank);
                        List<BankAccount> toList = ledger.getAccounts(toBank);
                        BankAccount from = fromList.get(rng.nextInt(fromList.size()));
                        BankAccount to = toList.get(rng.nextInt(toList.size()));
                        BigDecimal amt = BigDecimal.valueOf(rng.nextLong(500L, 60_000L));
                        ledger.executeTransfer(
                                from.getBankId(), from.getAccountId(),
                                to.getBankId(), to.getAccountId(),
                                amt, "IMPS");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertTrue(doneLatch.await(15, TimeUnit.SECONDS));
        pool.shutdownNow();

        for (String bankId : ledger.getBankIds()) {
            for (BankAccount account : ledger.getAccounts(bankId)) {
                assertTrue(account.getBalance().compareTo(BigDecimal.ZERO) >= 0,
                        "Negative balance detected for " + account.getAccountId() + ": " + account.getBalance());
            }
        }
    }

    @Test
    void sampledNormalTrafficMatchesWeightedInrTiers() {
        MuleGuardProperties props = defaultProps(6, 50);
        BankLedgerService ledger = new BankLedgerService(props);
        BackgroundTrafficGenerator generator = new BackgroundTrafficGenerator(ledger, props);

        int samples = 20_000;
        Map<TrafficTier, Integer> counts = new EnumMap<>(TrafficTier.class);
        for (TrafficTier tier : TrafficTier.values()) {
            counts.put(tier, 0);
        }

        ThreadLocalRandom rng = ThreadLocalRandom.current();
        for (int i = 0; i < samples; i++) {
            SampledTransfer sample = generator.sampleTransferProfile(rng);
            counts.merge(sample.tier(), 1, Integer::sum);

            BigDecimal amt = sample.amountInr();
            switch (sample.tier()) {
                case MICRO -> {
                    assertTrue(amt.compareTo(BigDecimal.valueOf(100)) >= 0);
                    assertTrue(amt.compareTo(BigDecimal.valueOf(2_500)) <= 0);
                    assertEquals("UPI", sample.rail());
                }
                case MID -> {
                    assertTrue(amt.compareTo(BigDecimal.valueOf(2_500)) > 0);
                    assertTrue(amt.compareTo(BigDecimal.valueOf(15_000)) <= 0);
                }
                case HIGH -> {
                    assertTrue(amt.compareTo(BigDecimal.valueOf(15_000)) > 0);
                    assertTrue(amt.compareTo(BigDecimal.valueOf(75_000)) <= 0);
                }
                case LARGE -> {
                    assertTrue(amt.compareTo(BigDecimal.valueOf(75_000)) > 0);
                    assertTrue(amt.compareTo(BigDecimal.valueOf(250_000)) <= 0);
                }
            }
        }

        double microPct = counts.get(TrafficTier.MICRO) / (double) samples;
        double midPct = counts.get(TrafficTier.MID) / (double) samples;
        double highPct = counts.get(TrafficTier.HIGH) / (double) samples;
        double largePct = counts.get(TrafficTier.LARGE) / (double) samples;

        assertEquals(0.65, microPct, 0.025);
        assertEquals(0.25, midPct, 0.025);
        assertEquals(0.08, highPct, 0.015);
        assertEquals(0.02, largePct, 0.01);
    }

    @Test
    void redTeamAttackServiceExecutesAllFourTopologies() {
        BankLedgerService ledger = new BankLedgerService(defaultProps(6, 50));
        RedTeamAttackService attacks = new RedTeamAttackService(ledger);

        for (AttackType type : AttackType.values()) {
            AttackExecutionResult res = (type == AttackType.TIME_DELAYED_DRIP)
                    ? attacks.executeTimeDelayedDrip(BigDecimal.valueOf(100_000L), "BANK_A", 0L)
                    : attacks.triggerAttack(type, BigDecimal.valueOf(500_000L), "BANK_A");

            assertEquals(type, res.attackType());
            assertTrue(res.executedCount() > 0, "Expected executed hops for " + type);
            assertFalse(res.banksInvolved().isEmpty(), "Expected banks involved for " + type);
        }
    }
}
