package com.muleguard.bank;

import com.muleguard.bank.BankAccount.AccountStatus;
import com.muleguard.bank.BankAccount.AccountType;
import com.muleguard.config.MuleGuardProperties;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Manages {@code N = muleguard.sim.bank-count} isolated bank ledgers in INR.
 * Uses dynamic {@code String bankId} keys with zero hardcoded bank enums.
 */
@Service
public class BankLedgerService {

    public enum TransferStatus {
        SUCCESS,
        BLOCKED_FROZEN,
        INSUFFICIENT_FUNDS,
        INVALID_TRANSFER,
        ACCOUNT_NOT_FOUND
    }

    public record TransferResult(
            String eventId,
            TransferStatus status,
            String fromBank,
            String toBank,
            BigDecimal amountInr,
            String rail,
            long epochSec) {
    }

    public record ExecutedTransfer(
            String eventId,
            String fromBank,
            String fromAccountId,
            String toBank,
            String toAccountId,
            double amountInr,
            String rail,
            long epochSec) {
    }

    private static final String[] FIRST_NAMES = {
            "Aarav", "Vivaan", "Aditya", "Vihaan", "Arjun", "Sai", "Reyansh", "Ayaan",
            "Ananya", "Diya", "Isha", "Kavya", "Meera", "Neha", "Priya", "Riya"
    };

    private static final String[] LAST_NAMES = {
            "Sharma", "Verma", "Patel", "Reddy", "Nair", "Iyer", "Gupta", "Mehta",
            "Kulkarni", "Joshi", "Singh", "Rao", "Das", "Bose", "Kapoor", "Malhotra"
    };

    private final MuleGuardProperties properties;
    private final Map<String, Map<String, BankAccount>> ledgers = new LinkedHashMap<>();
    private final Map<String, List<BankAccount>> accountsByBank = new LinkedHashMap<>();
    private final Map<String, List<BankAccount>> businessAccountsByBank = new LinkedHashMap<>();
    private final Map<String, List<BankAccount>> retailAccountsByBank = new LinkedHashMap<>();
    private final List<String> bankIds;
    private final AtomicLong txSequence = new AtomicLong(0L);
    private volatile Consumer<ExecutedTransfer> transferListener;

    public BankLedgerService(MuleGuardProperties properties) {
        this.properties = properties;
        this.bankIds = initializeLedgers();
    }

    public void setTransferListener(Consumer<ExecutedTransfer> transferListener) {
        this.transferListener = transferListener;
    }

    private List<String> initializeLedgers() {
        MuleGuardProperties.Sim sim = properties.getSim();
        int bankCount = Math.max(1, sim.getBankCount());
        int accountsPerBank = Math.max(1, sim.getAccountsPerBank());
        long minBal = sim.getInitialBalanceMinInr();
        long maxBal = Math.max(minBal, sim.getInitialBalanceMaxInr());
        double businessRatio = sim.getBusinessAccountRatio();

        long nowEpochSec = Instant.now().getEpochSecond();
        List<String> ids = new ArrayList<>(bankCount);
        ThreadLocalRandom rng = ThreadLocalRandom.current();

        for (int b = 0; b < bankCount; b++) {
            String bankId = formatBankId(b);
            ids.add(bankId);

            Map<String, BankAccount> bankMap = new LinkedHashMap<>(accountsPerBank);
            List<BankAccount> allList = new ArrayList<>(accountsPerBank);
            List<BankAccount> bizList = new ArrayList<>();
            List<BankAccount> retList = new ArrayList<>();

            int businessTarget = Math.max(1, (int) Math.round(accountsPerBank * businessRatio));

            for (int a = 0; a < accountsPerBank; a++) {
                String accountId = String.format("%s-%04d", bankId, a + 1);
                String customerName = FIRST_NAMES[rng.nextInt(FIRST_NAMES.length)]
                        + " " + LAST_NAMES[rng.nextInt(LAST_NAMES.length)];

                AccountType type = (a < businessTarget) ? AccountType.BUSINESS : AccountType.RETAIL;
                long balanceLong = (maxBal == minBal) ? minBal : rng.nextLong(minBal, maxBal + 1);
                BigDecimal initialBalance = BigDecimal.valueOf(balanceLong).setScale(2, RoundingMode.HALF_UP);
                long createdAgeSec = rng.nextLong(30L * 86400L, 365L * 86400L);

                BankAccount account = new BankAccount(
                        bankId,
                        accountId,
                        customerName,
                        initialBalance,
                        type,
                        nowEpochSec - createdAgeSec,
                        AccountStatus.ACTIVE);

                bankMap.put(accountId, account);
                allList.add(account);
                if (type == AccountType.BUSINESS) {
                    bizList.add(account);
                } else {
                    retList.add(account);
                }
            }

            ledgers.put(bankId, Collections.unmodifiableMap(bankMap));
            accountsByBank.put(bankId, Collections.unmodifiableList(allList));
            businessAccountsByBank.put(bankId, Collections.unmodifiableList(bizList));
            retailAccountsByBank.put(bankId, Collections.unmodifiableList(retList));
        }

        return Collections.unmodifiableList(ids);
    }

