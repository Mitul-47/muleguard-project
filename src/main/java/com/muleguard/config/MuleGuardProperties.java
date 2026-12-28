package com.muleguard.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed configuration properties for MuleGuard bound from {@code muleguard.*}
 * in {@code application.properties} and {@code .env}.
 */
@ConfigurationProperties(prefix = "muleguard")
public class MuleGuardProperties {

    private Sim sim = new Sim();
    private Graph graph = new Graph();
    private Ws ws = new Ws();
    private Ml ml = new Ml();
    private Privacy privacy = new Privacy();
    private Policy policy = new Policy();
    private Security security = new Security();
    private Cors cors = new Cors();
    private Switchcore switchcore = new Switchcore();

    public Sim getSim() {
        return sim;
    }

    public void setSim(Sim sim) {
        this.sim = sim;
    }

    public Graph getGraph() {
        return graph;
    }

    public void setGraph(Graph graph) {
        this.graph = graph;
    }

    public Ws getWs() {
        return ws;
    }

    public void setWs(Ws ws) {
        this.ws = ws;
    }

    public Ml getMl() {
        return ml;
    }

    public void setMl(Ml ml) {
        this.ml = ml;
    }

    public Privacy getPrivacy() {
        return privacy;
    }

    public void setPrivacy(Privacy privacy) {
        this.privacy = privacy;
    }

    public Policy getPolicy() {
        return policy;
    }

    public void setPolicy(Policy policy) {
        this.policy = policy;
    }

    public Security getSecurity() {
        return security;
    }

    public void setSecurity(Security security) {
        this.security = security;
    }

    public Cors getCors() {
        return cors;
    }

    public void setCors(Cors cors) {
        this.cors = cors;
    }

    public Switchcore getSwitchcore() {
        return switchcore;
    }

    public void setSwitchcore(Switchcore switchcore) {
        this.switchcore = switchcore;
    }

    public static class Sim {
        private int bankCount = 6;
        private int accountsPerBank = 200;
        private int targetTps = 100;
        private long initialBalanceMinInr = 50_000L;
        private long initialBalanceMaxInr = 500_000L;
        private long autoRefillFloorInr = 10_000L;
        private long autoRefillAmountInr = 100_000L;
        private double businessAccountRatio = 0.05;
        private double normalMicroWeight = 0.65;
        private long normalMicroMaxInr = 2_500L;
        private double normalMidWeight = 0.25;
        private long normalMidMaxInr = 15_000L;
        private double normalHighWeight = 0.08;
        private long normalHighMaxInr = 75_000L;
        private double normalLargeWeight = 0.02;
        private long normalLargeMaxInr = 250_000L;
        private long backgroundPassThroughCooldownSeconds = 1800L;
        private double backgroundConsumerPayerRatio = 0.65;

        public int getBankCount() {
            return bankCount;
        }

        public void setBankCount(int bankCount) {
            this.bankCount = bankCount;
        }

        public int getAccountsPerBank() {
            return accountsPerBank;
        }

        public void setAccountsPerBank(int accountsPerBank) {
            this.accountsPerBank = accountsPerBank;
        }

        public int getTargetTps() {
            return targetTps;
        }

        public void setTargetTps(int targetTps) {
            this.targetTps = targetTps;
        }

        public long getInitialBalanceMinInr() {
            return initialBalanceMinInr;
        }

        public void setInitialBalanceMinInr(long initialBalanceMinInr) {
            this.initialBalanceMinInr = initialBalanceMinInr;
        }

        public long getInitialBalanceMaxInr() {
            return initialBalanceMaxInr;
        }

        public void setInitialBalanceMaxInr(long initialBalanceMaxInr) {
            this.initialBalanceMaxInr = initialBalanceMaxInr;
        }

        public long getAutoRefillFloorInr() {
            return autoRefillFloorInr;
        }

        public void setAutoRefillFloorInr(long autoRefillFloorInr) {
            this.autoRefillFloorInr = autoRefillFloorInr;
        }

        public long getAutoRefillAmountInr() {
            return autoRefillAmountInr;
        }

        public void setAutoRefillAmountInr(long autoRefillAmountInr) {
            this.autoRefillAmountInr = autoRefillAmountInr;
        }

        public double getBusinessAccountRatio() {
            return businessAccountRatio;
        }

        public void setBusinessAccountRatio(double businessAccountRatio) {
            this.businessAccountRatio = businessAccountRatio;
        }

        public double getNormalMicroWeight() {
            return normalMicroWeight;
        }

