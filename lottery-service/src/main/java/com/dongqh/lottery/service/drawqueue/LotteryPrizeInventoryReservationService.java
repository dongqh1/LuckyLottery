package com.dongqh.lottery.service.drawqueue;

import com.dongqh.lottery.domain.model.drawtransaction.DrawExecutionContext;
import com.dongqh.lottery.domain.model.drawtransaction.DrawPrizeCandidate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

@Service
public class LotteryPrizeInventoryReservationService {
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<String> reserveScript;

    public LotteryPrizeInventoryReservationService(StringRedisTemplate redis) {
        this.redis = redis;
        this.reserveScript = new DefaultRedisScript<>();
        this.reserveScript.setLocation(new ClassPathResource("redis/reserve_lottery_prizes.lua"));
        this.reserveScript.setResultType(String.class);
    }

    public List<DrawPrizeCandidate> reserve(DrawExecutionContext context,
                                             List<DrawPrizeCandidate> selectedPrizes) {
        if (selectedPrizes.size() != context.drawCount()) {
            throw new IllegalArgumentException("selected prize count must match draw count");
        }
        List<String> keys = List.of(LotteryDrawQueueRedisKeys.inventoryHashKey(context.activityId()));
        List<String> args = new ArrayList<>(context.drawCount() * 2 + 2);
        args.add(context.requestId());
        args.add(Integer.toString(context.drawCount()));
        for (DrawPrizeCandidate selected : selectedPrizes) {
            if (selected == null) {
                args.add("0");
                args.add("0");
            } else {
                args.add(Long.toString(selected.activityPrizeId()));
                args.add(Integer.toString(selected.remainingStock()));
            }
        }

        String reservedIds = redis.execute(reserveScript, keys, args.toArray());
        if (reservedIds == null) {
            throw new IllegalStateException("Redis did not return lottery inventory reservations");
        }
        String[] values = reservedIds.split(",", -1);
        if (values.length != context.drawCount()) {
            throw new IllegalStateException("Redis returned an invalid lottery reservation result");
        }

        List<DrawPrizeCandidate> reserved = new ArrayList<>(context.drawCount());
        for (String value : values) {
            long activityPrizeId;
            try {
                activityPrizeId = Long.parseLong(value);
            } catch (NumberFormatException exception) {
                throw new IllegalStateException("Redis returned an invalid reserved prize id", exception);
            }
            if (activityPrizeId == 0) {
                reserved.add(null);
                continue;
            }
            DrawPrizeCandidate prize = context.prizes().stream()
                    .filter(candidate -> candidate.activityPrizeId() == activityPrizeId)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Reserved prize is absent from draw snapshot"));
            reserved.add(prize);
        }
        return reserved;
    }

    public void markSoldOut(long activityId, long activityPrizeId) {
        redis.opsForHash().put(LotteryDrawQueueRedisKeys.inventoryHashKey(activityId),
                LotteryDrawQueueRedisKeys.inventoryField(activityPrizeId), "0");
    }

    public void clearReservation(long activityId, String requestId) {
        redis.opsForHash().delete(LotteryDrawQueueRedisKeys.inventoryHashKey(activityId),
                LotteryDrawQueueRedisKeys.reservationField(requestId));
    }
}