    private static String formatBankId(int index) {
        if (index < 26) {
            return "BANK_" + (char) ('A' + index);
        }
        return "BANK_" + (index + 1);
    }

    public List<String> getBankIds() {
        return bankIds;
    }

    public List<BankAccount> getAccounts(String bankId) {
        return accountsByBank.getOrDefault(bankId, List.of());
    }

    public List<BankAccount> getBusinessAccounts(String bankId) {
        return businessAccountsByBank.getOrDefault(bankId, List.of());
    }

    public List<BankAccount> getRetailAccounts(String bankId) {
        return retailAccountsByBank.getOrDefault(bankId, List.of());
    }

    public BankAccount getAccount(String bankId, String accountId) {
        Map<String, BankAccount> bankMap = ledgers.get(bankId);
        return (bankMap == null) ? null : bankMap.get(accountId);
    }

    public boolean freezeAccount(String bankId, String accountId) {
        BankAccount account = getAccount(bankId, accountId);
        if (account == null) {
            return false;
        }
        account.setStatus(AccountStatus.FROZEN);
        return true;
    }

    public boolean unfreezeAccount(String bankId, String accountId) {
        BankAccount account = getAccount(bankId, accountId);
        if (account == null) {
            return false;
        }
        account.setStatus(AccountStatus.ACTIVE);
        return true;
    }

    /**
     * Executes an atomic, deadlock-free transfer between two accounts.
     * Blocks outbound transfers from {@code FROZEN} accounts and auto-refills
     * {@code ACTIVE} accounts that dip below {@code auto-refill-floor-inr}.
     */
    public TransferResult executeTransfer(
            String fromBank,
            String fromAccountId,
            String toBank,
            String toAccountId,
            BigDecimal amountInr,
            String rail) {

        long epochSec = Instant.now().getEpochSecond();
        String eventId = "TX-" + txSequence.incrementAndGet();

        if (amountInr == null || amountInr.compareTo(BigDecimal.ZERO) <= 0
                || fromBank == null || toBank == null
                || fromAccountId == null || toAccountId == null
                || (fromBank.equals(toBank) && fromAccountId.equals(toAccountId))) {
            return new TransferResult(eventId, TransferStatus.INVALID_TRANSFER,
                    fromBank, toBank, amountInr, rail, epochSec);
        }

        BankAccount from = getAccount(fromBank, fromAccountId);
        BankAccount to = getAccount(toBank, toAccountId);
        if (from == null || to == null) {
            return new TransferResult(eventId, TransferStatus.ACCOUNT_NOT_FOUND,
                    fromBank, toBank, amountInr, rail, epochSec);
        }

        // Deterministic lock ordering prevents deadlocks on concurrent opposite transfers
        String fromKey = fromBank + ":" + fromAccountId;
        String toKey = toBank + ":" + toAccountId;
        BankAccount first = fromKey.compareTo(toKey) <= 0 ? from : to;
        BankAccount second = (first == from) ? to : from;

        first.getLock().lock();
        second.getLock().lock();
        TransferResult result;
        try {
            if (from.getStatusUnsafe() == AccountStatus.FROZEN) {
                return new TransferResult(eventId, TransferStatus.BLOCKED_FROZEN,
                        fromBank, toBank, amountInr, rail, epochSec);
            }

            BigDecimal fromBalance = from.getBalanceUnsafe();
            if (fromBalance.compareTo(amountInr) < 0) {
                return new TransferResult(eventId, TransferStatus.INSUFFICIENT_FUNDS,
                        fromBank, toBank, amountInr, rail, epochSec);
            }

            BigDecimal updatedFromBalance = fromBalance.subtract(amountInr);

            // Auto-refill ONLY ACTIVE accounts dipping below floor so 100 TPS runs never stall
            BigDecimal refillFloor = BigDecimal.valueOf(properties.getSim().getAutoRefillFloorInr());
            if (updatedFromBalance.compareTo(refillFloor) < 0) {
                BigDecimal refillAmount = BigDecimal.valueOf(properties.getSim().getAutoRefillAmountInr());
                updatedFromBalance = updatedFromBalance.add(refillAmount);
            }

            from.setBalanceUnsafe(updatedFromBalance);
            to.setBalanceUnsafe(to.getBalanceUnsafe().add(amountInr));

            result = new TransferResult(eventId, TransferStatus.SUCCESS,
                    fromBank, toBank, amountInr, rail, epochSec);
        } finally {
            second.getLock().unlock();
            first.getLock().unlock();
        }

        Consumer<ExecutedTransfer> listener = this.transferListener;
        if (listener != null) {
            listener.accept(new ExecutedTransfer(
                    eventId, fromBank, fromAccountId, toBank, toAccountId,
                    amountInr.doubleValue(), rail, epochSec));
        }
        return result;
    }
}
