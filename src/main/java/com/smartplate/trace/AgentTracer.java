package com.smartplate.trace;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Records what the agent does for one user input as trace evidence: the agent invocation, every
 * call to the LLM, and every tool step (parsing the request, retrieving and shortlisting recipes,
 * validating the answer, undo, shopping list ...). Used by the KUMA evaluation session.
 *
 * <p>The agent and the UIs only know this interface; the OpenTelemetry implementation lives in
 * com.smartplate.eval (dependency inversion). {@link #NONE} records nothing, so normal use of
 * the GUI and CLI is unaffected.
 */
public interface AgentTracer {

    /** Runs the whole answer to one user input. */
    <T> T invokeAgent(String input, Supplier<T> body, Function<T, String> output);

    /** Runs one call to the LLM: the prompt sent and the answer received are recorded. */
    String chat(String provider, String model, String prompt, Supplier<String> call);

    /** Runs one tool step; arguments and result are JSON text. */
    <T> T tool(String name, String argumentsJson, Supplier<T> body, Function<T, String> resultJson);

    /** Records a tool step whose result was computed inline (e.g. validating the AI's answer). */
    void toolResult(String name, String argumentsJson, String resultJson, boolean ok);

    /** Records nothing. */
    AgentTracer NONE = new AgentTracer() {
        @Override
        public <T> T invokeAgent(String input, Supplier<T> body, Function<T, String> output) {
            return body.get();
        }

        @Override
        public String chat(String provider, String model, String prompt, Supplier<String> call) {
            return call.get();
        }

        @Override
        public <T> T tool(String name, String argumentsJson, Supplier<T> body, Function<T, String> resultJson) {
            return body.get();
        }

        @Override
        public void toolResult(String name, String argumentsJson, String resultJson, boolean ok) {
        }
    };
}
