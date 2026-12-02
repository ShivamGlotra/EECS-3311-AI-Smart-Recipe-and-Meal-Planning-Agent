package com.smartplate.trace;

import java.util.Map;

/** Opens the trace for one evaluation input from the runner's settings (e.g. the OTLP endpoint). */
public interface TraceSessionFactory {

    /** Throws IllegalArgumentException if the settings cannot be used. */
    TraceSession open(Map<String, String> settings);
}
