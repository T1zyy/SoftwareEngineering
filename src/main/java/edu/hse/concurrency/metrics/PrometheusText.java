package edu.hse.concurrency.metrics;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

final class PrometheusText {
    private PrometheusText() {}

    static String format(Map<MetricId, Object> metrics) {
        var families = new HashMap<String, List<Map.Entry<MetricId, Object>>>();
        for (var entry : metrics.entrySet()) {
            families.computeIfAbsent(entry.getKey().name(), ignored -> new ArrayList<>()).add(entry);
        }

        var out = new StringBuilder();
        families.forEach((name, series) -> {
            String type = switch (series.getFirst().getValue()) {
                case Counter ignored -> "counter";
                case Gauge ignored -> "gauge";
                case HistogramTimer ignored -> "histogram";
                default -> throw new IllegalStateException("Unknown metric type");
            };
            out.append("# TYPE ").append(name).append(' ').append(type).append('\n');
            for (var entry : series) {
                StringJoiner tags = new StringJoiner(",");
                entry.getKey().tags().forEach((key, value) ->
                        tags.add(key + "=\"" + escape(value) + "\""));
                String labels = tags.length() == 0 ? "" : "{" + tags + "}";
                switch (entry.getValue()) {
                    case Counter counter -> sample(out, name, labels, counter.count());
                    case Gauge gauge -> sample(out, name, labels, gauge.get());
                    case HistogramTimer timer -> histogram(out, name, labels, tags.toString(), timer);
                    default -> throw new IllegalStateException("Unknown metric type");
                }
            }
        });
        return out.toString();
    }

    private static void histogram(StringBuilder out, String name, String labels, String tags,
                                  HistogramTimer timer) {
        TimerSnapshot snapshot = timer.snapshot();
        List<Long> buckets = snapshot.cumulativeBuckets();
        String prefix = tags.isEmpty() ? "{le=\"" : "{" + tags + ",le=\"";
        for (int i = 0; i < buckets.size(); i++) {
            String bound = i == buckets.size() - 1 ? "+Inf" : seconds(timer.upperBound(i));
            sample(out, name + "_bucket", prefix + bound + "\"}", buckets.get(i));
        }
        sample(out, name + "_count", labels, snapshot.count());
        sample(out, name + "_sum", labels, seconds(snapshot.totalNanos()));
    }

    private static void sample(StringBuilder out, String name, String labels, Object value) {
        out.append(name).append(labels).append(' ').append(value).append('\n');
    }

    private static String seconds(long nanos) {
        return BigDecimal.valueOf(nanos, 9).stripTrailingZeros().toPlainString();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}
