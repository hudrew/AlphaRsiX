from alpharsix_rsi.harness.guardrails.mql5_auditor import audit_mql5_slot_source


def test_clean_slot_passes_audit() -> None:
    src = """
    bool AlphaAllowEntry(const AlphaMarketFeatures &f, const string direction) {
        if (f.atr_pct_rank_60m < 0.15) return false;
        if (f.spread_atr_ratio > 0.35) return false;
        return true;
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