        public void setNormalMicroWeight(double normalMicroWeight) {
            this.normalMicroWeight = normalMicroWeight;
        }

        public long getNormalMicroMaxInr() {
            return normalMicroMaxInr;
        }

        public void setNormalMicroMaxInr(long normalMicroMaxInr) {
            this.normalMicroMaxInr = normalMicroMaxInr;
        }

        public double getNormalMidWeight() {
            return normalMidWeight;
        }

        public void setNormalMidWeight(double normalMidWeight) {
            this.normalMidWeight = normalMidWeight;
        }

        public long getNormalMidMaxInr() {
            return normalMidMaxInr;
        }

        public void setNormalMidMaxInr(long normalMidMaxInr) {
            this.normalMidMaxInr = normalMidMaxInr;
        }

        public double getNormalHighWeight() {
            return normalHighWeight;
        }

        public void setNormalHighWeight(double normalHighWeight) {
            this.normalHighWeight = normalHighWeight;
        }

        public long getNormalHighMaxInr() {
            return normalHighMaxInr;
        }

        public void setNormalHighMaxInr(long normalHighMaxInr) {
            this.normalHighMaxInr = normalHighMaxInr;
        }

        public double getNormalLargeWeight() {
            return normalLargeWeight;
        }

        public void setNormalLargeWeight(double normalLargeWeight) {
            this.normalLargeWeight = normalLargeWeight;
        }

        public long getNormalLargeMaxInr() {
            return normalLargeMaxInr;
        }

        public void setNormalLargeMaxInr(long normalLargeMaxInr) {
            this.normalLargeMaxInr = normalLargeMaxInr;
        }

        public long getBackgroundPassThroughCooldownSeconds() {
            return backgroundPassThroughCooldownSeconds;
        }

        public void setBackgroundPassThroughCooldownSeconds(long backgroundPassThroughCooldownSeconds) {
            this.backgroundPassThroughCooldownSeconds = backgroundPassThroughCooldownSeconds;
        }

        public double getBackgroundConsumerPayerRatio() {
            return backgroundConsumerPayerRatio;
        }

        public void setBackgroundConsumerPayerRatio(double backgroundConsumerPayerRatio) {
            this.backgroundConsumerPayerRatio = backgroundConsumerPayerRatio;
        }
    }

    public static class Graph {
        private int windowSeconds = 1800;
        private int maxCycleDepth = 3;
        private double defaultMedianInr = 2000.0;

        public int getWindowSeconds() {
            return windowSeconds;
        }

        public void setWindowSeconds(int windowSeconds) {
            this.windowSeconds = windowSeconds;
        }

        public int getMaxCycleDepth() {
            return maxCycleDepth;
        }

        public void setMaxCycleDepth(int maxCycleDepth) {
            this.maxCycleDepth = maxCycleDepth;
        }

        public double getDefaultMedianInr() {
            return defaultMedianInr;
        }

        public void setDefaultMedianInr(double defaultMedianInr) {
            this.defaultMedianInr = defaultMedianInr;
        }
    }

    public static class Ws {
        private int maxNormalEdgesPerSec = 12;
        private long metricsIntervalMs = 250L;

        public int getMaxNormalEdgesPerSec() {
            return maxNormalEdgesPerSec;
        }

        public void setMaxNormalEdgesPerSec(int maxNormalEdgesPerSec) {
            this.maxNormalEdgesPerSec = maxNormalEdgesPerSec;
        }

        public long getMetricsIntervalMs() {
            return metricsIntervalMs;
        }

        public void setMetricsIntervalMs(long metricsIntervalMs) {
            this.metricsIntervalMs = metricsIntervalMs;
        }
    }

    public static class Ml {
        private String modelLocation = "classpath:mule_xgb.json";
        private double watchThreshold = 0.60;
        private double freezeThreshold = 0.85;

        public String getModelLocation() {
            return modelLocation;
        }

        public void setModelLocation(String modelLocation) {
            this.modelLocation = modelLocation;
        }

        public double getWatchThreshold() {
            return watchThreshold;
        }

        public void setWatchThreshold(double watchThreshold) {
            this.watchThreshold = watchThreshold;
        }

        public double getFreezeThreshold() {
            return freezeThreshold;
        }

        public void setFreezeThreshold(double freezeThreshold) {
            this.freezeThreshold = freezeThreshold;
        }
    }

    public static class Privacy {
        private String hmacSalt = "";

        public String getHmacSalt() {
            return hmacSalt;
        }

        public void setHmacSalt(String hmacSalt) {
            this.hmacSalt = hmacSalt;
        }
    }

