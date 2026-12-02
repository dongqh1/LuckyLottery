package com.dongqh.lottery.service.drawqueue;

final class LotteryDrawQueueRedisKeys {
    static final String STREAM = "lottery:{draw}:orders";
    static final String GROUP = "lottery-draw-workers";

    private LotteryDrawQueueRedisKeys() {
    }

    static String dispatchKey(long orderId) {
        return "lottery:{draw}:dispatch:" + orderId;
    }

    static String inventoryHashKey(long activityId) {
        return "lottery:{" + activityId + "}:inventory";
    }

    static String inventoryField(long activityPrizeId) {
        return "stock:" + activityPrizeId;
    }

    static String reservationField(String requestId) {
        return "request:" + requestId;
    }
}
