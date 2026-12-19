package com.quant.alpharsix.engine.buffer;

import java.util.Arrays;

/**
 * Zero-boxing rolling window maintaining insertion-order ring buffer AND sorted order array
 * for O(1) exact median and O(log N) percentile rank queries.
 */
public final class RollingMedianWindow {
    private final int capacity;
    private final double[] ring;
    private final double[] sorted;
    private int head = 0;
    private int size = 0;
    private double sum = 0.0;

    public RollingMedianWindow(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be > 0");
        }
        this.capacity = capacity;
        this.ring = new double[capacity];
        this.sorted = new double[capacity];
    }

    public void add(double value) {
        if (!Double.isFinite(value)) {
            return;
        }
        if (size == capacity) {
            double evicted = ring[head];
            ring[head] = value;
            head = (head + 1) % capacity;
            replaceInSorted(evicted, value);
            if (head == 0) {
                double exactSum = 0.0;
                for (int i = 0; i < capacity; i++) {
                    exactSum += ring[i];
                }
                sum = exactSum;
            } else {
                sum += value - evicted;
            }
            return;
        }
        ring[head] = value;
        head = (head + 1) % capacity;
        insertIntoSorted(value, size);
        size++;
        sum += value;
    }

    private void replaceInSorted(double evicted, double value) {
        int removeIdx = Arrays.binarySearch(sorted, 0, capacity, evicted);
        if (removeIdx < 0) {
            // Fallback linear scan in case of floating edge (should not happen)
            removeIdx = 0;
            for (int i = 0; i < capacity; i++) {
                if (Double.compare(sorted[i], evicted) == 0) {
                    removeIdx = i;
                    break;
                }
            }
        }
        int cmp = Double.compare(value, evicted);
        if (cmp == 0) {
            return;
        }
        if (cmp > 0) {
            int pos = Arrays.binarySearch(sorted, removeIdx + 1, capacity, value);
            if (pos < 0) {
                pos = -(pos + 1);
            }
            int insertIdx = pos - 1;
            int move = insertIdx - removeIdx;
            if (move > 0) {
                System.arraycopy(sorted, removeIdx + 1, sorted, removeIdx, move);
            }
            sorted[insertIdx] = value;
        } else {
            int pos = Arrays.binarySearch(sorted, 0, removeIdx, value);
            int insertIdx = pos < 0 ? -(pos + 1) : pos;
            int move = removeIdx - insertIdx;
            if (move > 0) {
                System.arraycopy(sorted, insertIdx, sorted, insertIdx + 1, move);
            }
            sorted[insertIdx] = value;
        }
    }

    private void insertIntoSorted(double value, int currentSize) {
        int idx = Arrays.binarySearch(sorted, 0, currentSize, value);
        if (idx < 0) {
            idx = -(idx + 1);
        }
        int move = currentSize - idx;
        if (move > 0) {
            System.arraycopy(sorted, idx, sorted, idx + 1, move);
        }
        sorted[idx] = value;
    }

    public double median() {
        if (size == 0) {
            return 0.0;
        }
        int mid = size >>> 1;
        if ((size & 1) == 1) {
            return sorted[mid];
        }
        return 0.5 * (sorted[mid - 1] + sorted[mid]);
    }

    /**
     * Exact percentile rank in [0.0, 1.0]: fraction of stored values <= query.
     */
    public double percentileRank(double query) {
        if (size == 0) {
            return 0.5;
        }
        // Upper bound: index of first element > query
        int lo = 0;
        int hi = size;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (sorted[mid] <= query) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return (double) lo / (double) size;
    }

    public double mean() {
        return size == 0 ? 0.0 : sum / size;
    }

    public double latest() {
        if (size == 0) {
            return 0.0;
        }
        int lastIdx = (head - 1 + capacity) % capacity;
        return ring[lastIdx];
    }

    public int size() {
        return size;
    }

    public int capacity() {
        return capacity;
    }

    public boolean isFull() {
        return size == capacity;
    }

    public void clear() {
        head = 0;
        size = 0;
        sum = 0.0;
    }
}
