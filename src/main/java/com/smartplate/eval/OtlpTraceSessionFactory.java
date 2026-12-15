package com.smartplate.eval;

import com.smartplate.trace.TraceSession;
import com.smartplate.trace.TraceSessionFactory;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;

import java.time.Duration;
import java.util.Map;

/**
 * Builds the OTLP/HTTP trace exporter from the settings the KUMA course runner sends with every
 * input (the same checks as the course's EvalTrace.fromSettings): the traces endpoint, protocol
 * http/protobuf and an "Authorization=Bearer ..." header.
 */
public final class OtlpTraceSessionFactory implements TraceSessionFactory {

    private static final String AUTHORIZATION = "Authorization=";

    @Override
    public TraceSession open(Map<String, String> settings) {
        String endpoint = settings.get("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT");
        String protocol = settings.get("OTEL_EXPORTER_OTLP_TRACES_PROTOCOL");
        String headers = settings.get("OTEL_EXPORTER_OTLP_TRACES_HEADERS");
        if (endpoint == null || !"http/protobuf".equals(protocol) || headers == null
                || !headers.startsWith(AUTHORIZATION + "Bearer ")) {
            throw new IllegalArgumentException("Expected the OTLP settings from the course runner");
        }
        OtlpHttpSpanExporter exporter = OtlpHttpSpanExporter.builder()
                .setEndpoint(endpoint)
                .addHeader("Authorization", headers.substring(AUTHORIZATION.length()))
                .setTimeout(Duration.ofSeconds(3))
                .build();
        return new OtelTraceSession(exporter);
    }
}
