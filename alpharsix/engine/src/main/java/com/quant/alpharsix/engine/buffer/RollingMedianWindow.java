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
            sum -= evicted;
            removeFromSorted(evicted, size);
            size--;
        }
        ring[head] = value;
        head = (head + 1) % capacity;
        insertIntoSorted(value, size);
        size++;
        sum += value;
    }

    private void removeFromSorted(double value, int currentSize) {
        int idx = Arrays.binarySearch(sorted, 0, currentSize, value);
        if (idx < 0) {
            // Fallback linear scan in case of NaN/floating edge (should not happen)
            idx = 0;
            for (int i = 0; i < currentSize; i++) {
                if (Double.compare(sorted[i], value) == 0) {
                    idx = i;
                    break;
                }
            }
        }
        int move = currentSize - idx - 1;
        if (move > 0) {
            System.arraycopy(sorted, idx + 1, sorted, idx, move);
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
