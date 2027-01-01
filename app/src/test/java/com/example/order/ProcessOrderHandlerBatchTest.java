package com.example.order;

import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * T8, T9：ProcessOrderHandler のバッチ処理テスト。
 * OrderProcessor はモックで差し替え、ハンドラーの失敗集計ロジックだけを確かめる。
 */
@ExtendWith(MockitoExtension.class)
class ProcessOrderHandlerBatchTest {

    @Mock
    OrderProcessor processor;

    ProcessOrderHandler handler;

    @BeforeEach
    void setup() {
        handler = new ProcessOrderHandler(processor);
    }

    // ── T8 ──────────────────────────────────────────────────────────────
    @Test
    @DisplayName("T8: 3件バッチで2件目だけ失敗 → 2件目のmessageIdだけ返す、1・3件目は処理済み")
    void t8_middleMessageFails_onlyMiddleInFailures() throws Exception {
        var msg1 = sqsMessage("id-1", validJson("order-1"));
        var msg2 = sqsMessage("id-2", validJson("order-2"));
        var msg3 = sqsMessage("id-3", validJson("order-3"));

        // 2件目だけ例外を投げる
        // argThat は null で評価されることがあるため null チェックが必要
        when(processor.process(argThat(o -> o != null && "order-1".equals(o.orderId()))))
                .thenReturn(OrderProcessor.Result.COMPLETED);
        when(processor.process(argThat(o -> o != null && "order-2".equals(o.orderId()))))
                .thenThrow(new RuntimeException("一時的な失敗"));
        when(processor.process(argThat(o -> o != null && "order-3".equals(o.orderId()))))
                .thenReturn(OrderProcessor.Result.COMPLETED);

        SQSBatchResponse response = handler.handleRequest(sqsEvent(msg1, msg2, msg3), null);

        // 2件目だけが failures に含まれる
        assertEquals(1, response.getBatchItemFailures().size());
        assertEquals("id-2", response.getBatchItemFailures().get(0).getItemIdentifier());
        // 1・3件目は処理された
        verify(processor, times(3)).process(any());
    }

    // ── T9 ──────────────────────────────────────────────────────────────
    @Test
    @DisplayName("T9: 壊れたJSONを含むバッチ → その1件だけを失敗として返す")
    void t9_brokenJson_onlyBrokenInFailures() throws Exception {
        var good    = sqsMessage("id-good",   validJson("order-good"));
        var broken  = sqsMessage("id-broken", "{invalid json}");

        when(processor.process(any())).thenReturn(OrderProcessor.Result.COMPLETED);

        SQSBatchResponse response = handler.handleRequest(sqsEvent(good, broken), null);

        // broken JSON のメッセージだけが failures に含まれる
        assertEquals(1, response.getBatchItemFailures().size());
        assertEquals("id-broken", response.getBatchItemFailures().get(0).getItemIdentifier());
        // 正常なメッセージは処理された
        verify(processor, times(1)).process(any());
    }

    // ── ヘルパー ─────────────────────────────────────────────────────────

    private static String validJson(String orderId) {
        return "{\"orderId\":\"" + orderId + "\",\"items\":[{\"productId\":\"P001\",\"quantity\":1}]}";
    }

    private static SQSEvent.SQSMessage sqsMessage(String id, String body) {
        var msg = new SQSEvent.SQSMessage();
        msg.setMessageId(id);
        msg.setBody(body);
        return msg;
    }

    private static SQSEvent sqsEvent(SQSEvent.SQSMessage... messages) {
        var event = new SQSEvent();
        event.setRecords(List.of(messages));
        return event;
    }
}
