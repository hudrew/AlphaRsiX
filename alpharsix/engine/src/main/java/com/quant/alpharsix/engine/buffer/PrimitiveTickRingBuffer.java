package com.quant.alpharsix.engine.buffer;

/**
 * Primitive zero-boxing ring buffer storing recent tick timestamps, mid prices, and spread prices.
 */
public final class PrimitiveTickRingBuffer {
    private final int capacity;
    private final long[] timestamps;
    private final double[] mids;
    private final double[] spreads;
    private int head = 0;
    private int size = 0;

    public PrimitiveTickRingBuffer(int capacity) {
        this.capacity = capacity;
        this.timestamps = new long[capacity];
        this.mids = new double[capacity];
        this.spreads = new double[capacity];
    }

    public void add(long utcMs, double mid, double spreadPrice) {
        timestamps[head] = utcMs;
        mids[head] = mid;
        spreads[head] = spreadPrice;
        head = (head + 1) % capacity;
        if (size < capacity) {
            size++;
        }
    }

    public int size() {
        return size;
    }

    public long latestTimestamp() {
        return size == 0 ? Long.MIN_VALUE : timestamps[(head - 1 + capacity) % capacity];
    }

    public double latestMid() {
        return size == 0 ? Double.NaN : mids[(head - 1 + capacity) % capacity];
    }

    public void clear() {
        head = 0;
        size = 0;
    }
}
