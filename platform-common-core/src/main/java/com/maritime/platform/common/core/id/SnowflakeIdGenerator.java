package com.maritime.platform.common.core.id;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.function.LongSupplier;

public class SnowflakeIdGenerator {

    private static final long EPOCH = ZonedDateTime.of(
            2024, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC
    ).toInstant().toEpochMilli();

    private static final int DATACENTER_ID_BITS = 5;
    private static final int WORKER_ID_BITS = 5;
    private static final int SEQUENCE_BITS = 12;

    private static final long MAX_DATACENTER_ID = ~(-1L << DATACENTER_ID_BITS);
    private static final long MAX_WORKER_ID = ~(-1L << WORKER_ID_BITS);
    private static final long MAX_SEQUENCE = ~(-1L << SEQUENCE_BITS);

    private static final int WORKER_ID_SHIFT = SEQUENCE_BITS;
    private static final int DATACENTER_ID_SHIFT = SEQUENCE_BITS + WORKER_ID_BITS;
    private static final int TIMESTAMP_SHIFT = SEQUENCE_BITS + WORKER_ID_BITS + DATACENTER_ID_BITS;

    /**
     * D-S7-1：可容忍的最大时钟回拨（毫秒）。NTP 校时回拨是常态事件（生产事故
     * S7 批量审批 7001 项：回拨 10–90ms 导致批量项失败）；回拨不超过该阈值时
     * 生成器回退到上次时间戳并推进序列，保持 ID 严格单调唯一。超过阈值说明
     * 时钟真正异常，fail-fast 保留。
     */
    static final int MAX_TOLERATED_BACKWARD_MS = 1_000;

    private final long datacenterId;
    private final long workerId;
    private final LongSupplier timeSource;
    private long sequence = 0L;
    private long lastTimestamp = -1L;

    public SnowflakeIdGenerator(long datacenterId, long workerId) {
        this(datacenterId, workerId, SnowflakeIdGenerator::wallClockMillis);
    }

    /**
     * 测试/自定义时钟源构造（时间源注入，语义与默认构造完全一致）。
     */
    SnowflakeIdGenerator(long datacenterId, long workerId, LongSupplier timeSource) {
        if (datacenterId < 0 || datacenterId > MAX_DATACENTER_ID) {
            throw new IllegalArgumentException(
                    "datacenterId must be between 0 and " + MAX_DATACENTER_ID);
        }
        if (workerId < 0 || workerId > MAX_WORKER_ID) {
            throw new IllegalArgumentException(
                    "workerId must be between 0 and " + MAX_WORKER_ID);
        }
        this.datacenterId = datacenterId;
        this.workerId = workerId;
        this.timeSource = timeSource;
    }

    public synchronized long nextId() {
        long currentTimestamp = currentTimeMillis();

        if (currentTimestamp < lastTimestamp) {
            long backward = lastTimestamp - currentTimestamp;
            if (backward > MAX_TOLERATED_BACKWARD_MS) {
                throw new IllegalStateException(
                        "Clock moved backwards beyond tolerance. Refusing to generate id for "
                                + backward + " milliseconds");
            }
            // 小幅回拨（NTP 常态）：钉住上次时间戳，落入同毫秒序列推进分支，
            // 保持 ID 严格单调唯一，不阻塞等待时钟追上。
            currentTimestamp = lastTimestamp;
        }

        if (currentTimestamp == lastTimestamp) {
            sequence = (sequence + 1) & MAX_SEQUENCE;
            if (sequence == 0) {
                currentTimestamp = waitNextMillis(lastTimestamp);
            }
        } else {
            sequence = 0L;
        }

        lastTimestamp = currentTimestamp;

        return ((currentTimestamp - EPOCH) << TIMESTAMP_SHIFT)
                | (datacenterId << DATACENTER_ID_SHIFT)
                | (workerId << WORKER_ID_SHIFT)
                | sequence;
    }

    private long waitNextMillis(long lastTimestamp) {
        long timestamp = currentTimeMillis();
        while (timestamp <= lastTimestamp) {
            timestamp = currentTimeMillis();
        }
        return timestamp;
    }

    private long currentTimeMillis() {
        return timeSource.getAsLong();
    }

    private static long wallClockMillis() {
        return Instant.now().toEpochMilli();
    }
}
