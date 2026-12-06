package com.kasir.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Implementasi 6-Clause LLM Reliability Contract (C1-C6) pada batas HTTP RestClient Spring AI 1.0.0.
 */
public class LlmCallGuardInterceptor implements ClientHttpRequestInterceptor {

    public record Policy(
            int maxAttempts,
            long baseBackoffMs,
            long maxBackoffMs,
            long maxRetryAfterMs,
            long totalBudgetMs,
            double jitterFactor
    ) {
        public static Policy benchmarkDefaults() {
            return new Policy(3, 200, 4000, 10000, 15000, 0.2);
        }
    }

    public record AttemptRecord(int attempt, int status, String errorKind, String decision, long latencyMs) {}

    public static class LlmGuardException extends IOException {
        private final String errorKind;

        public LlmGuardException(String errorKind, String message) {
            super("[" + errorKind + "] " + message);
            this.errorKind = errorKind;
        }

        public String getErrorKind() {
            return errorKind;
        }
    }

    private final Policy policy;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicInteger totalCalls = new AtomicInteger();
    private final AtomicInteger successCalls = new AtomicInteger();
    private final AtomicInteger failedCalls = new AtomicInteger();
    private final List<AttemptRecord> attemptLogs = Collections.synchronizedList(new ArrayList<>());
    private final List<Long> appliedWaitLogsMs = Collections.synchronizedList(new ArrayList<>());

    public LlmCallGuardInterceptor(Policy policy) {
        this.policy = policy;
    }

    public void resetMetrics() {
        totalCalls.set(0);
        successCalls.set(0);
        failedCalls.set(0);
        attemptLogs.clear();
        appliedWaitLogsMs.clear();
    }

    public int getTotalCalls() { return totalCalls.get(); }
    public int getSuccessCalls() { return successCalls.get(); }
    public int getFailedCalls() { return failedCalls.get(); }
    public List<AttemptRecord> getAttemptLogs() { return List.copyOf(attemptLogs); }
    public List<Long> getAppliedWaitLogsMs() { return List.copyOf(appliedWaitLogsMs); }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        totalCalls.incrementAndGet();
        long callStartMs = System.currentTimeMillis();

        for (int attempt = 1; attempt <= policy.maxAttempts(); attempt++) {
            long attemptStartMs = System.currentTimeMillis();
            try {
                ClientHttpResponse rawResponse = execution.execute(request, body);
                int status = rawResponse.getStatusCode().value();
                byte[] responseBytes = rawResponse.getBody().readAllBytes();
                long elapsedAttempt = System.currentTimeMillis() - attemptStartMs;

                // Sukses HTTP 2xx -> Validasi struktur JSON & choices (Klausul C3)
                if (status >= 200 && status < 300) {
                    validatePayload(responseBytes);
                    attemptLogs.add(new AttemptRecord(attempt, status, "NONE", "SUCCESS", elapsedAttempt));
                    successCalls.incrementAndGet();
                    return new BufferedResponse(rawResponse.getStatusCode(), rawResponse.getStatusText(),
                            rawResponse.getHeaders(), responseBytes);
                }

                // Klasifikasi error HTTP (Klausul C1)
                String kind = classifyHttpStatus(status);
                boolean transientError = isTransient(kind);
                long retryAfterMs = parseRetryAfterMs(rawResponse.getHeaders());

                if (!transientError || attempt >= policy.maxAttempts() || retryAfterMs > policy.maxRetryAfterMs()) {
                    attemptLogs.add(new AttemptRecord(attempt, status, kind, "STOP", elapsedAttempt));
                    failedCalls.incrementAndGet();
                    throw new LlmGuardException(kind, "HTTP " + status + " pada percobaan ke-" + attempt);
                }

                // Hitung waktu tunggu sesuai Retry-After atau Exponential Backoff (Klausul C2)
                long waitMs = computeWaitMs(attempt, retryAfterMs);
                long totalElapsed = System.currentTimeMillis() - callStartMs;
                if (totalElapsed + waitMs > policy.totalBudgetMs()) {
                    attemptLogs.add(new AttemptRecord(attempt, status, kind, "BUDGET_EXCEEDED", elapsedAttempt));
                    failedCalls.incrementAndGet();
                    throw new LlmGuardException("BUDGET_EXCEEDED", "Anggaran waktu panggilan habis");
                }

                attemptLogs.add(new AttemptRecord(attempt, status, kind, "RETRY", elapsedAttempt));
                appliedWaitLogsMs.add(waitMs);
                sleepQuietly(waitMs);

            } catch (LlmGuardException e) {
                throw e;
            } catch (IOException e) {
                // Timeout atau kegagalan koneksi I/O (Klausul C1 & C4)
                long elapsedAttempt = System.currentTimeMillis() - attemptStartMs;
                String kind = (e.getMessage() != null && e.getMessage().toLowerCase().contains("timed out"))
                        ? "TIMEOUT" : "CONNECTION";

                if (attempt >= policy.maxAttempts()) {
                    attemptLogs.add(new AttemptRecord(attempt, 0, kind, "STOP", elapsedAttempt));
                    failedCalls.incrementAndGet();
                    throw new LlmGuardException(kind, e.getMessage());
                }

                long waitMs = computeWaitMs(attempt, -1);
                if ((System.currentTimeMillis() - callStartMs) + waitMs > policy.totalBudgetMs()) {
                    attemptLogs.add(new AttemptRecord(attempt, 0, kind, "BUDGET_EXCEEDED", elapsedAttempt));
                    failedCalls.incrementAndGet();
                    throw new LlmGuardException("BUDGET_EXCEEDED", "Anggaran waktu panggilan habis saat timeout");
                }

                attemptLogs.add(new AttemptRecord(attempt, 0, kind, "RETRY", elapsedAttempt));
                appliedWaitLogsMs.add(waitMs);
                sleepQuietly(waitMs);
            }
        }

