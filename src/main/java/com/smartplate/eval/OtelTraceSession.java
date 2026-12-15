package com.smartplate.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.smartplate.trace.AgentTracer;
import com.smartplate.trace.TraceJson;
import com.smartplate.trace.TraceSession;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Records one input's work as OpenTelemetry spans with the GenAI semantic-convention attributes
 * the KUMA runner reads: an {@code invoke_agent} span for the whole answer, a {@code chat} span per
 * LLM call (gen_ai.input.messages / gen_ai.output.messages) and an {@code execute_tool} span per
 * tool step (gen_ai.tool.call.arguments / gen_ai.tool.call.result). The spans of one input are
 * exported together by {@link #delivered()}, which confirms delivery like the course's
 * EvalTrace.requireDelivered.
 */
final class OtelTraceSession implements TraceSession, AgentTracer {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final CheckedExporter exporter;
    private final SdkTracerProvider provider;
    private final Tracer tracer;

    OtelTraceSession(SpanExporter delegate) {
        this.exporter = new CheckedExporter(delegate);
        // one batch per input, sent by delivered(): exporting every span as it ends overflows the
        // JDK HTTP sender's small thread pool when an answer has many tool steps
        this.provider = SdkTracerProvider.builder()
                .setResource(Resource.getDefault().merge(Resource.create(Attributes.of(
                        AttributeKey.stringKey("service.name"), "smartplate",
                        AttributeKey.stringKey("service.version"), "1.0.0"))))
                .addSpanProcessor(BatchSpanProcessor.builder(exporter)
                .setScheduleDelay(Duration.ofMinutes(5)).setMaxExportBatchSize(2048).setMaxQueueSize(2048)
                .build()).build();
        this.tracer = provider.get("com.smartplate.eval");
    }

    @Override
    public AgentTracer tracer() {
        return this;
    }

    @Override
    public <T> T invokeAgent(String input, Supplier<T> body, Function<T, String> output) {
        Span span = tracer.spanBuilder("invoke_agent SmartPlate").setSpanKind(SpanKind.INTERNAL).startSpan();
        span.setAttribute("gen_ai.operation.name", "invoke_agent");
        // KUMA reads message content only from chat (model) spans; the user's input and the reply are
        // already the Case input and the submitted output
        try (Scope ignored = span.makeCurrent()) {
            T result = body.get();
            span.setStatus(StatusCode.OK);
            return result;
        } catch (RuntimeException e) {
            failed(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    @Override
    public String chat(String provider, String model, String prompt, Supplier<String> call) {
        Span span = tracer.spanBuilder("chat " + model).setSpanKind(SpanKind.CLIENT).startSpan();
        span.setAttribute("gen_ai.operation.name", "chat");
        span.setAttribute("gen_ai.provider.name", provider);
        span.setAttribute("gen_ai.request.model", model);
        span.setAttribute("gen_ai.input.messages", messages("user", prompt));
        try (Scope ignored = span.makeCurrent()) {
            String answer = call.get();
            span.setAttribute("gen_ai.response.model", model);
            span.setAttribute("gen_ai.output.messages", messages("assistant", answer));
            span.setStatus(StatusCode.OK);
            return answer;
        } catch (RuntimeException e) {
            failed(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    @Override
    public <T> T tool(String name, String argumentsJson, Supplier<T> body, Function<T, String> resultJson) {
        Span span = toolSpan(name, argumentsJson);
        try (Scope ignored = span.makeCurrent()) {
            T result = body.get();
            span.setAttribute("gen_ai.tool.call.result", resultJson.apply(result));
            span.setStatus(StatusCode.OK);
            return result;
        } catch (RuntimeException e) {
            span.setAttribute("gen_ai.tool.call.result", TraceJson.of("error", e.getMessage()));
            failed(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    @Override
    public void toolResult(String name, String argumentsJson, String resultJson, boolean ok) {
        Span span = toolSpan(name, argumentsJson);
        span.setAttribute("gen_ai.tool.call.result", resultJson);
        // a rule broken by the AI's answer is a finding of the tool, not a failure of the tool
        span.setStatus(StatusCode.OK, ok ? "passed" : "violations found");
        span.end();
    }

    private Span toolSpan(String name, String argumentsJson) {
        Span span = tracer.spanBuilder("execute_tool " + name).setSpanKind(SpanKind.INTERNAL).startSpan();
        span.setAttribute("gen_ai.operation.name", "execute_tool");
        span.setAttribute("gen_ai.tool.name", name);
        span.setAttribute("gen_ai.tool.type", "function");
        span.setAttribute("gen_ai.tool.call.arguments", argumentsJson);
        return span;
    }

    private static void failed(Span span, RuntimeException e) {
        // only allowlisted gen_ai.* attributes reach the KUMA evidence, so the error goes in the status
        span.setStatus(StatusCode.ERROR, e.getClass().getSimpleName() + ": " + e.getMessage());
    }

    /** [{"role": ..., "content": ...}], the message shape of the course's ModelMessageBridge. */
    private static String messages(String role, String content) {
        ArrayNode array = JSON.createArrayNode();
        array.addObject().put("role", role).put("content", content == null ? "" : content);
        return array.toString();
    }

    @Override
    public boolean delivered() {
        boolean flushed = provider.forceFlush().join(4, TimeUnit.SECONDS).isSuccess();
        return flushed && !exporter.exports.isEmpty()
                && CompletableResultCode.ofAll(exporter.exports).join(4, TimeUnit.SECONDS).isSuccess();
    }

    @Override
    public void close() {
        provider.close();
    }

    /** Remembers every export so delivery can be confirmed (as in the course's EvalTrace). */
    private static final class CheckedExporter implements SpanExporter {
        private final SpanExporter delegate;
        private final Collection<CompletableResultCode> exports = new ConcurrentLinkedQueue<>();

        CheckedExporter(SpanExporter delegate) {
            this.delegate = delegate;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            CompletableResultCode result = delegate.export(spans);
            exports.add(result);
            return result;
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return delegate.shutdown();
        }
    }
}
