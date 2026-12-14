#!/usr/bin/env python3
"""
Free Real-Time Market K-Line Syncer (Yahoo Finance Public Chart API, zero API key required).

Syncs recent real FX & Precious Metals 1-minute K-lines (default: 12h window = 10h warmup + 2h live
so ALL 8 timeframes M1/MICRO, M5, M10, M15, M30, H1, H4, D1 are 100% warmed up simultaneously)
and strictly causal H1/H4/D1 historical warmup bars (closeTimeUtc <= firstTickUtcMs).

Outputs:
  - data/ticks/<SYMBOL>.csv          : MT5-formatted tick CSV (US_DST_EET broker time, atomic replace)
  - data/warmup/<SYMBOL>_{H1,H4,D1}.csv : Real historical closed bars (<= first tick)
  - data/klines_2h/<SYMBOL>_M1_2h.csv   : Clean UTC 1m OHLC CSV for the latest 2 hours

Supports:
  - Concurrent 4-worker fetching (~2-4s per sync cycle)
  - Warmup bar caching (--warmup-refresh-sec 600) so 60s live loops only fetch 1m bars
  - Automatic backend trigger (--trigger-api http://127.0.0.1:8089/api/live/refresh)
  - Continuous live polling mode (--loop-sec 60)
"""

import argparse
import concurrent.futures
import datetime
import json
import os
import sys
import time
import urllib.request
from pathlib import Path

SYMBOL_MAP = {
    "XAUUSD": {"yahoo": "GC=F", "spread_price": 0.20, "decimals": 2},
    "XAGUSD": {"yahoo": "SI=F", "spread_price": 0.025, "decimals": 3},
    "EURUSD": {"yahoo": "EURUSD=X", "spread_price": 0.00008, "decimals": 5},
    "GBPUSD": {"yahoo": "GBPUSD=X", "spread_price": 0.00012, "decimals": 5},
    "USDJPY": {"yahoo": "JPY=X", "spread_price": 0.008, "decimals": 3},
    "AUDUSD": {"yahoo": "AUDUSD=X", "spread_price": 0.00010, "decimals": 5},
    "USDCAD": {"yahoo": "CAD=X", "spread_price": 0.00012, "decimals": 5},
    "USDCHF": {"yahoo": "CHF=X", "spread_price": 0.00012, "decimals": 5},
    "NZDUSD": {"yahoo": "NZDUSD=X", "spread_price": 0.00014, "decimals": 5},
    "EURJPY": {"yahoo": "EURJPY=X", "spread_price": 0.012, "decimals": 3},
    "GBPJPY": {"yahoo": "GBPJPY=X", "spread_price": 0.015, "decimals": 3},
    "EURGBP": {"yahoo": "EURGBP=X", "spread_price": 0.00010, "decimals": 5},
}

DEFAULT_SYMBOLS = ["XAUUSD", "EURUSD", "USDJPY", "GBPJPY"]


def is_us_dst(utc_dt: datetime.datetime) -> bool:
    year = utc_dt.year
    mar1 = datetime.datetime(year, 3, 1, tzinfo=datetime.timezone.utc)
    dst_start = mar1 + datetime.timedelta(days=(6 - mar1.weekday()) % 7 + 7, hours=7)
    nov1 = datetime.datetime(year, 11, 1, tzinfo=datetime.timezone.utc)
    dst_end = nov1 + datetime.timedelta(days=(6 - nov1.weekday()) % 7, hours=6)
    return dst_start <= utc_dt < dst_end


def to_broker_us_dst_eet(utc_sec: int) -> datetime.datetime:
    utc_dt = datetime.datetime.fromtimestamp(utc_sec, datetime.timezone.utc)
    offset_h = 3 if is_us_dst(utc_dt) else 2
    return utc_dt + datetime.timedelta(hours=offset_h)


def fetch_yahoo_ohlc(yahoo_symbol: str, range_str: str, interval: str):
    url = f"https://query1.finance.yahoo.com/v8/finance/chart/{yahoo_symbol}?range={range_str}&interval={interval}"
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=15) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    res = data["chart"]["result"][0]
    timestamps = res.get("timestamp") or []
    quote = res["indicators"]["quote"][0]
    opens = quote.get("open") or []
    highs = quote.get("high") or []
    lows = quote.get("low") or []
    closes = quote.get("close") or []
    bars = []
    for t, o, h, l, c in zip(timestamps, opens, highs, lows, closes):
        if None in (t, o, h, l, c):
            continue
        if o <= 0 or h <= 0 or l <= 0 or c <= 0:
            continue
        hi = max(o, h, l, c)
        lo = min(o, h, l, c)
        bars.append((int(t), float(o), float(hi), float(lo), float(c)))
    bars.sort(key=lambda x: x[0])
    return bars


def atomic_write_text(path: Path, content: str):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.parent / f".{path.name}.tmp_{os.getpid()}_{time.time_ns()}"
    with tmp.open("w", encoding="utf-8", newline="\n") as f:
        f.write(content)
    os.replace(tmp, path)


