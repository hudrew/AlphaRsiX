package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class DialogueResearchCard {
    private static final Set<String> KEYS = Set.of("symbol", "observationSeconds", "outcomeSeconds",
            "thresholdMinUsd", "thresholdStepUsd", "thresholdMaxUsd", "direction", "priceLevelMode",
            "quoteAgeMs", "delayMs", "commissionUsd", "slippageUsd");
    private static final Pattern OTHER_SYMBOL = Pattern.compile("(?i)\\b(?:[A-Z]{3}(?:USD|JPY|GBP|EUR)|BTC|ETH)\\b");
    private static final Pattern SECONDS = Pattern.compile("(?<![0-9.])([0-9]{1,4})(?:\\.([0-9]+))?\\s*(?:秒|s\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern AFTER = Pattern.compile("之后|未来|随后|接下来|后续|后(?=\\s*[0-9])");
    private static final Pattern DOLLARS = Pattern.compile("超过\\s*([0-9]{1,4}(?:\\.[0-9]{1,2})?)\\s*(?:美元|USD)", Pattern.CASE_INSENSITIVE);

    private DialogueResearchCard() {}

    record Extraction(DialogueResearchService.Draft draft, boolean observationExplicit,
                      boolean outcomeExplicit, boolean directionExplicit) {}

    static DialogueResearchService.Draft draft(String question) {
        return extract(question).draft();
    }

    static Extraction extract(String question) {
        if (question == null || question.isBlank() || question.length() > 600) {
            throw bad("请输入 1–600 字的研究问题");
        }
        if (!question.contains("黄金") && !question.toUpperCase(java.util.Locale.ROOT).contains("XAUUSD")) {
            throw bad("首期模板只支持黄金 XAUUSD.s；可手填研究卡");
        }
        if (OTHER_SYMBOL.matcher(question).results().anyMatch(m -> !"XAUUSD".equalsIgnoreCase(m.group()))
                || question.matches("(?s).*(白银|比特币|以太坊|跨品种|持仓量|机器学习|实盘下单|反向开仓|反转|反弹|均值回归|绝对价位|整数关口).*")) {
            throw bad("当前模板不支持其他品种、指定关口分组或非顺势规则；可手填已有模板");
        }
        String[] windows = AFTER.split(question.replaceAll("过去\\s*15\\s*分钟(?:内)?(?:的)?(?:价格)?区间", "价位"), 2);
        var review = new ArrayList<String>();
        int observation = seconds(windows[0], 5, Set.of(5, 10), "观察窗", review);
        int outcome = windows.length == 2 ? seconds(windows[1], 10, Set.of(10, 30), "结果窗", review) : 10;
        if (windows.length == 1) review.add("未识别到明确的结果窗，草稿暂填 10 秒。");
        String direction = question.matches("(?s).*(只看上涨|仅看上涨|只做多).*") ? "LONG"
                : question.matches("(?s).*(只看下跌|仅看下跌|只做空).*") ? "SHORT" : "BOTH";
        var threshold = DOLLARS.matcher(question);
        double min = 0.5, max = 2;
        if (threshold.find()) {
            min = Double.parseDouble(threshold.group(1));
            max = min;
            if (min < 0.01 || min > 100 || threshold.find()) throw bad("请在研究卡中填写单一阈值或阈值网格");
        } else {
            review.add("0.5–2 USD 是演示网格，不是模型或系统推荐值。");
        }
        review.add("价位默认使用触发前 15 分钟区间；请确认方向、网格和模拟成本。");
        var draft = new DialogueResearchService.Draft(new DialogueTickReplay.Card("XAUUSD.s", observation, outcome,
                min, .5, max, direction, "RANGE_15M", 1000, 250, 0, .05), List.copyOf(review), "LOCAL_TEMPLATE");
        return new Extraction(draft, SECONDS.matcher(windows[0]).find(),
                windows.length == 2 && SECONDS.matcher(windows[1]).find(),
                !"BOTH".equals(direction) || question.matches("(?s).*(双向|涨跌都看|多空都看|上涨和下跌).*"));
    }

    private static int seconds(String phrase, int fallback, Set<Integer> allowed, String label, List<String> review) {
        if (phrase.matches("(?s).*[0-9]\\s*(?:分钟|小时|毫秒|min|hour).*")) {
            throw bad("当前模板只支持秒级" + label);
        }
        var matcher = SECONDS.matcher(phrase);
        var values = new ArrayList<Integer>();
        while (matcher.find()) {
            int seconds = Integer.parseInt(matcher.group(1));
            if (matcher.group(2) != null || !allowed.contains(seconds)) throw bad("当前模板不支持这个" + label);
            if (!values.contains(seconds)) values.add(seconds);
        }
        if (values.isEmpty()) review.add(label + "未指定，草稿暂填 " + fallback + " 秒。");
        if (values.size() > 1) review.add(label + "有多个选项，本次先填 " + values.getFirst() + " 秒；其他选项另建版本。");
        return values.isEmpty() ? fallback : values.getFirst();
    }

    static DialogueTickReplay.Card parse(Object candidate) {
        if (!(candidate instanceof Map<?, ?> m) || !m.keySet().equals(KEYS)) throw bad("研究卡缺少字段或含未知字段");
        String symbol = string(m.get("symbol"), Set.of("XAUUSD.s"));
        int observation = integer(m.get("observationSeconds"), 5, 10);
        int outcome = integer(m.get("outcomeSeconds"), 10, 30);
        if ((observation != 5 && observation != 10) || (outcome != 10 && outcome != 30)) throw bad("不支持的秒数");
        double min = usd(m.get("thresholdMinUsd"), .01, 100);
        double step = usd(m.get("thresholdStepUsd"), .01, 100);
        double max = usd(m.get("thresholdMaxUsd"), min, 100);
        var card = new DialogueTickReplay.Card(symbol, observation, outcome, min, step, max,
                string(m.get("direction"), Set.of("BOTH", "LONG", "SHORT")),
                string(m.get("priceLevelMode"), Set.of("RANGE_15M")),
                integer(m.get("quoteAgeMs"), 100, 2000), integer(m.get("delayMs"), 0, 2000),
                usd(m.get("commissionUsd"), 0, 10), usd(m.get("slippageUsd"), 0, 10));
        try {
            DialogueTickReplay.validate(card);
        } catch (IllegalArgumentException ex) {
            throw bad("阈值网格必须整步且不超过 20 格");
        }
        return card;
    }

    private static String string(Object raw, Set<String> allowed) {
        if (!(raw instanceof String s) || !allowed.contains(s)) throw bad("不支持的研究卡选项");
        return s;
    }

    private static int integer(Object raw, int low, int high) {
        double n = number(raw, low, high);
        if (n != Math.rint(n)) throw bad("秒数和毫秒必须为整数");
        return (int)n;
    }

    private static double usd(Object raw, double low, double high) {
        double n = number(raw, low, high);
        if (Math.abs(n * 100 - Math.rint(n * 100)) > 1e-7) throw bad("USD 金额最多两位小数");
        return n == 0 ? 0 : n;
    }

    private static double number(Object raw, double low, double high) {
        if (!(raw instanceof Number n) || !Double.isFinite(n.doubleValue())
                || n.doubleValue() < low || n.doubleValue() > high) throw bad("研究卡数值超出允许范围");
        return n.doubleValue();
    }

    static BizException bad(String message) {
        return new BizException(ErrorCode.BAD_REQUEST, message);
    }
}
