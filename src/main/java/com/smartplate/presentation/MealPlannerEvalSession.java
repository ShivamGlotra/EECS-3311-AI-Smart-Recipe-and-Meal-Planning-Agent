package com.smartplate.presentation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.smartplate.facade.SmartRecipeFacade;
import com.smartplate.trace.AgentTracer;
import com.smartplate.trace.TraceSession;
import com.smartplate.trace.TraceSessionFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * The KUMA evaluation entry point ({@code java -jar smartplate.jar --eval-session}).
 *
 * <p>The course runner (java_session.py) starts one process per KUMA Case and writes one line per
 * Case input: {@code {"id": "1", "input": "<user message>", "otlp": {...}}}. For every line this
 * session writes exactly one line on stdout: {@code {"id": "1", "output": {...},
 * "telemetry_export_ok": true}} (true once the input's trace reached the runner). The conversation (profile, pantry, plan, undo history and the
 * preferences stated so far) lives in one MealPlannerChat for the whole Case, so follow-up inputs
 * such as "swap Tuesday" or "undo" act on the earlier answer. Diagnostics go to stderr only.
 */
public class MealPlannerEvalSession {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final SmartRecipeFacade facade;
    private final MealPlannerChat chat;
    private final InputStream in;
    private final PrintStream out;
    private final PrintStream err;
    private final TraceSessionFactory traces;

    /** Without trace export (telemetry_export_ok is always false); used by the tests. */
    public MealPlannerEvalSession(SmartRecipeFacade facade, InputStream in, PrintStream out, PrintStream err) {
        this(facade, in, out, err, null);
    }

    /** With trace export: every input's steps go to the OTLP endpoint named in its "otlp" settings. */
    public MealPlannerEvalSession(SmartRecipeFacade facade, InputStream in, PrintStream out, PrintStream err,
                                  TraceSessionFactory traces) {
        this.facade = facade;
        this.traces = traces;
        this.chat = new MealPlannerChat(facade);
        this.in = in;
        this.out = out;
        this.err = err;
    }

    /** Answers each input line until stdin closes. */
    public void runLoop() {
        err.println("SmartPlate eval session ready. AI model: " + facade.getAIModelName());
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) {
                    out.println(handle(line));
                    out.flush();
                }
            }
        } catch (IOException e) {
            err.println("Input error: " + e.getMessage());
        }
    }

    /** Handles one protocol line and returns the response line (never throws). */
    public String handle(String line) {
        ObjectNode response = JSON.createObjectNode();
        JsonNode request;
        try {
            request = JSON.readTree(line);
        } catch (IOException e) {
            err.println("Not JSON: " + e.getMessage());
            response.putNull("id");
            response.set("output", errorOutput("The input line is not valid JSON."));
            response.put("telemetry_export_ok", false);
            return response.toString();
        }
        JsonNode id = request == null ? null : request.get("id");
        if (id == null) {
            response.putNull("id");
        } else {
            response.set("id", id);
        }
        JsonNode input = request == null ? null : request.get("input");
        long start = System.nanoTime();
        ObjectNode output;
        boolean exported = false;
        TraceSession trace = openTrace(request == null ? null : request.get("otlp"));
        try {
            if (input == null || !input.isTextual()) {
                output = errorOutput("The request has no text input.");
            } else {
                try {
                    output = output(chat.handle(input.asText()));
                } catch (RuntimeException e) {
                    // a bug must still produce the one response line the runner waits for
                    err.println("Unexpected error: " + e);
                    output = errorOutput("Internal error: " + e.getClass().getSimpleName());
                }
            }
            if (trace != null) {
                exported = trace.delivered();
                if (!exported) {
                    err.println("Trace export incomplete; returning the actual answer.");
                }
            }
        } finally {
            facade.setTracer(AgentTracer.NONE);
            if (trace != null) {
                trace.close();
            }
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        err.println("input " + (id == null ? "?" : id.asText()) + " answered in " + ms + " ms");
        response.set("output", output);
        response.put("telemetry_export_ok", exported);
        return response.toString();
    }

    /** The trace for one input, or null when there is no usable OTLP setting (e.g. local tests). */
    private TraceSession openTrace(JsonNode otlp) {
        if (traces == null || otlp == null || !otlp.isObject()) {
            return null;
        }
        Map<String, String> settings = new HashMap<>();
        otlp.fields().forEachRemaining(e -> settings.put(e.getKey(), e.getValue().asText()));
        try {
            TraceSession trace = traces.open(settings);
            facade.setTracer(trace.tracer());
            return trace;
        } catch (RuntimeException e) {
            err.println("No trace export for this input: " + e.getMessage());
            return null;
        }
    }

    private ObjectNode output(MealPlannerChat.Reply reply) {
        ObjectNode node = JSON.createObjectNode();
        node.put("reply", reply.text);
        node.put("ok", reply.ok);
        node.put("intent", reply.intent);
        node.put("model", facade.getAIModelName());
        reply.remembered.forEach(node.putArray("remembered_preferences")::add);
        node.set("profile", MealPlannerJsonSession.profile(facade.getProfile()));
        if (!reply.recipes.isEmpty()) {
            node.set("recipes", MealPlannerJsonSession.recipes(reply.recipes));
        }
        node.set("plan", MealPlannerJsonSession.plan(reply.plan));
        if (!reply.trace.isEmpty()) {
            reply.trace.forEach(node.putArray("agent_trace")::add);
        }
        return node;
    }

    private static ObjectNode errorOutput(String message) {
        ObjectNode node = JSON.createObjectNode();
        node.put("reply", message);
        node.put("ok", false);
        node.put("intent", "error");
        return node;
    }
}
