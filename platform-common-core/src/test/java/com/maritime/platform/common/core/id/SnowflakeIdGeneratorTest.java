package com.maritime.platform.common.core.id;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D-S7-1：snowflake 时钟回拨容错。
 *
 * <p>生产事故（S7 批量审批 7001 项 740051/740052）：主机 NTP 校时回拨 10–90ms，
 * {@link SnowflakeIdGenerator#nextId()} 抛 "Clock moved backwards"，批量项失败。
 * 时钟回拨是常态事件，生成器必须容忍小幅回拨并保持 ID 严格单调唯一；
 * 仅当回拨超过容忍阈值（时钟真正异常）才 fail-fast。</p>
 */
class SnowflakeIdGeneratorTest {

    private static final long BASE_MS = 1_700_000_000_000L;

    private static final class MutableClock {
        private final AtomicLong now = new AtomicLong(BASE_MS);

        long advance(long ms) {
            return now.addAndGet(ms);
        }

        long rewind(long ms) {
            return now.addAndGet(-ms);
        }

        long value() {
            return now.get();
        }
    }

    private static SnowflakeIdGenerator generator(MutableClock clock) {
        return new SnowflakeIdGenerator(1L, 2L, clock::value);
    }

    private static long timestampPart(long id) {
        return id >>> 22;
    }

    @Test
    void nextId_isStrictlyMonotonicWhenClockAdvances() {
        MutableClock clock = new MutableClock();
        SnowflakeIdGenerator generator = generator(clock);
        long previous = generator.nextId();
        for (int i = 0; i < 100; i++) {
            clock.advance(1);
            long id = generator.nextId();
            assertTrue(id > previous, "id must strictly increase: previous=%d current=%d".formatted(previous, id));
            previous = id;
        }
    }

    @Test
    void nextId_staysUniqueWhenBurstingWithinSameMillisecond() {
        MutableClock clock = new MutableClock();
        SnowflakeIdGenerator generator = generator(clock);
        long first = generator.nextId();
        // 4000 < 4096（同毫秒序列空间），固定时钟下不会触发毫秒等待
        for (int i = 1; i < 4_000; i++) {
            long id = generator.nextId();
            assertNotEquals(first, id, "duplicate id in same-millisecond burst");
        }
    }

    @Test
    void nextId_toleratesSmallClockRewindWithoutFailing() {
        MutableClock clock = new MutableClock();
        SnowflakeIdGenerator generator = generator(clock);
        long before = generator.nextId();
        // 生产事故形态：NTP 校时回拨 90ms
        clock.rewind(90);
        long after = generator.nextId();
        assertTrue(after > before,
                "rewind-tolerated id must still exceed the pre-rewind id: before=%d after=%d".formatted(before, after));
        assertTrue(timestampPart(after) >= timestampPart(before),
                "rewind-tolerated id must not encode an earlier timestamp");
    }

    @Test
    void nextId_remainsMonotonicAcrossRepeatedRewinds() {
        MutableClock clock = new MutableClock();
        SnowflakeIdGenerator generator = generator(clock);
        long previous = generator.nextId();
        for (int i = 0; i < 10; i++) {
            clock.rewind(20);
            long id = generator.nextId();
            assertTrue(id > previous,
                    "id must strictly increase across repeated rewinds: previous=%d current=%d".formatted(previous, id));
            previous = id;
        }
    }

    @Test
    void nextId_failsFastWhenRewindExceedsTolerance() {
        MutableClock clock = new MutableClock();
        SnowflakeIdGenerator generator = generator(clock);
        generator.nextId();
        clock.rewind(SnowflakeIdGenerator.MAX_TOLERATED_BACKWARD_MS + 1);
        IllegalStateException ex = assertThrows(IllegalStateException.class, generator::nextId);
        assertTrue(ex.getMessage().contains("Clock moved backwards"),
                "message should identify the clock problem: " + ex.getMessage());
    }

    @Test
    void rewindToleranceBoundary_isExactlyTolerated() {
        MutableClock clock = new MutableClock();
        SnowflakeIdGenerator generator = generator(clock);
        long before = generator.nextId();
        clock.rewind(SnowflakeIdGenerator.MAX_TOLERATED_BACKWARD_MS);
        long after = generator.nextId();
        assertTrue(after > before, "boundary rewind (== tolerance) must be tolerated");
    }

    @Test
    void idsFromDifferentWorkersDiffer() {
        MutableClock clock = new MutableClock();
        SnowflakeIdGenerator a = new SnowflakeIdGenerator(1L, 1L, clock::value);
        SnowflakeIdGenerator b = new SnowflakeIdGenerator(1L, 2L, clock::value);
        assertNotEquals(a.nextId(), b.nextId());
    }

    @Test
    void constructor_rejectsInvalidWorkerIds() {
        MutableClock clock = new MutableClock();
        assertThrows(IllegalArgumentException.class,
                () -> new SnowflakeIdGenerator(1L, 32L, clock::value));
        assertThrows(IllegalArgumentException.class,
                () -> new SnowflakeIdGenerator(32L, 1L, clock::value));
        assertEquals(BASE_MS, clock.value(), "rejected constructor must not advance the clock");
    }
}
