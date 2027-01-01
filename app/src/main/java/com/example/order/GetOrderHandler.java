package com.example.order;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * GET /orders/{orderId} 照会ハンドラー。
 * DynamoDB の Orders テーブルを GetItem で1件取得する。
 * 未処理・存在しない場合は 404 を返す（クライアントは「まだ処理中」とみなして再確認する）。
 */
public class GetOrderHandler implements RequestHandler<Map<String, Object>, Map<String, Object>> {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final DynamoDbClient dynamoDb;
    private final String ordersTable;

    public GetOrderHandler() {
        this.dynamoDb = DynamoDbClient.create();
        this.ordersTable = System.getenv("ORDERS_TABLE");
    }

    GetOrderHandler(DynamoDbClient dynamoDb, String ordersTable) {
        this.dynamoDb = dynamoDb;
        this.ordersTable = ordersTable;
    }

    @Override
    public Map<String, Object> handleRequest(Map<String, Object> event, Context context) {
        @SuppressWarnings("unchecked")
        var pathParams = (Map<String, String>) event.getOrDefault("pathParameters", Map.of());
        String orderId = pathParams.get("orderId");

        if (orderId == null || orderId.isBlank()) {
            return error(400, "INVALID_REQUEST", "orderId を指定してください");
        }

        var item = dynamoDb.getItem(GetItemRequest.builder()
                .tableName(ordersTable)
                .key(Map.of("orderId", AttributeValue.fromS(orderId)))
                .build()).item();

        if (item == null || item.isEmpty()) {
            return error(404, "ORDER_NOT_FOUND", "注文が見つかりません: " + orderId);
        }

        String status = item.get("status").s();
        // DynamoDB の items は予約語なので ExpressionAttributeNames が必要だが
        // GetItem では属性名をそのまま使える
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = MAPPER.convertValue(
                item.get("items").l().stream()
                        .map(av -> Map.of(
                                "productId", av.m().get("productId").s(),
                                "quantity", Integer.parseInt(av.m().get("quantity").n())))
                        .collect(Collectors.toList()),
                List.class);

        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("orderId", orderId);
        body.put("status", status);
        if (item.containsKey("reason")) {
            body.put("reason", item.get("reason").s());
        }
        body.put("items", items);

        return response(200, body);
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
