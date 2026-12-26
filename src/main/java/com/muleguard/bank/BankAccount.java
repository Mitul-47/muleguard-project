package com.muleguard.bank;

import java.math.BigDecimal;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Isolated bank account entity owned strictly by {@code com.muleguard.bank}.
 * Contains customer PII and raw balances that must never cross into
 * {@code switchcore}, {@code graph}, or {@code ml}.
 */
public class BankAccount {

    public enum AccountType {
        RETAIL,
        BUSINESS
    }

    public enum AccountStatus {
        ACTIVE,
        FROZEN
    }

    private final String bankId;
    private final String accountId;
    private final String customerName;
    private final AccountType type;
    private final long createdEpochSec;
    private final ReentrantLock lock = new ReentrantLock();

    private BigDecimal balance;
    private AccountStatus status;

    public BankAccount(
            String bankId,
            String accountId,
            String customerName,
            BigDecimal initialBalance,
            AccountType type,
            long createdEpochSec,
            AccountStatus status) {
        this.bankId = bankId;
        this.accountId = accountId;
        this.customerName = customerName;
        this.balance = initialBalance;
        this.type = type;
        this.createdEpochSec = createdEpochSec;
        this.status = status;
    }

    public String getBankId() {
        return bankId;
    }

    public String getAccountId() {
        return accountId;
    }

    public String getCustomerName() {
        return customerName;
    }

    public AccountType getType() {
        return type;
    }

    public long getCreatedEpochSec() {
        return createdEpochSec;
    }

    public ReentrantLock getLock() {
        return lock;
    }

    public BigDecimal getBalance() {
        lock.lock();
        try {
            return balance;
        } finally {
            lock.unlock();
        }
    }

    public AccountStatus getStatus() {
        lock.lock();
        try {
            return status;
        } finally {
            lock.unlock();
        }
    }

    public void setStatus(AccountStatus status) {
        lock.lock();
        try {
            this.status = status;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Package-private helper called while holding {@link #lock}.
     */
    BigDecimal getBalanceUnsafe() {
        return balance;
    }

    /**
     * Package-private helper called while holding {@link #lock}.
     */
    void setBalanceUnsafe(BigDecimal balance) {
        this.balance = balance;
    }

    /**
     * Package-private helper called while holding {@link #lock}.
     */
    AccountStatus getStatusUnsafe() {
        return status;
    }
}
