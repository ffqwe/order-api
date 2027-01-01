package com.example.order;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.util.ArrayList;

/**
 * SQS トリガーの処理 Lambda ハンドラー。
 * メッセージを1件ずつ OrderProcessor に渡し、失敗した messageId だけを返す。
 * 例外をハンドラーの外へ投げるとバッチ全体が再配信されるため、ここで必ず catch する。
 */
public class ProcessOrderHandler implements RequestHandler<SQSEvent, SQSBatchResponse> {

    private static final Logger log = LoggerFactory.getLogger(ProcessOrderHandler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final OrderProcessor processor;

    public ProcessOrderHandler() {
        var dynamoDb = DynamoDbClient.create();
        this.processor = new OrderProcessor(dynamoDb,
                System.getenv("ORDERS_TABLE"),
                System.getenv("STOCK_TABLE"));
    }

    ProcessOrderHandler(OrderProcessor processor) {
        this.processor = processor;
    }

    @Override
    public SQSBatchResponse handleRequest(SQSEvent event, Context context) {
        var failures = new ArrayList<SQSBatchResponse.BatchItemFailure>();

        for (var record : event.getRecords()) {
            String messageId = record.getMessageId();
            try {
                OrderMessage order = MAPPER.readValue(record.getBody(), OrderMessage.class);
                OrderProcessor.Result result = processor.process(order);
                log.info("{\"orderId\":\"{}\",\"messageId\":\"{}\",\"result\":\"{}\"}",
                        order.orderId(), messageId, result);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                // JSON が壊れている → 何度再試行しても直らないので失敗として返し DLQ へ
                log.error("{\"messageId\":\"{}\",\"error\":\"invalid JSON\"}", messageId);
                failures.add(SQSBatchResponse.BatchItemFailure.builder()
                        .withItemIdentifier(messageId).build());
            } catch (Exception e) {
                // 一時的な失敗 → 再配信させる
                log.error("{\"messageId\":\"{}\",\"error\":\"{}\"}", messageId, e.getMessage());
                failures.add(SQSBatchResponse.BatchItemFailure.builder()
                        .withItemIdentifier(messageId).build());
            }
        }

        return SQSBatchResponse.builder().withBatchItemFailures(failures).build();
    }
}