        failedCalls.incrementAndGet();
        throw new LlmGuardException("UNKNOWN", "Batas percobaan terlampaui");
    }

    private void validatePayload(byte[] responseBytes) throws LlmGuardException {
        if (responseBytes == null || responseBytes.length == 0) {
            attemptLogs.add(new AttemptRecord(1, 200, "EMPTY_RESPONSE", "STOP", 0));
            failedCalls.incrementAndGet();
            throw new LlmGuardException("EMPTY_RESPONSE", "Body respons 200 OK kosong");
        }
        try {
            JsonNode root = objectMapper.readTree(responseBytes);
            if (!root.isObject()) {
                attemptLogs.add(new AttemptRecord(1, 200, "MALFORMED_RESPONSE", "STOP", 0));
                failedCalls.incrementAndGet();
                throw new LlmGuardException("MALFORMED_RESPONSE", "Respons bukan objek JSON valid");
            }
            if (root.has("choices") && root.get("choices").isArray() && root.get("choices").isEmpty()) {
                attemptLogs.add(new AttemptRecord(1, 200, "EMPTY_CHOICES", "STOP", 0));
                failedCalls.incrementAndGet();
                throw new LlmGuardException("EMPTY_CHOICES", "Array choices pada respons kosong");
            }
        } catch (LlmGuardException e) {
            throw e;
        } catch (Exception e) {
            attemptLogs.add(new AttemptRecord(1, 200, "MALFORMED_RESPONSE", "STOP", 0));
            failedCalls.incrementAndGet();
            throw new LlmGuardException("MALFORMED_RESPONSE", "Gagal mem-parsing JSON respons: " + e.getMessage());
        }
    }

    private String classifyHttpStatus(int status) {
        if (status == 429) return "RATE_LIMITED";
        if (status == 408) return "REQUEST_TIMEOUT";
        if (status >= 500 && status <= 599) return "SERVER_ERROR";
        if (status == 401 || status == 403) return "AUTHENTICATION";
        return "CLIENT_ERROR";
    }

    private boolean isTransient(String kind) {
        return "RATE_LIMITED".equals(kind) || "REQUEST_TIMEOUT".equals(kind) || "SERVER_ERROR".equals(kind);
    }

    private long parseRetryAfterMs(HttpHeaders headers) {
        String retryAfter = headers.getFirst("Retry-After");
        if (retryAfter == null || retryAfter.isBlank()) return -1;
        try {
            return Long.parseLong(retryAfter.trim()) * 1000L;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private long computeWaitMs(int attempt, long retryAfterMs) {
        if (retryAfterMs > 0) {
            return retryAfterMs;
        }
        double exp = Math.min(policy.maxBackoffMs(), policy.baseBackoffMs() * Math.pow(2, attempt - 1));
        double jitter = 1.0 - policy.jitterFactor() + (policy.jitterFactor() * ThreadLocalRandom.current().nextDouble());
        return Math.max(10L, Math.round(exp * jitter));
    }

    private void sleepQuietly(long ms) throws LlmGuardException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmGuardException("CANCELLED", "Thread terinterupsi saat menunggu retry");
        }
    }

    private static class BufferedResponse implements ClientHttpResponse {
        private final HttpStatusCode statusCode;
        private final String statusText;
        private final HttpHeaders headers;
        private final byte[] body;

        BufferedResponse(HttpStatusCode statusCode, String statusText, HttpHeaders headers, byte[] body) {
            this.statusCode = statusCode;
            this.statusText = statusText;
            this.headers = headers;
            this.body = body;
        }

        @Override public HttpStatusCode getStatusCode() { return statusCode; }
        @Override public String getStatusText() { return statusText; }
        @Override public void close() {}
        @Override public InputStream getBody() { return new ByteArrayInputStream(body); }
        @Override public HttpHeaders getHeaders() { return headers; }
    }
}