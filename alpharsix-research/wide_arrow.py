"""Columnar projection for admitted, frozen Wide Table labels."""
from pathlib import Path

import pyarrow.parquet as pq


def read_label_index(path: Path, horizons: tuple[str, ...], columns: tuple[str, ...]) -> dict:
    """Keep predicate pushdown and projection before crossing the Python boundary."""
    schema = pq.read_schema(path)
    if schema.names == ['empty']:
        return {}
    keys = ('row_id', 'horizon', 'direction')
    table = pq.read_table(path, columns=[*keys, *columns],
                          filters=[('horizon', 'in', list(horizons))])
    return {(row['row_id'], row['horizon'], row['direction']): row for row in table.to_pylist()}
