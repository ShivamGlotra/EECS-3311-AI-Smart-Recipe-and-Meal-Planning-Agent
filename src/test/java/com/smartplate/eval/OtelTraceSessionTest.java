package com.smartplate.eval;

import com.smartplate.ai.MockAIModel;
import com.smartplate.facade.SmartRecipeFacade;
import com.smartplate.presentation.MealPlannerChat;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OtelTraceSessionTest {

    /** Keeps the exported spans in memory instead of sending them. */
    private static final class Collecting implements SpanExporter {
        final List<SpanData> spans = new ArrayList<>();

        @Override
        public CompletableResultCode export(Collection<SpanData> batch) {
            spans.addAll(batch);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }

    private static String attr(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    @Test
    void aPlanRequestIsRecordedAsAgentModelAndToolSpans() {
        Collecting exporter = new Collecting();
        SmartRecipeFacade facade = SmartRecipeFacade.create(new MockAIModel());
        try (OtelTraceSession session = new OtelTraceSession(exporter)) {
            facade.setTracer(session.tracer());
            new MealPlannerChat(facade).handle("I'm vegetarian. Plan 5 dinners");
            assertTrue(session.delivered());
        }
        Map<String, SpanData> byName = exporter.spans.stream()
                .collect(Collectors.toMap(SpanData::getName, s -> s, (a, b) -> a));
        assertTrue(byName.containsKey("invoke_agent SmartPlate"), byName.keySet().toString());
        SpanData chat = byName.get("chat Mock AI (offline)");
        assertEquals("chat", attr(chat, "gen_ai.operation.name"));
        assertEquals("mock", attr(chat, "gen_ai.provider.name"));
        assertTrue(attr(chat, "gen_ai.input.messages").contains("CANDIDATES"));
        assertTrue(attr(chat, "gen_ai.output.messages").contains("Monday"));
        for (String tool : List.of("remember_preferences", "select_feature", "parse_request", "retrieve_recipes",
                "shortlist_candidates", "validate_plan")) {
            SpanData span = byName.get("execute_tool " + tool);
            assertEquals(tool, attr(span, "gen_ai.tool.name"));
            assertFalse(attr(span, "gen_ai.tool.call.arguments").isEmpty());
            assertFalse(attr(span, "gen_ai.tool.call.result").isEmpty());
        }
        assertTrue(attr(byName.get("execute_tool validate_plan"), "gen_ai.tool.call.result").contains("\"valid\":true"));
        String root = byName.get("invoke_agent SmartPlate").getSpanId();
        assertEquals(root, chat.getParentSpanId(), "every step is a child of the agent invocation");
        assertEquals("smartplate", chat.getResource().getAttribute(AttributeKey.stringKey("service.name")));
    }

    @Test
    void onlyTheCourseRunnersSettingsAreAccepted() {
        OtlpTraceSessionFactory factory = new OtlpTraceSessionFactory();
        assertThrows(IllegalArgumentException.class, () -> factory.open(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> factory.open(Map.of(
                "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "http://127.0.0.1:4318/v1/traces",
                "OTEL_EXPORTER_OTLP_TRACES_PROTOCOL", "grpc",
                "OTEL_EXPORTER_OTLP_TRACES_HEADERS", "Authorization=Bearer x")));
        factory.open(Map.of(
                "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "http://127.0.0.1:4318/v1/traces",
                "OTEL_EXPORTER_OTLP_TRACES_PROTOCOL", "http/protobuf",
                "OTEL_EXPORTER_OTLP_TRACES_HEADERS", "Authorization=Bearer x")).close();
    }
}
