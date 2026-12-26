package com.muleguard.graph;

/**
 * Pure-Java immutable edge representation for the sliding-window temporal graph.
 * Contains zero PII and zero Spring dependencies.
 */
public record TransferEdge(
        String fromToken,
        String toToken,
        String fromBank,
        String toBank,
        double amount,
        long epochSec) {
}
