from alpharsix_rsi.harness.orchestration.memory_store import find_duplicate_failed_lesson


def test_chinese_ngram_dedup_catches_paraphrased_hypothesis() -> None:
    failed_lessons = [
        {
            "target_slot": "L2_DSL",
            "summary_text": "在亚洲盘收紧点差与ATR比值过滤阈值",
            "actionable_rule": "当点差占比高于0.30时拦截亚盘开仓信号",
        }
    ]
    # Paraphrased Chinese hypothesis with minor wording tweaks must still show high similarity
    is_dup, sim, _ = find_duplicate_failed_lesson(
        target_slot="L2_DSL",
        title="在亚洲盘收紧点差与ATR比值过滤阈值",
        proposed_change="当点差占比高于0.30时拦截亚盘开仓",
        failed_lessons=failed_lessons,
        threshold=0.65,
    )
    assert is_dup is True
    assert sim >= 0.65

    # Clearly different Chinese hypothesis must NOT be flagged as duplicate
    is_dup2, sim2, _ = find_duplicate_failed_lesson(
        target_slot="L2_DSL",
        title="在高波动纽约重叠时段引入移动止损保护",
        proposed_change="浮盈超过1.5R后将止损上移至保本位",
        failed_lessons=failed_lessons,
        threshold=0.65,
    )
    assert is_dup2 is False
    assert sim2 < 0.30
