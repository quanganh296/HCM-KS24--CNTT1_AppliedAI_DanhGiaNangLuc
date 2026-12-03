package vn.rikkei.libra.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import vn.rikkei.libra.common.BusinessException;

@Component
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);
    private static final long MAX_RETRY_AFTER_MS = 3_000L;
    private static final long DEFAULT_RETRY_AFTER_MS = 1_000L;

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int timeoutSeconds;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public LlmClient(
            @Value("${llm.base-url}") String baseUrl,
            @Value("${llm.api-key:}") String apiKey,
            @Value("${llm.model}") String model,
            @Value("${llm.timeout-seconds:20}") int timeoutSeconds,
            ObjectMapper objectMapper) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model == null ? "" : model.trim();
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(this.timeoutSeconds))
                .build();
    }

    public String getModel() {
        return model;
    }

    /**
     * Gọi API Chat Completions kiểu OpenAI.
     * - Trả về nội dung choices[0].message.content (hoặc null nếu cấu trúc body 200 không hợp lệ).
     * - Nếu gặp HTTP 429: chờ theo Retry-After (tối đa 3 giây) và thử lại đúng 1 lần.
     * - Nếu gặp lỗi HTTP khác, không kết nối được, hoặc quá thời gian: ném 503 AI_UNAVAILABLE.
     */
    public String chatCompletion(String systemPrompt, String userPrompt) {
        HttpRequest request = buildRequest(systemPrompt, userPrompt);
        HttpResponse<String> response = sendWithRetryOn429(request);

        if (response.statusCode() != 200) {
            log.warn("LLM trả mã HTTP {} (model={})", response.statusCode(), model);
            throw unavailable();
        }

        try {
            JsonNode root = objectMapper.readTree(response.body());
            JsonNode contentNode = root.path("choices").path(0).path("message").path("content");
            if (!contentNode.isTextual()) {
                return null;
            }
            return contentNode.asText();
        } catch (Exception ex) {
            log.warn("Không đọc được envelope JSON từ LLM: {}", ex.getClass().getSimpleName());
            return null;
        }
    }

    private HttpRequest buildRequest(String systemPrompt, String userPrompt) {
        try {
            String normalizedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            URI uri = URI.create(normalizedBase + "/chat/completions");

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("temperature", 0.2);
            body.put("response_format", Map.of("type", "json_object"));
            body.put("messages", List.of(
                    Map.of("role", "system", "content", systemPrompt),
                    Map.of("role", "user", "content", userPrompt)
            ));

            String payload = objectMapper.writeValueAsString(body);
            return HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
        } catch (Exception ex) {
            log.warn("Không tạo được request gửi LLM: {}", ex.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private HttpResponse<String> sendWithRetryOn429(HttpRequest request) {
        HttpResponse<String> response = executeSend(request);
        if (response.statusCode() == 429) {
            long delayMs = parseRetryAfterMillis(response.headers().firstValue("Retry-After"));
            log.warn("LLM trả 429, chờ {}ms rồi thử lại 1 lần", delayMs);
            sleepQuietly(delayMs);
            response = executeSend(request);
        }
        return response;
    }

    private HttpResponse<String> executeSend(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Request gọi LLM bị ngắt");
            throw unavailable();
        } catch (IOException ex) {
            log.warn("Không gọi được LLM ({})", ex.getClass().getSimpleName());
            throw unavailable();
        } catch (RuntimeException ex) {
            log.warn("Lỗi bất ngờ khi gọi LLM ({})", ex.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private long parseRetryAfterMillis(Optional<String> headerValue) {
        if (headerValue.isEmpty() || headerValue.get().isBlank()) {
            return DEFAULT_RETRY_AFTER_MS;
        }
        String raw = headerValue.get().trim();
        try {
            double seconds = Double.parseDouble(raw);
            if (seconds < 0) {
                return DEFAULT_RETRY_AFTER_MS;
            }
            long millis = (long) Math.ceil(seconds * 1_000.0);
            return Math.min(millis, MAX_RETRY_AFTER_MS);
        } catch (NumberFormatException ignored) {
            // Có thể là định dạng HTTP-date (RFC 1123)
        }
        try {
            Instant target = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            long millis = Duration.between(Instant.now(), target).toMillis();
            if (millis < 0) {
                return 0L;
            }
            return Math.min(millis, MAX_RETRY_AFTER_MS);
        } catch (Exception ignored) {
            return DEFAULT_RETRY_AFTER_MS;
        }
    }

    private void sleepQuietly(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    private BusinessException unavailable() {
        return new BusinessException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "AI_UNAVAILABLE",
                "Dịch vụ AI tạm thời không phản hồi");
    }
}
