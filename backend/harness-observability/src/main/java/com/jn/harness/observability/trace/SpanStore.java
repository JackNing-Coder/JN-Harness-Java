package com.jn.harness.observability.trace;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** span 存储，按 trace_id 查询时按开始时间与 span_id 排序。 */
public class SpanStore {

    private final List<SpanRecord> spans = new CopyOnWriteArrayList<>();

    public void save(SpanRecord span) {
        spans.add(span);
    }

    public List<SpanRecord> findByTrace(String traceId) {
        return spans.stream()
                .filter(s -> s.traceId().equals(traceId))
                .sorted(Comparator.comparingLong(SpanRecord::startMillis).thenComparing(SpanRecord::spanId))
                .toList();
    }

    public List<SpanRecord> findAll() {
        return List.copyOf(spans);
    }

    public int size() {
        return spans.size();
    }
}
