package com.muleguard.graph;

/**
 * Immutable 13-element scale-invariant feature vector extracted by
 * {@link TemporalGraphExtractor}.
 */
public record FeatureVector(float[] features) {

    public static final int FEATURE_COUNT = 13;

    public static final int IDX_U_IN_COUNT = 0;
    public static final int IDX_U_OUT_COUNT = 1;
    public static final int IDX_V_IN_COUNT = 2;
    public static final int IDX_U_UNIQUE_SENDERS = 3;
    public static final int IDX_U_UNIQUE_RECEIVERS = 4;
    public static final int IDX_PASS_THROUGH_SEC = 5;
    public static final int IDX_FORWARD_RATIO = 6;
    public static final int IDX_IS_CROSS_BANK = 7;
    public static final int IDX_DISTINCT_BANKS = 8;
    public static final int IDX_HAS_SHORT_CYCLE = 9;
    public static final int IDX_DORMANCY_GAP_SEC = 10;
    public static final int IDX_LOG_AMOUNT_TO_WINDOW_MEDIAN = 11;
    public static final int IDX_SENDER_AMOUNT_RATIO = 12;

    public static final String[] FEATURE_NAMES = {
            "u_in_count",
            "u_out_count",
            "v_in_count",
            "u_unique_senders",
            "u_unique_receivers",
            "pass_through_sec",
            "forward_ratio",
            "is_cross_bank",
            "distinct_banks",
            "has_short_cycle",
            "dormancy_gap_sec",
            "log_amount_to_window_median",
            "sender_amount_ratio"
    };

    public FeatureVector {
        if (features == null || features.length != FEATURE_COUNT) {
            throw new IllegalArgumentException("Expected " + FEATURE_COUNT + " features");
        }
    }

    public float get(int index) {
        return features[index];
    }
}
