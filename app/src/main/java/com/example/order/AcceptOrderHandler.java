package com.example.order;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * POST /orders 受付ハンドラー。
 * 入力チェックと SQS への送信だけを行い、すぐ 202 を返す。
 * 判断は OrderValidator に委譲する。
 */
public class AcceptOrderHandler implements RequestHandler<Map<String, Object>, Map<String, Object>> {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final SqsClient sqs;
    private final String queueUrl;
    private final OrderValidator validator;

    public AcceptOrderHandler() {
        this.sqs = SqsClient.create();
        this.queueUrl = System.getenv("ORDER_QUEUE_URL");
        this.validator = new OrderValidator();
    }

    AcceptOrderHandler(SqsClient sqs, String queueUrl) {
        this.sqs = sqs;
        this.queueUrl = queueUrl;
        this.validator = new OrderValidator();
    }

    @Override
    public Map<String, Object> handleRequest(Map<String, Object> event, Context context) {
        // HTTP API ではヘッダー名が小文字になる
        @SuppressWarnings("unchecked")
        var headers = (Map<String, String>) event.getOrDefault("headers", Map.of());
        String orderId = headers.get("idempotency-key");

        String body = OrderValidator.decodeBody(event);

        List<OrderItem> items;
        try {
            Map<String, Object> parsed = MAPPER.readValue(body, new TypeReference<>() {});
            items = MAPPER.convertValue(parsed.get("items"), new TypeReference<>() {});
        } catch (Exception e) {
            return error(400, "INVALID_REQUEST", "リクエスト本文が JSON ではありません");
        }

        var result = validator.validate(orderId, items);
        if (!result.valid()) {
            return error(400, "INVALID_REQUEST", result.errorMessage());
        }

        // productId の昇順に並べてから送る（比較しやすくするため）
        items = items.stream().sorted(Comparator.comparing(OrderItem::productId)).toList();

        try {
            String messageBody = MAPPER.writeValueAsString(new OrderMessage(orderId, items));
            sqs.sendMessage(SendMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .messageBody(messageBody)
                    .build());
        } catch (Exception e) {
            return error(503, "TEMPORARILY_UNAVAILABLE", "しばらく待ってから再試行してください");
        }

        return response(202, Map.of("orderId", orderId, "status", "ACCEPTED"));
    }

    private static Map<String, Object> response(int status, Object body) {
        try {
            return Map.of(
                    "statusCode", status,
                    "headers", Map.of("Content-Type", "application/json"),
                    "body", MAPPER.writeValueAsString(body));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Map<String, Object> error(int status, String code, String message) {
        return response(status, Map.of("code", code, "message", message));
    }
}
