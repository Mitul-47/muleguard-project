package com.muleguard;

import com.muleguard.config.MuleGuardProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@EnableConfigurationProperties(MuleGuardProperties.class)
public class MuleGuardApplication {

    private static final Logger log = LoggerFactory.getLogger(MuleGuardApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(MuleGuardApplication.class, args);
    }

    @Bean
    ApplicationRunner logMuleGuardConfig(MuleGuardProperties props) {
        return args -> {
            MuleGuardProperties.Sim sim = props.getSim();
            MuleGuardProperties.Graph graph = props.getGraph();
            MuleGuardProperties.Ws ws = props.getWs();
            MuleGuardProperties.Ml ml = props.getMl();

            boolean saltConfigured = props.getPrivacy().getHmacSalt() != null
                    && !props.getPrivacy().getHmacSalt().isBlank();

            log.info("MuleGuard Configuration Loaded:");
            log.info("  sim: bankCount={}, accountsPerBank={}, targetTps={}, businessRatio={}",
                    sim.getBankCount(), sim.getAccountsPerBank(), sim.getTargetTps(), sim.getBusinessAccountRatio());
            log.info("  sim.inr: initialBalance=[{}, {}], autoRefill=[floor={}, amount={}]",
                    sim.getInitialBalanceMinInr(), sim.getInitialBalanceMaxInr(),
                    sim.getAutoRefillFloorInr(), sim.getAutoRefillAmountInr());
            log.info("  sim.tiers: micro({}<=₹{}), mid({}<=₹{}), high({}<=₹{}), large({}<=₹{})",
                    sim.getNormalMicroWeight(), sim.getNormalMicroMaxInr(),
                    sim.getNormalMidWeight(), sim.getNormalMidMaxInr(),
                    sim.getNormalHighWeight(), sim.getNormalHighMaxInr(),
                    sim.getNormalLargeWeight(), sim.getNormalLargeMaxInr());
            log.info("  graph: windowSeconds={}, maxCycleDepth={}, defaultMedianInr={}",
                    graph.getWindowSeconds(), graph.getMaxCycleDepth(), graph.getDefaultMedianInr());
            log.info("  ws: maxNormalEdgesPerSec={}, metricsIntervalMs={}",
                    ws.getMaxNormalEdgesPerSec(), ws.getMetricsIntervalMs());
            log.info("  ml: watchThreshold={}, freezeThreshold={}",
                    ml.getWatchThreshold(), ml.getFreezeThreshold());
            log.info("  privacy: hmacSaltConfigured={}", saltConfigured);
        };
    }
}
