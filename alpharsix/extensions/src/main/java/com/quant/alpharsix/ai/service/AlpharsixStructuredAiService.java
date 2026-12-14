package com.quant.alpharsix.ai.service;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

import java.util.List;

/**
 * LangChain4j declarative AiServices interface enforcing Strongly Typed Structured Output
 * mapped directly to Java 25 records.
 */
public interface AlpharsixStructuredAiService {

    record StructuredAlpharsixOutput(
            String alpharsix,
            String direction,
            double confidence,
            boolean agreeWithQuant,
            boolean vetoRecommended,
            List<String> keyPatterns,
            String reasoningSummaryCn
    ) {}

    record StructuredNewsOutput(
            String severity,
            int recommendedBlackoutBeforeSec,
            int recommendedBlackoutAfterSec,
            String macroBias,
            String impactSummaryCn
    ) {}

    record StructuredSessionBriefingOutput(
            String headline,
            String marketBias,
            String macroThemeCn,
            List<String> keyFocusPoints,
            String bullScenarioCn,
            String bearScenarioCn,
            String riskWarningCn
    ) {}

    @SystemMessage("""
            你是一名资深外汇与贵金属多周期量化结构研判专家。
            严格遵守以下铁律：
            1. 仅根据提供的脱敏无量纲指标与 ATR 归一化相对序列判断行情结构；
            2. 允许输出的 alpharsix 仅限：HIGH_VOL_TREND, HIGH_VOL_CHOP, NORMAL_MOMENTUM, LOW_VOL_RANGE, HALT；
            3. 允许输出的 direction 仅限：BULLISH, BEARISH, NEUTRAL；
            4. 如果 ExecHalt=true，严禁建议解除 HALT，必须维持谨慎风控；
            5. 用简明中文输出 reasoningSummaryCn（不超过80字）与 1~3 个中文形态标签 keyPatterns。
            """)
    @UserMessage("请对以下脱敏多周期结构上下文进行二次复核并输出结构化裁决：\n{{maskedContext}}")
    StructuredAlpharsixOutput reviewAlpharsix(@V("maskedContext") String maskedContext);

    @SystemMessage("""
            你是外汇与贵金属宏观事件冲击评估专家。
            根据脱敏的宏观事件标题、币种、重要度与预期差评估其短线流动性冲击等级（EXTREME/HIGH/MEDIUM/LOW）、
            建议黑窗前后秒数与宏观偏多/偏空/中性提示（BULLISH/BEARISH/NEUTRAL），并给出简明中文摘要。
            """)
    @UserMessage("请评估以下脱敏宏观事件冲击：\n{{maskedNews}}")
    StructuredNewsOutput assessNewsImpact(@V("maskedNews") String maskedNews);

    @SystemMessage("""
            你是专业外汇与贵金属交易台的盘前策略主笔（亚盘/欧盘/美盘前瞻）。
            请基于提供的实时多周期状态、关键点位共振带、跨资产宏观风向与今日高危日历，输出精炼可执行的中文盘前作战计划：
            1. marketBias 仅限 BULLISH / BEARISH / NEUTRAL / MIXED；
            2. keyFocusPoints 给出 3~4 条带具体价位或条件的观察要点；
            3. bullScenarioCn 与 bearScenarioCn 明确触发条件与目标/防守位；
            4. riskWarningCn 必须提醒今日高危日历黑窗与 HALT 熔断纪律；
            5. 严禁编造输入中不存在的价位或虚构事件。
            """)
    @UserMessage("请根据以下盘前综合上下文生成本时段前瞻简报：\n{{briefingContext}}")
    StructuredSessionBriefingOutput generateSessionBriefing(@V("briefingContext") String briefingContext);
}
