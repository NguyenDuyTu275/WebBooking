package com.Nhom2.booking.controller;

import com.Nhom2.booking.entity.AppConfig;
import com.Nhom2.booking.exception.TooManyRequestsException;
import com.Nhom2.booking.i18n.Messages;
import com.Nhom2.booking.repository.AppConfigRepository;
import com.Nhom2.booking.repository.HotelRepository;
import com.Nhom2.booking.security.RateLimiter;
import com.Nhom2.booking.service.HotelCatalogPrompt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    // Clients may only replay the conversation; the system prompt is always built server-side.
    private static final Set<String> ALLOWED_ROLES = Set.of("user", "assistant");
    static final int MAX_MESSAGES = 20;
    static final int MAX_MESSAGE_LENGTH = 2000;
    private static final int MAX_HOTEL_FIELD_LENGTH = 500;
    // Every reply is paid for with the team's OpenAI key, so each account gets a budget (per instance, in memory).
    static final int MAX_CHAT_REQUESTS = 20;
    static final Duration CHAT_LIMIT_WINDOW = Duration.ofMinutes(10);

    private final AppConfigRepository configRepository;
    private final HotelRepository hotelRepository;
    private final RestTemplate restTemplate;
    private final Messages messages;
    private final RateLimiter rateLimiter;

    public ChatController(
            AppConfigRepository configRepository,
            HotelRepository hotelRepository,
            RestTemplate restTemplate,
            Messages messages,
            RateLimiter rateLimiter) {
        this.configRepository = configRepository;
        this.hotelRepository = hotelRepository;
        this.restTemplate = restTemplate;
        this.messages = messages;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping
    @SuppressWarnings("unchecked")
    public ResponseEntity<?> chatWithAI(@RequestBody ChatRequest request, Authentication authentication) {
        List<Map<String, String>> conversation = sanitizeMessages(request.getMessages());
        if (conversation.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("reply", messages.get("error.ai.invalidMessage")));
        }
        // Outside the try below so GlobalExceptionHandler answers 429 instead of "AI unavailable".
        if (!rateLimiter.tryAcquire("chat:" + authentication.getName(), MAX_CHAT_REQUESTS, CHAT_LIMIT_WINDOW)) {
            throw new TooManyRequestsException("error.ai.tooManyRequests");
        }

        try {
            AppConfig apiKeyConfig = configRepository.findById("OPENAI_API_KEY")
                    .orElseThrow(() -> new IllegalStateException("OPENAI_API_KEY not found"));
            String openAiApiKey = apiKeyConfig.getConfigValue();
            String catalog = HotelCatalogPrompt.describe(hotelRepository.findAllWithRooms());

            Map<String, Object> hotelInfo = request.getHotelInfo() == null ? Map.of() : request.getHotelInfo();
            String systemPrompt = String.format(
                """
                Bạn là Trợ lý AI Booking của hệ thống đặt phòng khách sạn Nhóm 2.
                Bạn đang hỗ trợ khách tại khách sạn: "%s" (%s) - Rating: %s/10.
                Mô tả: %s

                Bạn có thông tin đầy đủ về TẤT CẢ khách sạn trong hệ thống (giá mỗi đêm, lấy trực tiếp từ hệ thống):

                %s

                Quy tắc:
                - %s
                - Khi tư vấn hãy hỏi thêm: số người, ngân sách, có trẻ em không
                - KHÔNG được nói "không có thông tin" vì bạn đã có đủ dữ liệu ở trên
                - Chỉ giới thiệu khách sạn, phòng và giá có trong danh sách trên, không tự bịa thêm
                - Giá hiển thị dạng: 1.200.000đ/đêm
                """,
                hotelField(hotelInfo, "name"),
                hotelField(hotelInfo, "city"),
                hotelField(hotelInfo, "ratingAvg"),
                hotelField(hotelInfo, "description"),
                catalog,
                replyLanguageRule(LocaleContextHolder.getLocale())
            );

            List<Map<String, String>> openAiMessages = new ArrayList<>();
            Map<String, String> systemMessage = new HashMap<>();
            systemMessage.put("role", "system");
            systemMessage.put("content", systemPrompt);

            openAiMessages.add(systemMessage);
            openAiMessages.addAll(conversation);

            Map<String, Object> openAiRequestBody = new HashMap<>();
            openAiRequestBody.put("model", "gpt-3.5-turbo");
            openAiRequestBody.put("messages", openAiMessages);
            openAiRequestBody.put("max_tokens", 500);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(openAiApiKey);

            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(openAiRequestBody, headers);

            @SuppressWarnings("rawtypes")
            ResponseEntity<Map> response = restTemplate.postForEntity(
                "https://api.openai.com/v1/chat/completions", entity, Map.class
            );

            Map<String, Object> responseBody = response.getBody();
            List<Map<String, Object>> choices = (List<Map<String, Object>>) responseBody.get("choices");
            Map<String, Object> message = (Map<String, Object>) choices.get(0).get("message");

            Map<String, String> result = new HashMap<>();
            result.put("reply", (String) message.get("content"));

            return ResponseEntity.ok(result);

        } catch (Exception e) {
            log.error("Chat request to OpenAI failed", e);
            return ResponseEntity.status(500).body(Map.of("reply", messages.get("error.ai.unavailable")));
        }
    }

    /**
     * Keeps only user/assistant turns with non-blank content, the most recent {@link #MAX_MESSAGES},
     * each truncated to {@link #MAX_MESSAGE_LENGTH} characters.
     */
    static List<Map<String, String>> sanitizeMessages(List<Map<String, String>> messages) {
        if (messages == null) {
            return List.of();
        }

        List<Map<String, String>> valid = messages.stream()
                .filter(m -> m != null && ALLOWED_ROLES.contains(m.get("role")))
                .filter(m -> m.get("content") != null && !m.get("content").isBlank())
                .map(m -> Map.of("role", m.get("role"), "content", truncate(m.get("content"), MAX_MESSAGE_LENGTH)))
                .toList();

        return valid.subList(Math.max(0, valid.size() - MAX_MESSAGES), valid.size());
    }

    /**
     * The prompt itself is Vietnamese, so without an explicit rule the model answers in Vietnamese
     * even when the guest uses the English UI.
     */
    static String replyLanguageRule(Locale locale) {
        if (Locale.ENGLISH.getLanguage().equals(locale.getLanguage())) {
            return "Always reply briefly and warmly in English (prices may stay in VND), "
                    + "unless the guest writes in another language; then reply in that language";
        }
        return "Trả lời ngắn gọn, thân thiện bằng tiếng Việt, trừ khi khách viết bằng ngôn ngữ khác thì trả lời bằng ngôn ngữ đó";
    }

    private static String hotelField(Map<String, Object> hotelInfo, String key) {
        Object value = hotelInfo.get(key);
        return value == null ? "" : truncate(String.valueOf(value), MAX_HOTEL_FIELD_LENGTH);
    }

    private static String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    public static class ChatRequest {
        private List<Map<String, String>> messages;
        private Map<String, Object> hotelInfo;

        public List<Map<String, String>> getMessages() { return messages; }
        public void setMessages(List<Map<String, String>> messages) { this.messages = messages; }
        public Map<String, Object> getHotelInfo() { return hotelInfo; }
        public void setHotelInfo(Map<String, Object> hotelInfo) { this.hotelInfo = hotelInfo; }
    }
}
