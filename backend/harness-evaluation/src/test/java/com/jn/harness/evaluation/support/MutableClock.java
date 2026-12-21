package com.jn.harness.evaluation.support;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** 测试用可推进时钟：用于验证版本时间戳、任务排序与时间范围过滤。 */
public final class MutableClock extends Clock {

    private final ZoneId zone;
    private volatile long millis;

    public MutableClock(long startMillis, ZoneId zone) {
        this.zone = zone == null ? ZoneOffset.UTC : zone;
        this.millis = startMillis;
    }

    public static MutableClock at(long startMillis) {
        return new MutableClock(startMillis, ZoneOffset.UTC);
    }

    public void advance(long deltaMillis) {
        this.millis += deltaMillis;
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return new MutableClock(millis, zone);
    }

    @Override
    public Instant instant() {
        return Instant.ofEpochMilli(millis);
    }

    @Override
    public long millis() {
        return millis;
    }
}
