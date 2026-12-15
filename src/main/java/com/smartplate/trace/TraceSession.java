package com.smartplate.trace;

/** The trace of one evaluation input: the tracer to record with, then confirmation of delivery. */
public interface TraceSession extends AutoCloseable {

    AgentTracer tracer();

    /** Sends what was recorded and reports whether the receiver confirmed it. */
    boolean delivered();

    @Override
    void close();
}
