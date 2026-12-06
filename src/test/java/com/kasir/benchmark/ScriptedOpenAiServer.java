package com.kasir.benchmark;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Scripted OpenAI-compatible mock server untuk fault injection & pengukuran latensi.
 */
public class ScriptedOpenAiServer implements AutoCloseable {

    public record ScriptedStep(int statusCode, String retryAfterHeader, long delayMs, String jsonBody) {
        public static ScriptedStep okText(String text) {
            String escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
            String body = """
                    {
                      "id": "chatcmpl-mock",
                      "object": "chat.completion",
                      "created": 1730000000,
                      "model": "gpt-6-luna",
                      "choices": [{
                        "index": 0,
                        "message": { "role": "assistant", "content": "%s" },
                        "finish_reason": "stop"
                      }]
                    }
                    """.formatted(escaped);
            return new ScriptedStep(200, null, 0, body);
        }

        public static ScriptedStep okToolCall(String toolName, String argsJson) {
            String escapedArgs = argsJson.replace("\\", "\\\\").replace("\"", "\\\"");
            String body = """
                    {
                      "id": "chatcmpl-tool",
                      "object": "chat.completion",
                      "created": 1730000000,
                      "model": "gpt-6-luna",
                      "choices": [{
                        "index": 0,
                        "message": {
                          "role": "assistant",
                          "content": null,
                          "tool_calls": [{
                            "id": "call_kasir_1",
                            "type": "function",
                            "function": {
                              "name": "%s",
                              "arguments": "%s"
                            }
                          }]
                        },
                        "finish_reason": "tool_calls"
                      }]
                    }
                    """.formatted(toolName, escapedArgs);
            return new ScriptedStep(200, null, 0, body);
        }

        public static ScriptedStep error(int status, String retryAfter) {
            String body = """
                    {"error": {"message": "Simulated HTTP %d", "type": "mock_error"}}
                    """.formatted(status);
            return new ScriptedStep(status, retryAfter, 0, body);
        }

        public static ScriptedStep hang(long delayMs) {
            return okText("Respons terlambat").withDelay(delayMs);
        }

        public static ScriptedStep malformedJson() {
            return new ScriptedStep(200, null, 0, "{\"id\": \"chatcmpl-broken\", \"choices\": [");
        }

        public static ScriptedStep emptyChoices() {
            return new ScriptedStep(200, null, 0, """
                    {"id": "chatcmpl-empty", "object": "chat.completion", "choices": []}
                    """);
        }

        public ScriptedStep withDelay(long newDelayMs) {
            return new ScriptedStep(statusCode, retryAfterHeader, newDelayMs, jsonBody);
        }
    }

    private final HttpServer server;
    private final Queue<ScriptedStep> scriptQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger receivedRequests = new AtomicInteger();
    private final List<Long> arrivalTimestampsMs = new CopyOnWriteArrayList<>();
    private volatile ScriptedStep defaultStep = ScriptedStep.okText("OK");

    public ScriptedOpenAiServer() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/v1/chat/completions", this::handle);
        this.server.start();
    }

    public String getBaseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void enqueue(ScriptedStep... steps) {
        Collections.addAll(scriptQueue, steps);
    }

    public void setDefaultStep(ScriptedStep step) {
        this.defaultStep = step;
    }

    public void reset() {
        scriptQueue.clear();
        receivedRequests.set(0);
        arrivalTimestampsMs.clear();
    }

    public int getReceivedRequests() {
        return receivedRequests.get();
    }

    public List<Long> getArrivalTimestampsMs() {
        return List.copyOf(arrivalTimestampsMs);
    }

    private void handle(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes(); // konsumsi request body
        receivedRequests.incrementAndGet();
        arrivalTimestampsMs.add(System.currentTimeMillis());

        ScriptedStep step = scriptQueue.poll();
        if (step == null) {
            step = defaultStep;
        }

        if (step.delayMs() > 0) {
            try {
                Thread.sleep(step.delayMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        byte[] respBytes = step.jsonBody().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        if (step.retryAfterHeader() != null) {
            exchange.getResponseHeaders().set("Retry-After", step.retryAfterHeader());
        }
        exchange.sendResponseHeaders(step.statusCode(), respBytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(respBytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}