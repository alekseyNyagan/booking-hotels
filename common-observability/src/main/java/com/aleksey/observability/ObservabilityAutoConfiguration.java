package com.aleksey.observability;

import io.opentelemetry.api.OpenTelemetry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

@AutoConfiguration
public class ObservabilityAutoConfiguration {

    @Bean
    public OpenTelemetryAppenderInitializer openTelemetryAppenderInitializer(
            ObjectProvider<OpenTelemetry> openTelemetryProvider) {
        return new OpenTelemetryAppenderInitializer(openTelemetryProvider);
    }
}
