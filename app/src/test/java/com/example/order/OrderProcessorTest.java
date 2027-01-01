package com.example.order;

import org.junit.jupiter.api.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;

import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * T1〜T7：OrderProcessor の冪等性テスト。DynamoDB Local を使う（モック不可）。
 * OrderProcessor#process() が実装されるまでテストは失敗する。
 */
@Testcontainers
class OrderProcessorTest {

    @Container
    static final GenericContainer<?> dynamoDbLocal =
            new GenericContainer<>("amazon/dynamodb-local:latest")
                    .withExposedPorts(8000)
                    .withCommand("-jar DynamoDBLocal.jar -inMemory -sharedDb");

    private static DynamoDbClient dynamo;
    private static OrderProcessor processor;

    static final String ORDERS = "Orders";
    static final String STOCK  = "Stock";

    @BeforeAll
    static void setup() {
        dynamo = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://localhost:" + dynamoDbLocal.getMappedPort(8000)))
                .region(Region.of("ap-northeast-1"))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("test", "test")))
                .build();
        processor = new OrderProcessor(dynamo, ORDERS, STOCK);
        createTable(ORDERS, "orderId");
        createTable(STOCK,  "productId");
    }

    @BeforeEach
    void cleanTables() {
        clearTable(ORDERS, "orderId");
        clearTable(STOCK,  "productId");
    }

    // ── T1 ──────────────────────────────────────────────────────────────
    @Test
    @DisplayName("T1: 在庫10・2個注文 → COMPLETED、在庫8")
    void t1_stockEnough_completed() {
        putStock("P001", 10);
        var order = order("P001", 2);

        assertEquals(OrderProcessor.Result.COMPLETED, processor.process(order));
        assertEquals(8, getStock("P001"));
    }

    // ── T2 ──────────────────────────────────────────────────────────────
    @Test
    @DisplayName("T2: 同じ注文を再処理 → DUPLICATE、在庫8のまま")
    void t2_duplicateOrder_noop() {
        putStock("P001", 10);
        var order = order("P001", 2);

        processor.process(order);                                    // 1回目
        assertEquals(OrderProcessor.Result.DUPLICATE, processor.process(order)); // 2回目
        assertEquals(8, getStock("P001"));
    }

    // ── T3 ──────────────────────────────────────────────────────────────
    @Test
    @DisplayName("T3: 在庫8・8個注文を2回 → 1回目COMPLETED、2回目DUPLICATE（REJECTEDにならない）")
    void t3_stockExactlyZeroAfterFirst_secondIsDuplicate() {
        putStock("P001", 8);
        var order = order("P001", 8);

        assertEquals(OrderProcessor.Result.COMPLETED, processor.process(order));
        assertEquals(0, getStock("P001"));
        // 2回目：在庫は0だが orderId が記録済みなので DUPLICATE が返る
        assertEquals(OrderProcessor.Result.DUPLICATE, processor.process(order));
        assertEquals(0, getStock("P001"));
    }

    // ── T4 ──────────────────────────────────────────────────────────────
    @Test
    @DisplayName("T4: 2商品のうち片方在庫不足 → REJECTED、もう片方の在庫も変化なし")
    void t4_oneItemOutOfStock_allOrNothing() {
        putStock("P001", 10);
        putStock("P002", 0); // 在庫なし
        var items = List.of(new OrderItem("P001", 1), new OrderItem("P002", 1));
        var order = new OrderMessage(UUID.randomUUID().toString(), items);

        assertEquals(OrderProcessor.Result.REJECTED, processor.process(order));
        // トランザクションなので P001 の在庫も減っていない
        assertEquals(10, getStock("P001"));
    }

    // ── T5 ──────────────────────────────────────────────────────────────
    @Test
    @DisplayName("T5: 存在しない商品を注文 → REJECTED")
    void t5_productNotFound_rejected() {
        // Stock テーブルに P001 が存在しない
        var order = order("P001", 1);
        assertEquals(OrderProcessor.Result.REJECTED, processor.process(order));
    }

    // ── T6 ──────────────────────────────────────────────────────────────
    @Test
    @DisplayName("T6: REJECTED後に在庫追加して再処理 → DUPLICATE、注文はREJECTEDのまま")
    void t6_afterRejected_addStock_stillDuplicate() {
        putStock("P001", 0); // 在庫なし → REJECTED
        var order = order("P001", 1);

        assertEquals(OrderProcessor.Result.REJECTED, processor.process(order));

        // 在庫を追加しても同じ orderId は再処理されない
        putStock("P001", 10);
        assertEquals(OrderProcessor.Result.DUPLICATE, processor.process(order));

        // 注文の status は REJECTED のまま
        var item = dynamo.getItem(GetItemRequest.builder()
                .tableName(ORDERS)
                .key(Map.of("orderId", AttributeValue.fromS(order.orderId())))
                .build()).item();
        assertEquals("REJECTED", item.get("status").s());
    }

    // ── T7 ──────────────────────────────────────────────────────────────
    @Test
    @DisplayName("T7: 同じ注文を10スレッドで同時処理 → 在庫は1回分だけ減る")
    void t7_concurrent_stockReducedOnce() throws Exception {
        putStock("P001", 10);
        var order = order("P001", 2);

        int threads = 10;
        var latch   = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(threads);
        var completed  = new AtomicInteger(0);
        var duplicated = new AtomicInteger(0);

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                try {
                    latch.await();
                    // 一時的な失敗（TransactionConflict 等）は最大5回リトライ
                    for (int attempt = 0; attempt < 5; attempt++) {
                        try {
                            OrderProcessor.Result r = processor.process(order);
                            if (r == OrderProcessor.Result.COMPLETED) completed.incrementAndGet();
                            else if (r == OrderProcessor.Result.DUPLICATE) duplicated.incrementAndGet();
                            return;
                        } catch (software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException e) {
                            boolean isConflict = e.cancellationReasons().stream()
                                    .anyMatch(cr -> "TransactionConflict".equals(cr.code()));
                            if (!isConflict || attempt == 4) throw e;
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    // 最終的に失敗した場合はカウントしない
                }
            });
        }

        latch.countDown();
        executor.shutdown();
        assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));

        assertEquals(8, getStock("P001"), "在庫は1回だけ減る（10-2=8）");
        assertEquals(1, completed.get(), "COMPLETED は1回だけ");
    }

    // ── ヘルパー ─────────────────────────────────────────────────────────

    private static OrderMessage order(String productId, int qty) {
        return new OrderMessage(UUID.randomUUID().toString(),
                List.of(new OrderItem(productId, qty)));
    }

    private void putStock(String productId, long count) {
        dynamo.putItem(PutItemRequest.builder()
                .tableName(STOCK)
                .item(Map.of(
                        "productId",  AttributeValue.fromS(productId),
                        "stockCount", AttributeValue.fromN(String.valueOf(count))))
                .build());
    }

    private long getStock(String productId) {
        var r = dynamo.getItem(GetItemRequest.builder()
                .tableName(STOCK)
                .key(Map.of("productId", AttributeValue.fromS(productId)))
                .build());
        if (!r.hasItem() || !r.item().containsKey("stockCount")) return 0;
        return Long.parseLong(r.item().get("stockCount").n());
    }

    private static void createTable(String name, String hashKey) {
        try {
            dynamo.createTable(CreateTableRequest.builder()
                    .tableName(name)
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(AttributeDefinition.builder()
                            .attributeName(hashKey)
                            .attributeType(ScalarAttributeType.S)
                            .build())
                    .keySchema(KeySchemaElement.builder()
                            .attributeName(hashKey)
                            .keyType(KeyType.HASH)
                            .build())
                    .build());
        } catch (ResourceInUseException ignored) {}
    }

    private static void clearTable(String tableName, String hashKey) {
        var items = dynamo.scan(r -> r.tableName(tableName)).items();
        for (var item : items) {
            dynamo.deleteItem(DeleteItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(hashKey, item.get(hashKey)))
                    .build());
        }
    }
}
