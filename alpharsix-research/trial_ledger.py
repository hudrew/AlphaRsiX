"""Local trial logging; not an immutable audit store."""
import datetime as dt
import json
from pathlib import Path


def append_trial_log(trials_log_path: Path, entry: dict) -> dict:
    """Append a record to the local trial ledger (09 §4.1). Computes cumulative trial count N & Bonferroni penalty."""
    trials_log_path = Path(trials_log_path)
    trials_log_path.parent.mkdir(parents=True, exist_ok=True)
    with trials_log_path.open('a+', encoding='utf-8') as f:
        try:
            import fcntl
            fcntl.flock(f.fileno(), fcntl.LOCK_EX)
        except ImportError:
            pass
        try:
            f.seek(0)
            existing = sum(1 for line in f if line.strip())
            trial_index = existing + 1
            record = dict(entry)
            record['trial_index'] = trial_index
            record['total_trials_n'] = trial_index
            record['logged_at_utc'] = dt.datetime.now(dt.timezone.utc).isoformat().replace('+00:00', 'Z')
            raw_p = record.get('best_raw_p')
            record['penalized_p'] = min(1.0, raw_p * trial_index) if raw_p is not None else None
            f.seek(0, 2)
            f.write(json.dumps(record, ensure_ascii=False, allow_nan=False, sort_keys=True) + '\n')
            f.flush()
            return record
        finally:
            try:
                import fcntl
                fcntl.flock(f.fileno(), fcntl.LOCK_UN)
            except ImportError:
                pass
