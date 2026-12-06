package com.kasir.benchmark;

import com.kasir.benchmark.ScriptedOpenAiServer.ScriptedStep;
import com.kasir.config.LlmCallGuardInterceptor;
import com.kasir.config.LlmCallGuardInterceptor.Policy;
import com.kasir.controller.ChatController;
import com.kasir.entity.Produk;
import com.kasir.repository.ProdukRepository;
import com.kasir.repository.TransaksiRepository;
import com.kasir.service.ChatAssistantService;
import com.kasir.service.ProductTools;
import com.kasir.service.TransactionTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:kasir_bench;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "NARAYA_API_KEY=dummy-benchmark-key"
})
class LlmReliabilityBenchmarkTest {

    @Autowired private ProductTools productTools;
    @Autowired private TransactionTools transactionTools;
    @Autowired private ProdukRepository produkRepository;
    @Autowired private TransaksiRepository transaksiRepository;

    private ChatAssistantService buildBaselineAssistant(String baseUrl, int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(1000));
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));

        RestClient.Builder rcBuilder = RestClient.builder().requestFactory(factory);
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(baseUrl)
                .apiKey("test-key")
                .restClientBuilder(rcBuilder)
                .build();

        // Default Spring AI RetryTemplate (maxAttempts=3, backoff tetap 300ms tanpa Retry-After)
        RetryTemplate defaultSpringRetry = RetryTemplate.builder()
                .maxAttempts(3)
                .fixedBackoff(300)
                .build();

        OpenAiChatModel model = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder().model("gpt-6-luna").temperature(0.2).build())
                .retryTemplate(defaultSpringRetry)
                .build();

        return new ChatAssistantService(ChatClient.builder(model), productTools, transactionTools);
    }

    private ChatAssistantService buildGuardedAssistant(String baseUrl, int readTimeoutMs, LlmCallGuardInterceptor guard) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(1000));
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));

        RestClient.Builder rcBuilder = RestClient.builder()
                .requestFactory(factory)
                .requestInterceptor(guard);

        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(baseUrl)
                .apiKey("test-key")
                .restClientBuilder(rcBuilder)
                .build();

        // Retry bawaan framework dinonaktifkan (maxAttempts=1) agar LlmCallGuard menjadi pemutus tunggal
        RetryTemplate noFrameworkRetry = RetryTemplate.builder().maxAttempts(1).build();

        OpenAiChatModel model = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder().model("gpt-6-luna").temperature(0.2).build())
                .retryTemplate(noFrameworkRetry)
                .build();

        return new ChatAssistantService(ChatClient.builder(model), productTools, transactionTools);
    }

    @Test
    void jalankanSeluruhBenchmarkEksperimen() throws Exception {
        try (ScriptedOpenAiServer server = new ScriptedOpenAiServer()) {
            LlmCallGuardInterceptor guard = new LlmCallGuardInterceptor(Policy.benchmarkDefaults());
            ChatAssistantService baseline = buildBaselineAssistant(server.getBaseUrl(), 1500);
            ChatAssistantService guarded = buildGuardedAssistant(server.getBaseUrl(), 1500, guard);

            System.out.println("\n==========================================================================================");
            System.out.println("  HASIL EKSPERIMEN RELIABILITAS SPRING AI 1.0.0 PADA APLIKASI KASIR MINI (3 REPETISI)");
            System.out.println("==========================================================================================");
            System.out.printf("%-6s | %-34s | %-18s | %-18s | %-10s%n",
                    "Kode", "Skenario Uji", "Baseline SpringAI", "SpringAI + Guard", "Klausul");
            System.out.println("------------------------------------------------------------------------------------------");

            // S01: Normal + Tool Calling cariProduk
            int baseS01 = 0, guardS01 = 0;
            for (int r = 0; r < 3; r++) {
                server.reset();
                server.enqueue(
                        ScriptedStep.okToolCall("cariProduk", "{\"kataKunci\":\"MK01\"}"),
                        ScriptedStep.okText("Stok Indomie Goreng (MK01) tersedia 50 unit.")
                );
                String outB = baseline.jawab("Cek stok MK01", List.of());
                if (outB.contains("50") && server.getReceivedRequests() == 2) baseS01++;

                server.reset(); guard.resetMetrics();
                server.enqueue(
                        ScriptedStep.okToolCall("cariProduk", "{\"kataKunci\":\"MK01\"}"),
                        ScriptedStep.okText("Stok Indomie Goreng (MK01) tersedia 50 unit.")
                );
                String outG = guarded.jawab("Cek stok MK01", List.of());
                if (outG.contains("50") && server.getReceivedRequests() == 2 && guard.getSuccessCalls() == 2) guardS01++;
            }
            System.out.printf("%-6s | %-34s | %d/3 lulus (2 req)  | %d/3 lulus (2 req)  | C1,C5,C6%n",
                    "S01", "Normal + @Tool cariProduk", baseS01, guardS01);

            // S02: Transient Server Error 503 sekali, lalu 200 OK
            int baseS02 = 0, guardS02 = 0;
            for (int r = 0; r < 3; r++) {
                server.reset();
                server.enqueue(ScriptedStep.error(503, null), ScriptedStep.okText("Pulih setelah 503"));
                try {
                    if (baseline.jawab("Halo", List.of()).contains("Pulih") && server.getReceivedRequests() == 2) baseS02++;
                } catch (Exception ignored) {}

                server.reset(); guard.resetMetrics();
                server.enqueue(ScriptedStep.error(503, null), ScriptedStep.okText("Pulih setelah 503"));
                if (guarded.jawab("Halo", List.of()).contains("Pulih") && server.getReceivedRequests() == 2) guardS02++;
            }
            System.out.printf("%-6s | %-34s | %d/3 lulus (retry)  | %d/3 lulus (retry)  | C1,C6%n",
                    "S02", "Transient HTTP 503 (1x gagal)", baseS02, guardS02);

            // S03: Rate Limit 429 dengan Retry-After: 2 detik
            int baseS03 = 0, guardS03 = 0;
            long baseGapMs = 0, guardGapMs = 0;
            for (int r = 0; r < 3; r++) {
                server.reset();
                server.enqueue(ScriptedStep.error(429, "2"), ScriptedStep.okText("Sukses setelah 429"));
                try {
                    baseline.jawab("Halo", List.of());
                    List<Long> ts = server.getArrivalTimestampsMs();
                    if (ts.size() == 2) {
                        baseGapMs = ts.get(1) - ts.get(0);
                        if (baseGapMs >= 1950) baseS03++;
                    }
                } catch (Exception ignored) {}

                server.reset(); guard.resetMetrics();
                server.enqueue(ScriptedStep.error(429, "2"), ScriptedStep.okText("Sukses setelah 429"));
                guarded.jawab("Halo", List.of());
                List<Long> tsG = server.getArrivalTimestampsMs();
                if (tsG.size() == 2) {
                    guardGapMs = tsG.get(1) - tsG.get(0);
                    if (guardGapMs >= 1950) guardS03++;
                }
            }
            System.out.printf("%-6s | %-34s | %d/3 (gap ~%4d ms) | %d/3 (gap ~%4d ms) | C2%n",
                    "S03", "Rate Limit 429 (Retry-After: 2s)", baseS03, baseGapMs, guardS03, guardGapMs);

            // S04: Permanent Error 401 Unauthorized (Tidak boleh di-retry)
            int baseS04 = 0, guardS04 = 0;
            for (int r = 0; r < 3; r++) {
                server.reset();
                server.enqueue(ScriptedStep.error(401, null), ScriptedStep.error(401, null));
                try { baseline.jawab("Halo", List.of()); } catch (Exception e) {
                    if (server.getReceivedRequests() == 1) baseS04++;
                }

                server.reset(); guard.resetMetrics();
                server.enqueue(ScriptedStep.error(401, null), ScriptedStep.error(401, null));
                try { guarded.jawab("Halo", List.of()); } catch (Exception e) {
                    if (server.getReceivedRequests() == 1 && guard.getFailedCalls() == 1) guardS04++;
                }
            }
            System.out.printf("%-6s | %-34s | %d/3 (1 attempt)    | %d/3 (1 attempt)    | C1,C5%n",
                    "S04", "Permanent HTTP 401 (No Retry)", baseS04, guardS04);

            // S05: Provider Hang / Read Timeout (2.5s > timeout 1.5s) lalu pulih
            int baseS05 = 0, guardS05 = 0;
            for (int r = 0; r < 3; r++) {
                server.reset();
                server.enqueue(ScriptedStep.hang(2500), ScriptedStep.okText("Pulih setelah timeout"));
                try {
                    if (baseline.jawab("Halo", List.of()).contains("Pulih")) baseS05++;
                } catch (Exception ignored) {}

                server.reset(); guard.resetMetrics();
                server.enqueue(ScriptedStep.hang(2500), ScriptedStep.okText("Pulih setelah timeout"));
                try {
                    if (guarded.jawab("Halo", List.of()).contains("Pulih") && server.getReceivedRequests() == 2) guardS05++;
                } catch (Exception ignored) {}
            }
            System.out.printf("%-6s | %-34s | %d/3 lulus          | %d/3 lulus          | C1,C4%n",
                    "S05", "Read Timeout (2.5s > 1.5s) + Retry", baseS05, guardS05);

            // S06: Malformed JSON pada HTTP 200 OK (Tidak boleh di-retry!)
            int baseS06 = 0, guardS06 = 0;
            for (int r = 0; r < 3; r++) {
                server.reset();
                server.enqueue(ScriptedStep.malformedJson(), ScriptedStep.malformedJson(), ScriptedStep.malformedJson());
                try { baseline.jawab("Halo", List.of()); } catch (Exception e) {
                    if (server.getReceivedRequests() == 1) baseS06++;
                }

                server.reset(); guard.resetMetrics();
                server.enqueue(ScriptedStep.malformedJson(), ScriptedStep.malformedJson());
                try { guarded.jawab("Halo", List.of()); } catch (Exception e) {
                    if (server.getReceivedRequests() == 1 && guard.getFailedCalls() == 1) guardS06++;
                }
            }
            System.out.printf("%-6s | %-34s | %d/3 (no retry)     | %d/3 (no retry)     | C1,C3%n",
                    "S06", "HTTP 200 Malformed JSON", baseS06, guardS06);

            // S07: HTTP 200 OK dengan array choices kosong [] (Harus gagal, bukan jawaban kosong!)
            int baseS07 = 0, guardS07 = 0;
            for (int r = 0; r < 3; r++) {
                server.reset();
                server.enqueue(ScriptedStep.emptyChoices());
                try {
                    baseline.jawab("Halo", List.of());
                    // Jika tidak melempar exception, berarti menganggap jawaban kosong sebagai sukses (melanggar C3)
                } catch (Exception e) {
                    baseS07++;
                }

                server.reset(); guard.resetMetrics();
                server.enqueue(ScriptedStep.emptyChoices());
                try {
                    guarded.jawab("Halo", List.of());
                } catch (Exception e) {
                    if (guard.getFailedCalls() == 1) guardS07++;
                }
            }
            System.out.printf("%-6s | %-34s | %d/3 tolak kosong   | %d/3 tolak kosong   | C3,C5%n",
                    "S07", "HTTP 200 Empty Choices []", baseS07, guardS07);

            // S08: Persistent 503 (3x gagal berturut-turut) -> Harus berhenti di attempt ke-3
            int baseS08 = 0, guardS08 = 0;
            for (int r = 0; r < 3; r++) {
                server.reset();
                server.enqueue(ScriptedStep.error(503, null), ScriptedStep.error(503, null), ScriptedStep.error(503, null));
                try { baseline.jawab("Halo", List.of()); } catch (Exception e) {
                    if (server.getReceivedRequests() == 3) baseS08++;
                }

                server.reset(); guard.resetMetrics();
                server.enqueue(ScriptedStep.error(503, null), ScriptedStep.error(503, null), ScriptedStep.error(503, null));
                try { guarded.jawab("Halo", List.of()); } catch (Exception e) {
                    if (server.getReceivedRequests() == 3 && guard.getFailedCalls() == 1) guardS08++;
                }
            }
            System.out.printf("%-6s | %-34s | %d/3 (stop at K=3)  | %d/3 (stop at K=3)  | C1,C5,C6%n",
                    "S08", "Persistent HTTP 503 (3x gagal)", baseS08, guardS08);

            // S09: Integritas Transaksi POS Kasir Mini (@Tool siapkanTransaksi + Konfirmasi Sesi + Stok DB)
            int guardS09 = 0;
            for (int r = 0; r < 3; r++) {
                Produk sebelum = produkRepository.findByKode("MK01").orElseThrow();
                int stokAwal = sebelum.getStok();
                long trxAwal = transaksiRepository.count();

                server.reset(); guard.resetMetrics();
                // Simulasi 503 saat tool call pertama, lalu pulih & memanggil siapkanTransaksi("MK01:2")
                server.enqueue(
                        ScriptedStep.error(503, null),
                        ScriptedStep.okToolCall("siapkanTransaksi", "{\"item\":\"MK01:2\"}"),
                        ScriptedStep.okText("Ringkasan siap. Balas persis: YA CATAT TRANSAKSI ITEMS=MK01:2")
                );

                ChatController chatController = new ChatController(guarded, productTools, transactionTools);
                MockHttpSession session = new MockHttpSession();

                Map<String, String> res1 = chatController.kirim("Catat pembelian MK01 2 bungkus", session);
                // Stok belum boleh berkurang sebelum konfirmasi
                int stokSetelahSiapkan = produkRepository.findByKode("MK01").orElseThrow().getStok();

                Map<String, String> res2 = chatController.kirim("YA CATAT TRANSAKSI ITEMS=MK01:2", session);
                int stokAkhir = produkRepository.findByKode("MK01").orElseThrow().getStok();
                long trxAkhir = transaksiRepository.count();

                if (res1.get("jawaban").contains("YA CATAT TRANSAKSI ITEMS=MK01:2")
                        && stokSetelahSiapkan == stokAwal
                        && stokAkhir == stokAwal - 2
                        && trxAkhir == trxAwal + 1
                        && res2.get("jawaban").contains("berhasil dicatat")) {
                    guardS09++;
                }
            }
            System.out.printf("%-6s | %-34s | N/A (tanpa guard)   | %d/3 stok konsisten | POS-Safe%n",
                    "S09", "POS @Tool + 503 + Sesi Konfirmasi", guardS09);
            System.out.println("==========================================================================================");

            // Pengukuran Overhead Latensi (20 warm-up + 100 panggilan sukses)
            server.reset();
            server.setDefaultStep(ScriptedStep.okText("Pong"));
            for (int i = 0; i < 20; i++) {
                baseline.jawab("Ping", List.of());
                guarded.jawab("Ping", List.of());
            }

            List<Long> baseLatenciesUs = new ArrayList<>();
            List<Long> guardLatenciesUs = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                long t0 = System.nanoTime();
                baseline.jawab("Ping", List.of());
                baseLatenciesUs.add((System.nanoTime() - t0) / 1_000);

                long t1 = System.nanoTime();
                guarded.jawab("Ping", List.of());
                guardLatenciesUs.add((System.nanoTime() - t1) / 1_000);
            }

            Collections.sort(baseLatenciesUs);
            Collections.sort(guardLatenciesUs);
            long medBase = baseLatenciesUs.get(50);
            long medGuard = guardLatenciesUs.get(50);
            long p95Base = baseLatenciesUs.get(95);
            long p95Guard = guardLatenciesUs.get(95);

            System.out.println("\n--- PENGUKURAN OVERHEAD LATENSI (100 PANGGILAN SUKSES) ---");
            System.out.printf("Baseline Spring AI : Median = %d us | P95 = %d us%n", medBase, p95Base);
            System.out.printf("Spring AI + Guard  : Median = %d us | P95 = %d us%n", medGuard, p95Guard);
            System.out.printf("Selisih Overhead   : Median = %+d us | P95 = %+d us%n",
                    (medGuard - medBase), (p95Guard - p95Base));
            System.out.println("==========================================================================================\n");

            assertTrue(guardS01 == 3 && guardS02 == 3 && guardS03 == 3 && guardS04 == 3
                    && guardS06 == 3 && guardS07 == 3 && guardS08 == 3 && guardS09 == 3);
            assertEquals(3, guardS05);
        }
    }
}