    public static class Policy {
        private double autoFreezeMinWindowVolumeInr = 0.0;
        private int rapidCollectorInCountThreshold = 20;
        private int rapidCollectorMaxOutCount = 4;
        private int repeatedWatchEscalationCount = 2;
        private long repeatedWatchWindowSeconds = 1800L;
        private double repeatedWatchMinPeakScore = 0.0;
        private int maxTrackedWatchAccounts = 50_000;
        private java.util.List<String> allowlistedPayees = new java.util.ArrayList<>();

        public double getAutoFreezeMinWindowVolumeInr() {
            return autoFreezeMinWindowVolumeInr;
        }

        public void setAutoFreezeMinWindowVolumeInr(double autoFreezeMinWindowVolumeInr) {
            this.autoFreezeMinWindowVolumeInr = autoFreezeMinWindowVolumeInr;
        }

        public int getRapidCollectorInCountThreshold() {
            return rapidCollectorInCountThreshold;
        }

        public void setRapidCollectorInCountThreshold(int rapidCollectorInCountThreshold) {
            this.rapidCollectorInCountThreshold = rapidCollectorInCountThreshold;
        }

        public int getRapidCollectorMaxOutCount() {
            return rapidCollectorMaxOutCount;
        }

        public void setRapidCollectorMaxOutCount(int rapidCollectorMaxOutCount) {
            this.rapidCollectorMaxOutCount = rapidCollectorMaxOutCount;
        }

        public int getRepeatedWatchEscalationCount() {
            return repeatedWatchEscalationCount;
        }

        public void setRepeatedWatchEscalationCount(int repeatedWatchEscalationCount) {
            this.repeatedWatchEscalationCount = repeatedWatchEscalationCount;
        }

        public long getRepeatedWatchWindowSeconds() {
            return repeatedWatchWindowSeconds;
        }

        public void setRepeatedWatchWindowSeconds(long repeatedWatchWindowSeconds) {
            this.repeatedWatchWindowSeconds = repeatedWatchWindowSeconds;
        }

        public double getRepeatedWatchMinPeakScore() {
            return repeatedWatchMinPeakScore;
        }

        public void setRepeatedWatchMinPeakScore(double repeatedWatchMinPeakScore) {
            this.repeatedWatchMinPeakScore = repeatedWatchMinPeakScore;
        }

        public int getMaxTrackedWatchAccounts() {
            return maxTrackedWatchAccounts;
        }

        public void setMaxTrackedWatchAccounts(int maxTrackedWatchAccounts) {
            this.maxTrackedWatchAccounts = maxTrackedWatchAccounts;
        }

        public java.util.List<String> getAllowlistedPayees() {
            return allowlistedPayees;
        }

        public void setAllowlistedPayees(java.util.List<String> allowlistedPayees) {
            this.allowlistedPayees = allowlistedPayees;
        }
    }

    public static class Security {
        private boolean requireApiKey = false;
        private String apiKey = "";

        public boolean isRequireApiKey() {
            return requireApiKey;
        }

        public void setRequireApiKey(boolean requireApiKey) {
            this.requireApiKey = requireApiKey;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }
    }

    public static class Cors {
        private java.util.List<String> allowedOrigins =
                new java.util.ArrayList<>(java.util.List.of("http://localhost:5173", "http://127.0.0.1:5173"));

        public java.util.List<String> getAllowedOrigins() {
            return allowedOrigins;
        }

        public void setAllowedOrigins(java.util.List<String> allowedOrigins) {
            this.allowedOrigins = allowedOrigins;
        }
    }

    public static class Switchcore {
        private int idempotencyCacheSize = 10_000;
        private long idempotencyTtlSeconds = 300L;
        private int maxTrackedSingleBanks = 64;

        public int getIdempotencyCacheSize() {
            return idempotencyCacheSize;
        }

        public void setIdempotencyCacheSize(int idempotencyCacheSize) {
            this.idempotencyCacheSize = idempotencyCacheSize;
        }

        public long getIdempotencyTtlSeconds() {
            return idempotencyTtlSeconds;
        }

        public void setIdempotencyTtlSeconds(long idempotencyTtlSeconds) {
            this.idempotencyTtlSeconds = idempotencyTtlSeconds;
        }

        public int getMaxTrackedSingleBanks() {
            return maxTrackedSingleBanks;
        }

        public void setMaxTrackedSingleBanks(int maxTrackedSingleBanks) {
            this.maxTrackedSingleBanks = maxTrackedSingleBanks;
        }
    }
}
