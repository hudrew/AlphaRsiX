package com.quant.alpharsix.engine.config;

import com.quant.alpharsix.common.enums.BrokerTimeZoneMode;
import com.quant.alpharsix.common.enums.DailyRolloverMode;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.model.InstrumentSpec;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

/**
 * Top-level engine configuration supporting 3-layer inheritance:
 * global defaults -> profiles (4 InstrumentProfiles) -> symbolOverrides.
 */
public class AlpharsixEngineConfig {
    private String engineVersion = "1.0.0";
    private BrokerTimeZoneMode brokerTimeZoneMode = BrokerTimeZoneMode.US_DST_EET;
    private int brokerFixedOffsetHours = 2;
    private String brokerCustomZoneId = "Europe/Helsinki";
    private DailyRolloverMode dailyRolloverMode = DailyRolloverMode.NY_CLOSE;
    private int marketGapResetSec = 300;
    private int reopenGuardSec = 300;
    private int newsBlackoutBeforeSec = 300;
    private int newsBlackoutAfterSec = 300;
    private double inSampleRatio = 0.6667;

    private MicroAlpharsixConfig micro = new MicroAlpharsixConfig();
    private BarAlpharsixConfig bar = new BarAlpharsixConfig();
    private Map<InstrumentProfile, ProfileOverride> profiles = new EnumMap<>(InstrumentProfile.class);
    private Map<String, ProfileOverride> symbolOverrides = new HashMap<>();

    public static AlpharsixEngineConfig defaults() {
        return new AlpharsixEngineConfig();
    }

    /**
     * Resolve effective symbol configuration via 3-layer inheritance.
     */
    public ResolvedEngineConfig resolveFor(InstrumentSpec spec) {
        MicroAlpharsixConfig resolvedMicro = micro != null ? micro.copy() : new MicroAlpharsixConfig();
        BarAlpharsixConfig resolvedBar = bar != null ? bar.copy() : new BarAlpharsixConfig();

        if (profiles != null && spec.profile() != null) {
            ProfileOverride po = profiles.get(spec.profile());
            if (po != null) {
                po.applyTo(resolvedMicro, resolvedBar);
            }
        }
        if (symbolOverrides != null) {
            ProfileOverride so = symbolOverrides.get(spec.symbol());
            if (so != null) {
                so.applyTo(resolvedMicro, resolvedBar);
            }
        }
        return new ResolvedEngineConfig(
                engineVersion,
                dailyRolloverMode,
                marketGapResetSec,
                reopenGuardSec,
                resolvedMicro,
                resolvedBar
        );
    }

    public record ResolvedEngineConfig(
            String engineVersion,
            DailyRolloverMode dailyRolloverMode,
            int marketGapResetSec,
            int reopenGuardSec,
            MicroAlpharsixConfig micro,
            BarAlpharsixConfig bar
    ) {}

    public String getEngineVersion() { return engineVersion; }
    public void setEngineVersion(String engineVersion) { this.engineVersion = engineVersion; }
    public BrokerTimeZoneMode getBrokerTimeZoneMode() { return brokerTimeZoneMode; }
    public void setBrokerTimeZoneMode(BrokerTimeZoneMode brokerTimeZoneMode) { this.brokerTimeZoneMode = brokerTimeZoneMode; }
    public int getBrokerFixedOffsetHours() { return brokerFixedOffsetHours; }
    public void setBrokerFixedOffsetHours(int brokerFixedOffsetHours) { this.brokerFixedOffsetHours = brokerFixedOffsetHours; }
    public String getBrokerCustomZoneId() { return brokerCustomZoneId; }
    public void setBrokerCustomZoneId(String brokerCustomZoneId) { this.brokerCustomZoneId = brokerCustomZoneId; }
    public DailyRolloverMode getDailyRolloverMode() { return dailyRolloverMode; }
    public void setDailyRolloverMode(DailyRolloverMode dailyRolloverMode) { this.dailyRolloverMode = dailyRolloverMode; }
    public int getMarketGapResetSec() { return marketGapResetSec; }
    public void setMarketGapResetSec(int marketGapResetSec) { this.marketGapResetSec = marketGapResetSec; }
    public int getReopenGuardSec() { return reopenGuardSec; }
    public void setReopenGuardSec(int reopenGuardSec) { this.reopenGuardSec = reopenGuardSec; }
    public int getNewsBlackoutBeforeSec() { return newsBlackoutBeforeSec; }
    public void setNewsBlackoutBeforeSec(int newsBlackoutBeforeSec) { this.newsBlackoutBeforeSec = newsBlackoutBeforeSec; }
    public int getNewsBlackoutAfterSec() { return newsBlackoutAfterSec; }
    public void setNewsBlackoutAfterSec(int newsBlackoutAfterSec) { this.newsBlackoutAfterSec = newsBlackoutAfterSec; }
    public double getInSampleRatio() { return inSampleRatio; }
    public void setInSampleRatio(double inSampleRatio) { this.inSampleRatio = inSampleRatio; }
    public MicroAlpharsixConfig getMicro() { return micro; }
    public void setMicro(MicroAlpharsixConfig micro) { this.micro = micro; }
    public BarAlpharsixConfig getBar() { return bar; }
    public void setBar(BarAlpharsixConfig bar) { this.bar = bar; }
    public Map<InstrumentProfile, ProfileOverride> getProfiles() { return profiles; }
    public void setProfiles(Map<InstrumentProfile, ProfileOverride> profiles) { this.profiles = profiles; }
    public Map<String, ProfileOverride> getSymbolOverrides() { return symbolOverrides; }
    public void setSymbolOverrides(Map<String, ProfileOverride> symbolOverrides) { this.symbolOverrides = symbolOverrides; }
}
