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


def test_lexical_ast_auditor_blocks_ten_plus_bypass_attempts() -> None:
    # 1. Local variable int s = 0; iClose(..., s)
    r1 = audit_mql5_slot_source("bool f(){ int s = 0; return iClose(_Symbol, PERIOD_M1, s) > 0; }")
    assert not r1.passed and any(v.rule_id == "NO_UNCLOSED_BAR_SHIFT_ZERO" for v in r1.violations)

    # 2. Parenthesized zero shift (0)
    r2 = audit_mql5_slot_source("bool f(){ return iClose(_Symbol, PERIOD_M1, ((0))) > 0; }")
    assert not r2.passed and any(v.rule_id == "NO_UNCLOSED_BAR_SHIFT_ZERO" for v in r2.violations)

    # 3. Arithmetic zero shift (1 - 1)
    r3 = audit_mql5_slot_source("bool f(){ return CopyBuffer(h, 0, 1 - 1, 10, buf) > 0; }")
    assert not r3.passed and any(v.rule_id == "NO_UNCLOSED_BAR_SHIFT_ZERO" for v in r3.violations)

    # 4. Macro numeric alias #define ZERO 0
    r4 = audit_mql5_slot_source("#define ZERO 0\nbool f(){ return iOpen(_Symbol, PERIOD_M1, ZERO) > 0; }")
    assert not r4.passed and any(v.rule_id == "NO_UNCLOSED_BAR_SHIFT_ZERO" for v in r4.violations)

    # 5. Dynamic unguarded variable shift without AlphaSafeShift
    r5 = audit_mql5_slot_source("bool f(int k){ return iHigh(_Symbol, PERIOD_M1, k) > 0; }")
    assert not r5.passed and any(v.rule_id == "NO_UNCLOSED_BAR_SHIFT_ZERO" for v in r5.violations)

    # 5b. Dynamic shift WITH AlphaSafeShift is allowed
    r5b = audit_mql5_slot_source("bool f(int k){ return iHigh(_Symbol, PERIOD_M1, AlphaSafeShift(k)) > 0; }")
    assert r5b.passed

    # 6. Reverse absolute price comparison: 3600 < Bid
    r6 = audit_mql5_slot_source("bool f(){ return 3600.0 < Bid; }")
    assert not r6.passed and any(v.rule_id == "NO_ABSOLUTE_PRICE_HARDCODE" for v in r6.violations)

    # 7. Price alias variable: double p = Bid; if (p > 2800)
    r7 = audit_mql5_slot_source("bool f(){ double p = Bid; if (p > 2800) return false; return true; }")
    assert not r7.passed and any(v.rule_id == "NO_ABSOLUTE_PRICE_HARDCODE" for v in r7.violations)

    # 8. FileWrite / FileOpen sandbox escape
    r8 = audit_mql5_slot_source('bool f(){ int h = FileOpen("x.txt", 1); FileWrite(h, "hi"); return true; }')
    assert not r8.passed and any(v.rule_id == "NO_EXTERNAL_ESCAPE" for v in r8.violations)

    # 9. Unbounded while(true) loop
    r9 = audit_mql5_slot_source("bool f(){ while(true) { } return true; }")
    assert not r9.passed and any(v.rule_id == "NO_UNBOUNDED_LOOP" for v in r9.violations)

    # 10. Unbounded for(;;) loop
    r10 = audit_mql5_slot_source("bool f(){ for(;;) { } return true; }")
    assert not r10.passed and any(v.rule_id == "NO_UNBOUNDED_LOOP" for v in r10.violations)

    # 11. Negative shift via local var
    r11 = audit_mql5_slot_source("bool f(){ int s = -2; return iLow(_Symbol, PERIOD_M1, s) > 0; }")
    assert not r11.passed and any(v.rule_id == "NO_LOOKAHEAD_NEGATIVE_SHIFT" for v in r11.violations)
