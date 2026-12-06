package com.kasir.config;

import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;

import java.time.Duration;

@Configuration
public class SpringAiReliabilityConfig {

    @Bean
    public LlmCallGuardInterceptor llmCallGuardInterceptor() {
        return new LlmCallGuardInterceptor(LlmCallGuardInterceptor.Policy.benchmarkDefaults());
    }

    @Bean
    public RestClientCustomizer springAiRestClientCustomizer(LlmCallGuardInterceptor guardInterceptor) {
        return restClientBuilder -> {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(Duration.ofSeconds(5));
            factory.setReadTimeout(Duration.ofSeconds(30));
            restClientBuilder
                    .requestFactory(factory)
                    .requestInterceptor(guardInterceptor);
        };
    }
}