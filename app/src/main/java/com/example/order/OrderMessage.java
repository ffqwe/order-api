package com.example.order;

import java.util.List;

public record OrderMessage(String orderId, List<OrderItem> items) {}
