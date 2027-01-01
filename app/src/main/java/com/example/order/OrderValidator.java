package com.example.order;

import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 受付 Lambda のリクエスト入力チェック。
 * AWS Lambda から受け取った Map（API Gateway のイベント）を検証する。
 */
public class OrderValidator {

    private static final Pattern UUID_PATTERN =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern PRODUCT_ID_PATTERN = Pattern.compile("^[A-Z0-9]{1,20}$");

    public record ValidationResult(boolean valid, String errorMessage) {
        public static ValidationResult ok() { return new ValidationResult(true, null); }
        public static ValidationResult error(String msg) { return new ValidationResult(false, msg); }
    }

    /**
     * @param orderId Idempotency-Key ヘッダーの値（HTTP API では小文字で届く）
     * @param items   デシリアライズ済みの注文明細
     */
    public ValidationResult validate(String orderId, List<OrderItem> items) {
        if (orderId == null || !UUID_PATTERN.matcher(orderId).matches()) {
            return ValidationResult.error("Idempotency-Key は UUID 形式で指定してください");
        }
        if (items == null || items.isEmpty() || items.size() > 20) {
            return ValidationResult.error("items は 1〜20 件で指定してください");
        }
        var seen = new HashSet<String>();
        for (var item : items) {
            if (item.productId() == null || !PRODUCT_ID_PATTERN.matcher(item.productId()).matches()) {
                return ValidationResult.error("productId は ^[A-Z0-9]{1,20}$ の形式で指定してください: " + item.productId());
            }
            if (item.quantity() < 1 || item.quantity() > 99) {
                return ValidationResult.error("quantity は 1〜99 の整数で指定してください: " + item.quantity());
            }
            if (!seen.add(item.productId())) {
                // 同一 productId を2回更新すると TransactWriteItems が失敗するため
                return ValidationResult.error("productId が重複しています: " + item.productId());
            }
        }
        return ValidationResult.ok();
    }

    /** HTTP API のボディ。isBase64Encoded が true の場合は Base64 デコードして返す */
    public static String decodeBody(Map<String, Object> event) {
        Object body = event.get("body");
        if (body == null) return null;
        Boolean encoded = (Boolean) event.get("isBase64Encoded");
        if (Boolean.TRUE.equals(encoded)) {
            return new String(Base64.getDecoder().decode(body.toString()));
        }
        return body.toString();
    }
}
