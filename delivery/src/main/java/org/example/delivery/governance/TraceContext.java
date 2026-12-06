package org.example.delivery.governance;

import org.slf4j.MDC;

public final class TraceContext implements AutoCloseable {
    static final String KEY = "traceId";
    private final String previous = current();

    private TraceContext(String traceId) {
        set(traceId);
    }

    public static String current() {
        return MDC.get(KEY);
    }

    public static TraceContext bind(String traceId) {
        return new TraceContext(traceId);
    }

    private static void set(String traceId) {
        if (traceId == null) {
            MDC.remove(KEY);
        } else {
            MDC.put(KEY, traceId);
        }
    }

    @Override
    public void close() {
        set(previous);
    }
}
