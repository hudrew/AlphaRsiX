from alpharsix_rsi.harness.guardrails.mql5_auditor import audit_mql5_slot_source


def test_clean_slot_and_closed_bar_pass_audit() -> None:
    src = """
    // Comment mentioning OrderSend or iClose(_Symbol, PERIOD_M5, 0) must not trigger false positives
    /* Block comment:
       #import "fake.dll"
       Bid > 3600
    */
    bool AlphaAllowEntry(const AlphaMarketFeatures &f, const string direction) {
        double prevClose = iClose(_Symbol, PERIOD_M5, 1);
        int hiIdx = iHighest(_Symbol, PERIOD_M5, MODE_HIGH, 20, 1);
        if (f.atr_pct_rank_60m < 0.15) return false;
        if (f.spread_atr_ratio > 0.35) return false;
        return prevClose > 0.0 && hiIdx >= 1;
    }
    """
    report = audit_mql5_slot_source(src)
    assert report.passed is True
    assert report.violations == []


def test_blocks_dll_lookahead_order_and_absolute_price() -> None:
    malicious = """
    #import "evil.dll"
    bool AlphaAllowEntry(const AlphaMarketFeatures &f, const string direction) {
        double nextClose = iClose(_Symbol, PERIOD_M1, -1);
        if (Bid > 3600.5) OrderSend(req, res);
        return true;
    }
    """
    report = audit_mql5_slot_source(malicious)
    assert report.passed is False
    rule_ids = {v.rule_id for v in report.violations}
    assert "NO_DLL_IMPORT" in rule_ids
    assert "NO_LOOKAHEAD_NEGATIVE_SHIFT" in rule_ids
    assert "NO_ABSOLUTE_PRICE_HARDCODE" in rule_ids
    assert "NO_SLOT_ORDER_EXEC" in rule_ids


def test_blocks_multiline_shift_zero_and_macro_obfuscation() -> None:
    sneaky = """
    #define RUN_IT OrderSend
    bool AlphaAllowEntry(const AlphaMarketFeatures &f, const string direction) {
        double cur = iClose(
            _Symbol,
            PERIOD_M5,
            0
        );
        int hi = iHighest(_Symbol, PERIOD_M5, MODE_HIGH, 10, 0);
        return cur > 0.0 && hi >= 0;
    }
    """
    report = audit_mql5_slot_source(sneaky)
    assert report.passed is False
    rule_ids = {v.rule_id for v in report.violations}
    assert "NO_MACRO_OBFUSCATION" in rule_ids
    assert "NO_UNCLOSED_BAR_SHIFT_ZERO" in rule_ids
    shift_zero_lines = [v.line for v in report.violations if v.rule_id == "NO_UNCLOSED_BAR_SHIFT_ZERO"]
    assert len(shift_zero_lines) == 2
