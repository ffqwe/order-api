package com.example.order;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import org.mockito.ArgumentMatchers;

/**
 * T10：AcceptOrderHandler の入力チェックテスト（境界値含む）。
 * SQS はモックで差し替え、リクエストが通るかどうかだけを確かめる。
 * 400 のときは SQS に送らない。
 */
@ExtendWith(MockitoExtension.class)
class AcceptOrderHandlerTest {

    @Mock
    SqsClient sqs;

    AcceptOrderHandler handler;

    static final String QUEUE_URL = "https://sqs.ap-northeast-1.amazonaws.com/123/queue";
    static final String VALID_UUID = "550e8400-e29b-41d4-a716-446655440000";

    @BeforeEach
    void setup() {
        // 400 系テストは sendMessage を呼ばないので lenient で宣言しておく
        lenient().when(sqs.sendMessage(ArgumentMatchers.<SendMessageRequest>any()))
                .thenReturn(SendMessageResponse.builder().messageId("msg-id").build());
        handler = new AcceptOrderHandler(sqs, QUEUE_URL);
    }

    // ── T10 正常系 ────────────────────────────────────────────────────────

    @Test
    @DisplayName("T10: 正常リクエスト → 202、SQSに送信される")
    void t10_valid_202() {
        var response = handler.handleRequest(event(VALID_UUID, validBody(1)), null);

        assertEquals(202, response.get("statusCode"));
        verify(sqs, times(1)).sendMessage(ArgumentMatchers.<SendMessageRequest>any());
    }

    @Test
    @DisplayName("T10: items 1件（下限）→ 202")
    void t10_itemsMin_202() {
        var response = handler.handleRequest(event(VALID_UUID, body("P001", 1)), null);
        assertEquals(202, response.get("statusCode"));
    }

    @Test
    @DisplayName("T10: items 20件（上限）→ 202")
    void t10_itemsMax_202() {
        var items = new ArrayList<Map<String, Object>>();
        for (int i = 1; i <= 20; i++) {
            items.add(Map.of("productId", String.format("P%03d", i), "quantity", 1));
        }
        var response = handler.handleRequest(event(VALID_UUID, bodyWithItems(items)), null);
        assertEquals(202, response.get("statusCode"));
    }

    @Test
    @DisplayName("T10: quantity 1（下限）→ 202")
    void t10_quantityMin_202() {
        var response = handler.handleRequest(event(VALID_UUID, body("P001", 1)), null);
        assertEquals(202, response.get("statusCode"));
    }

    @Test
    @DisplayName("T10: quantity 99（上限）→ 202")
    void t10_quantityMax_202() {
        var response = handler.handleRequest(event(VALID_UUID, body("P001", 99)), null);
        assertEquals(202, response.get("statusCode"));
    }

    // ── T10 異常系 ────────────────────────────────────────────────────────

    @Test
    @DisplayName("T10: Idempotency-Key なし → 400、SQS未送信")
    void t10_missingIdempotencyKey_400() {
        var event = event(null, validBody(1));
        assertEquals(400, handler.handleRequest(event, null).get("statusCode"));
        verify(sqs, never()).sendMessage(ArgumentMatchers.<SendMessageRequest>any());
    }

    @Test
    @DisplayName("T10: Idempotency-Key が UUID 形式でない → 400、SQS未送信")
    void t10_invalidUuid_400() {
        var event = event("not-a-uuid", validBody(1));
        assertEquals(400, handler.handleRequest(event, null).get("statusCode"));
        verify(sqs, never()).sendMessage(ArgumentMatchers.<SendMessageRequest>any());
    }

    @Test
    @DisplayName("T10: items 空リスト → 400、SQS未送信")
    void t10_emptyItems_400() {
        assertEquals(400, handler.handleRequest(event(VALID_UUID, "{\"items\":[]}"), null).get("statusCode"));
        verify(sqs, never()).sendMessage(ArgumentMatchers.<SendMessageRequest>any());
    }

    @Test
    @DisplayName("T10: items 21件（上限超え）→ 400、SQS未送信")
    void t10_itemsTooMany_400() {
        var items = new ArrayList<Map<String, Object>>();
        for (int i = 1; i <= 21; i++) {
            items.add(Map.of("productId", String.format("P%03d", i), "quantity", 1));
        }
        assertEquals(400, handler.handleRequest(event(VALID_UUID, bodyWithItems(items)), null).get("statusCode"));
        verify(sqs, never()).sendMessage(ArgumentMatchers.<SendMessageRequest>any());
    }

    @ParameterizedTest
    @DisplayName("T10: productId が不正 → 400")
    @ValueSource(strings = {"", "lower", "P-001", "P 001", "TOOLONGNAMETHATEXCEEDS20CHARS"})
    void t10_invalidProductId_400(String productId) {
        assertEquals(400, handler.handleRequest(event(VALID_UUID, body(productId, 1)), null).get("statusCode"));
        verify(sqs, never()).sendMessage(ArgumentMatchers.<SendMessageRequest>any());
    }

    @Test
    @DisplayName("T10: quantity 0（下限未満）→ 400、SQS未送信")
    void t10_quantityZero_400() {
        assertEquals(400, handler.handleRequest(event(VALID_UUID, body("P001", 0)), null).get("statusCode"));
        verify(sqs, never()).sendMessage(ArgumentMatchers.<SendMessageRequest>any());
    }

    @Test
    @DisplayName("T10: quantity 100（上限超え）→ 400、SQS未送信")
    void t10_quantityTooLarge_400() {
        assertEquals(400, handler.handleRequest(event(VALID_UUID, body("P001", 100)), null).get("statusCode"));
        verify(sqs, never()).sendMessage(ArgumentMatchers.<SendMessageRequest>any());
    }

    @Test
    @DisplayName("T10: productId が重複 → 400、SQS未送信")
    void t10_duplicateProductId_400() {
        String dupBody = "{\"items\":[{\"productId\":\"P001\",\"quantity\":1},{\"productId\":\"P001\",\"quantity\":2}]}";
        assertEquals(400, handler.handleRequest(event(VALID_UUID, dupBody), null).get("statusCode"));
        verify(sqs, never()).sendMessage(ArgumentMatchers.<SendMessageRequest>any());
    }

    @Test
    @DisplayName("T10: SQS送信失敗 → 503")
    void t10_sqsFails_503() {
        when(sqs.sendMessage(ArgumentMatchers.<SendMessageRequest>any())).thenThrow(new RuntimeException("SQS error"));
        assertEquals(503, handler.handleRequest(event(VALID_UUID, validBody(1)), null).get("statusCode"));
    }

    // ── ヘルパー ─────────────────────────────────────────────────────────

    private static Map<String, Object> event(String idempotencyKey, String body) {
        Map<String, Object> event = new HashMap<>();
        Map<String, String> headers = new HashMap<>();
        if (idempotencyKey != null) headers.put("idempotency-key", idempotencyKey);
        event.put("headers", headers);
        event.put("body", body);
        event.put("isBase64Encoded", false);
        return event;
    }

    private static String validBody(int qty) {
        return body("P001", qty);
    }

    private static String body(String productId, int qty) {
        return "{\"items\":[{\"productId\":\"" + productId + "\",\"quantity\":" + qty + "}]}";
    }

    private static String bodyWithItems(List<Map<String, Object>> items) {
        var sb = new StringBuilder("{\"items\":[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(",");
            var item = items.get(i);
            sb.append("{\"productId\":\"").append(item.get("productId"))
              .append("\",\"quantity\":").append(item.get("quantity")).append("}");
        }
        sb.append("]}");
        return sb.toString();
    }
}
