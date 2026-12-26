package com.muleguard.privacy;

/**
 * Zero-PII transfer event permitted to cross from {@code com.muleguard.bank}
 * into {@code switchcore}, {@code graph}, and {@code ml}.
 */
public record TokenizedTransferEvent(
        String eventId,
        String fromToken,
        String toToken,
        String fromBank,
        String toBank,
        double amountInr,
        String rail,
        long epochSec) {
}
