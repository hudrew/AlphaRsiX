import hashlib
import json

import pytest

from alpharsix_research.evaluation.build_calendar_impact import MINUTE, build


def evidence(tmp, gap=False):
    event_path, review_path = tmp / "events.jsonl", tmp / "review.json"
    events, bars = [], ["closeUtcMs,open,high,low,close"]
    base = 1_700_000_040_000
    for i in range(21):
        at = base + i * 180 * MINUTE
        events.append({"eventId": f"E{i}", "category": "NFP", "currency": "USD",
                       "eventUtcMs": at, "source": "OFFICIAL_RELEASE",
                       "sourceUrl": "https://example.invalid/fixture", "symbols": ["XAUUSD"]})
        for j in range(-14, 61):
            if gap and i < 2 and j == 3:
                continue
            high, low = (110, 90) if j > 0 else (102, 98)
            if j > 15:
                high, low = 115, 85
            bars.append(f"{at+j*MINUTE},100,{high},{low},100")
    event_bytes = ("\n".join(map(json.dumps, events)) + "\n").encode()
    bar_bytes = ("\n".join(bars) + "\n").encode()
    event_path.write_bytes(event_bytes)
    (tmp / "XAUUSD.csv").write_bytes(bar_bytes)
    doc = {"schema": "alpharsix-calendar-impact-review-v1", "approved": True,
           "producer": "fixture-producer", "reviewer": "fixture-reviewer", "reviewId": "fixture",
           "cutoffUtcMs": events[-1]["eventUtcMs"] + 60 * MINUTE,
           "eventsSha256": hashlib.sha256(event_bytes).hexdigest(),
           "bars": {"XAUUSD": {"source": "BROKER_NATIVE_REAL",
                               "sha256": hashlib.sha256(bar_bytes).hexdigest()}}}
    doc["reviewedAtUtcMs"] = doc["cutoffUtcMs"] + MINUTE
    review_path.write_text(json.dumps(doc))
    return review_path, event_path


def test_complete_event_measurements(tmp_path):
    review, events = evidence(tmp_path)
    row, = build(review, events, tmp_path)["rows"]
    assert row == {"symbol": "XAUUSD", "category": "NFP", "currency": "USD", "samples": 21,
                   "median15m": 20.0, "p9015m": 20.0, "median1h": 30.0, "p901h": 30.0,
                   "dualSweeps15m": 21, "dualSweeps1h": 21}


def test_gaps_do_not_count_as_samples(tmp_path):
    review, events = evidence(tmp_path, gap=True)
    with pytest.raises(ValueError, match="enough"):
        build(review, events, tmp_path)


def test_changed_inputs_fail_closed(tmp_path):
    review, events = evidence(tmp_path)
    with (tmp_path / "XAUUSD.csv").open("a") as out:
        out.write("1701000000000,100,110,90,100\n")
    with pytest.raises(ValueError, match="M1 bytes differ"):
        build(review, events, tmp_path)