def write_bar_csv(path: Path, bars, decimals: int):
    fmt = f"{{:.{decimals}f}}"
    lines = ["DATE,TIME,OPEN,HIGH,LOW,CLOSE,TICKVOL"]
    for t, o, h, l, c in bars:
        bdt = to_broker_us_dst_eet(t)
        lines.append(
            f"{bdt.strftime('%Y.%m.%d')},{bdt.strftime('%H:%M:%S')},"
            f"{fmt.format(o)},{fmt.format(h)},{fmt.format(l)},{fmt.format(c)},200"
        )
    atomic_write_text(path, "\n".join(lines) + "\n")


def aggregate_h4(h1_bars):
    buckets = {}
    for t, o, h, l, c in h1_bars:
        b = (t // 14400) * 14400
        if b not in buckets:
            buckets[b] = [b, o, h, l, c]
        else:
            cur = buckets[b]
            cur[2] = max(cur[2], h)
            cur[3] = min(cur[3], l)
            cur[4] = c
    return [tuple(buckets[k]) for k in sorted(buckets.keys())]


def write_mt5_ticks_from_m1(path: Path, m1_bars, spread_price: float, decimals: int):
    fmt = f"{{:.{decimals}f}}"
    half_sp = spread_price * 0.5
    lines = ["<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>"]
    offsets_sec = [2, 8, 14, 20, 26, 32, 38, 44, 50, 56]
    rows_written = 0
    for t, o, h, l, c in m1_bars:
        if c >= o:
            waypoints = [
                o,
                (o + l) * 0.5,
                l,
                l + (h - l) * 0.25,
                l + (h - l) * 0.50,
                l + (h - l) * 0.72,
                h,
                h - (h - c) * 0.4,
                c,
                c,
            ]
        else:
            waypoints = [
                o,
                (o + h) * 0.5,
                h,
                h - (h - l) * 0.25,
                h - (h - l) * 0.50,
                h - (h - l) * 0.72,
                l,
                l + (c - l) * 0.4,
                c,
                c,
            ]
        for off, mid in zip(offsets_sec, waypoints):
            bdt = to_broker_us_dst_eet(t + off)
            bid = mid - half_sp
            ask = mid + half_sp
            lines.append(
                f"{bdt.strftime('%Y.%m.%d')}\t{bdt.strftime('%H:%M:%S')}.000\t"
                f"{fmt.format(bid)}\t{fmt.format(ask)}\t\t0"
            )
            rows_written += 1
    atomic_write_text(path, "\n".join(lines) + "\n")
    return rows_written


def write_utc_m1_csv(path: Path, m1_bars, decimals: int):
    fmt = f"{{:.{decimals}f}}"
    lines = ["utc_time,open,high,low,close"]
    for t, o, h, l, c in m1_bars:
        ts_str = datetime.datetime.fromtimestamp(t, datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        lines.append(f"{ts_str},{fmt.format(o)},{fmt.format(h)},{fmt.format(l)},{fmt.format(c)}")
    atomic_write_text(path, "\n".join(lines) + "\n")


def warmup_is_fresh(warmup_dir: Path, sym: str, max_age_sec: int) -> bool:
    if max_age_sec <= 0:
        return False
    now = time.time()
    for tf in ("H1", "H4", "D1"):
        p = warmup_dir / f"{sym}_{tf}.csv"
        if not p.exists() or (now - p.stat().st_mtime) > max_age_sec:
            return False
    return True


def sync_one_symbol(
    sym: str,
    cfg: dict,
    ticks_dir: Path,
    warmup_dir: Path,
    klines_dir: Path,
    target_sec: int,
    total_m1_sec: int,
    warmup_refresh_sec: int,
):
    ysym = cfg["yahoo"]
    dec = cfg["decimals"]
    m1_all = fetch_yahoo_ohlc(ysym, "1d", "1m")
    if not m1_all:
        return f"[WARN] {sym}: no 1m bars returned"

    latest_t = m1_all[-1][0]
    cutoff_total = latest_t - total_m1_sec
    cutoff_2h = latest_t - target_sec

    m1_window = [b for b in m1_all if b[0] >= cutoff_total]
    m1_2h = [b for b in m1_all if b[0] >= cutoff_2h]
    first_tick_utc = m1_window[0][0] + 2

    tick_rows = write_mt5_ticks_from_m1(ticks_dir / f"{sym}.csv", m1_window, cfg["spread_price"], dec)
    write_utc_m1_csv(klines_dir / f"{sym}_M1_2h.csv", m1_2h, dec)

    warmup_note = "cached"
    if not warmup_is_fresh(warmup_dir, sym, warmup_refresh_sec):
        h1_all = fetch_yahoo_ohlc(ysym, "1mo", "1h")
        h1_seed = [b for b in h1_all if (b[0] + 3600) <= first_tick_utc][-60:]
        h4_seed = [b for b in aggregate_h4(h1_all) if (b[0] + 14400) <= first_tick_utc][-40:]
        d1_all = fetch_yahoo_ohlc(ysym, "3mo", "1d")
        d1_seed = [b for b in d1_all if (b[0] + 86400) <= first_tick_utc][-40:]

        write_bar_csv(warmup_dir / f"{sym}_H1.csv", h1_seed, dec)
        write_bar_csv(warmup_dir / f"{sym}_H4.csv", h4_seed, dec)
        write_bar_csv(warmup_dir / f"{sym}_D1.csv", d1_seed, dec)
        warmup_note = f"{len(h1_seed)}/{len(h4_seed)}/{len(d1_seed)}"

    t0_str = datetime.datetime.fromtimestamp(m1_window[0][0], datetime.timezone.utc).strftime("%H:%M")
    t1_str = datetime.datetime.fromtimestamp(m1_window[-1][0], datetime.timezone.utc).strftime("%Y-%m-%d %H:%M")
    return (
        f"[OK] {sym:6s}: M1={len(m1_window):3d} ({t0_str}~{t1_str} UTC), "
        f"ticks={tick_rows:4d}, warmup(H1/H4/D1)={warmup_note}, last={m1_window[-1][4]:.{dec}f}"
    )


def trigger_backend_refresh(url: str, symbols: list[str], ai_mode: str):
    payload = json.dumps({"symbols": symbols, "aiMode": ai_mode, "threads": 4}).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=payload,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    # Bypass proxy for localhost admin API
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(req, timeout=30) as resp:
        res = json.loads(resp.read().decode("utf-8"))
        return f"[REFRESH] runId={res.get('runId')} elapsed={res.get('elapsedMs')}ms symbols={res.get('symbols')}"


def run_once(args, symbols: list[str], force_warmup: bool = False):
    t0 = time.time()
    data_dir = Path(args.data_dir)
    ticks_dir = data_dir / "ticks"
    warmup_dir = data_dir / "warmup"
    klines_dir = data_dir / "klines_2h"

    target_sec = int(args.hours * 3600)
    total_m1_sec = target_sec + args.warmup_minutes * 60
    effective_warmup_cache = 0 if force_warmup else args.warmup_refresh_sec

    with concurrent.futures.ThreadPoolExecutor(max_workers=min(4, len(symbols))) as pool:
        futs = {
            pool.submit(
                sync_one_symbol,
                sym,
                SYMBOL_MAP[sym],
                ticks_dir,
                warmup_dir,
                klines_dir,
                target_sec,
                total_m1_sec,
                effective_warmup_cache,
            ): sym
            for sym in symbols
        }
        for fut in concurrent.futures.as_completed(futs):
            sym = futs[fut]
            try:
                print(fut.result(), flush=True)
            except Exception as exc:
                print(f"[ERR] {sym}: {exc}", file=sys.stderr, flush=True)

    if args.trigger_api:
        try:
            print(trigger_backend_refresh(args.trigger_api, symbols, args.ai_mode), flush=True)
        except Exception as exc:
            print(f"[WARN] trigger-api failed: {exc}", file=sys.stderr, flush=True)

    print(f"[CYCLE] done in {time.time() - t0:.2f}s at {datetime.datetime.now(datetime.timezone.utc).strftime('%H:%M:%S UTC')}", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--symbols", type=str, default=",".join(DEFAULT_SYMBOLS),
                        help="Comma-separated symbols or ALL (default: XAUUSD,EURUSD,USDJPY,GBPJPY)")
    parser.add_argument("--hours", type=float, default=2.0, help="Target recent K-line hours (default 2)")
    parser.add_argument("--warmup-minutes", type=int, default=600,
                        help="Extra preceding real M1 minutes (default 600 => 12h total so M15/M30 also warm up 20+ bars)")
    parser.add_argument("--warmup-refresh-sec", type=int, default=600,
                        help="Reuse H1/H4/D1 warmup files if fresher than N seconds (0 = always refresh)")
    parser.add_argument("--data-dir", type=str, default="data", help="Project data directory")
    parser.add_argument("--trigger-api", type=str, default="",
                        help="Optional POST URL to refresh engine (e.g. http://127.0.0.1:8089/api/live/refresh)")
    parser.add_argument("--ai-mode", type=str, default="mock", help="AI mode passed to trigger-api")
    parser.add_argument("--loop-sec", type=int, default=0,
                        help="If > 0, continuously re-sync every N seconds in real-time monitor mode")
    args = parser.parse_args()

    if args.symbols.strip().upper() == "ALL":
        symbols = list(SYMBOL_MAP.keys())
    else:
        symbols = [s.strip().upper() for s in args.symbols.split(",") if s.strip().upper() in SYMBOL_MAP]
    if not symbols:
        raise SystemExit("No valid symbols specified.")

    if args.loop_sec > 0:
        print(f"[LIVE] Starting free Yahoo Finance API sync loop every {args.loop_sec}s for {symbols}", flush=True)
        first_cycle = True
        while True:
            run_once(args, symbols, force_warmup=first_cycle)
            first_cycle = False
            time.sleep(args.loop_sec)
    else:
        run_once(args, symbols, force_warmup=False)


if __name__ == "__main__":
    main()
