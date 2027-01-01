package com.example.order;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * 冪等性を含む注文業務処理。
 * TransactWriteItems で注文の記録と在庫の更新を1操作にまとめる（仕様書 §6 参照）。
 * 中身はユーザーが実装する。
 */
public class OrderProcessor {

    public enum Result { COMPLETED, REJECTED, DUPLICATE }

    private final DynamoDbClient dynamoDb;
    private final String ordersTable;
    private final String stockTable;

    public OrderProcessor(DynamoDbClient dynamoDb, String ordersTable, String stockTable) {
        this.dynamoDb = dynamoDb;
        this.ordersTable = ordersTable;
        this.stockTable = stockTable;
    }

    /**
     * 注文を処理する。
     * - COMPLETED: 注文を記録し、在庫を減らした
     * - REJECTED:  在庫不足または商品なし。注文は REJECTED で記録済み
     * - DUPLICATE: 同じ orderId が既に処理済み。何もしない
     * 一時的な失敗（スロットリングなど）は例外を投げて SQS に再配信させる
     */
    public Result process(OrderMessage order) {
        throw new UnsupportedOperationException("OrderProcessor#process は未実装です");
    }
}
