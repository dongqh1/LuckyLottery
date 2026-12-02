package com.dongqh.lottery.service.drawqueue;

import com.dongqh.lottery.algorithm.DrawCandidate;
import com.dongqh.lottery.algorithm.WeightedDrawEngine;
import com.dongqh.lottery.domain.model.drawtransaction.DrawExecutionContext;
import com.dongqh.lottery.domain.model.drawtransaction.DrawExecutionResult;
import com.dongqh.lottery.domain.model.drawtransaction.DrawPrizeCandidate;
import com.dongqh.lottery.domain.po.draworder.DrawOrderRow;
import com.dongqh.lottery.enums.draworder.DrawOrderStatus;
import com.dongqh.lottery.enums.drawtransaction.DrawResultType;
import com.dongqh.lottery.mapper.draworder.DrawOrderMapper;
import com.dongqh.lottery.service.drawtransaction.DrawTransactionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class LotteryDrawStreamConsumer {
    private static final Logger log = LoggerFactory.getLogger(LotteryDrawStreamConsumer.class);
    private static final int BATCH_SIZE = 100;
    private static final Duration CLAIM_IDLE_TIME = Duration.ofMinutes(1);

    private final StringRedisTemplate redis;
    private final DrawOrderMapper orders;
    private final WeightedDrawEngine drawEngine;
    private final LotteryPrizeInventoryReservationService inventory;
    private final DrawTransactionService transactions;
    private final ObjectMapper json;
    private final Consumer consumer;
    private final DefaultRedisScript<String> createGroupScript;
    private volatile boolean consumerGroupReady;

    public LotteryDrawStreamConsumer(StringRedisTemplate redis, DrawOrderMapper orders,
                                     WeightedDrawEngine drawEngine,
                                     LotteryPrizeInventoryReservationService inventory,
                                     DrawTransactionService transactions, ObjectMapper json) {
        this.redis = redis;
        this.orders = orders;
        this.drawEngine = drawEngine;
        this.inventory = inventory;
        this.transactions = transactions;
        this.json = json;
        this.consumer = Consumer.from(LotteryDrawQueueRedisKeys.GROUP, UUID.randomUUID().toString());
        this.createGroupScript = new DefaultRedisScript<>();
        this.createGroupScript.setLocation(new ClassPathResource("redis/create_lottery_draw_group.lua"));
        this.createGroupScript.setResultType(String.class);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void createConsumerGroup() {
        try {
            ensureConsumerGroup();
        } catch (RuntimeException error) {
            log.warn("Could not create the lottery draw consumer group yet; it will retry", error);
        }
    }

    @Scheduled(fixedDelayString = "${luckyhub.lottery.draw-queue.consumer-interval-ms:200}")
    public void consume() {
        try {
            if (!consumerGroupReady) ensureConsumerGroup();
            consumeStalePending();
            consumeNewMessages();
        } catch (RuntimeException error) {
            log.warn("Could not poll the lottery draw stream; polling will retry", error);
        }
    }

    private void ensureConsumerGroup() {
        redis.execute(createGroupScript, List.of(LotteryDrawQueueRedisKeys.STREAM),
                LotteryDrawQueueRedisKeys.GROUP);
        consumerGroupReady = true;
    }

    private void consumeStalePending() {
        PendingMessages pending = redis.opsForStream().pending(LotteryDrawQueueRedisKeys.STREAM,
                LotteryDrawQueueRedisKeys.GROUP, Range.unbounded(), BATCH_SIZE);
        if (pending == null) return;
        List<RecordId> staleIds = new ArrayList<>();
        for (PendingMessage message : pending) {
            if (message.getElapsedTimeSinceLastDelivery().compareTo(CLAIM_IDLE_TIME) >= 0) {
                staleIds.add(message.getId());
            }
        }
        if (staleIds.isEmpty()) return;
        List<MapRecord<String, Object, Object>> claimed = redis.opsForStream().claim(
                LotteryDrawQueueRedisKeys.STREAM, LotteryDrawQueueRedisKeys.GROUP,
                consumer.getName(), CLAIM_IDLE_TIME, staleIds.toArray(RecordId[]::new));
        process(claimed);
    }

    private void consumeNewMessages() {
        List<MapRecord<String, Object, Object>> messages = redis.opsForStream().read(consumer,
                StreamReadOptions.empty().count(BATCH_SIZE),
                StreamOffset.create(LotteryDrawQueueRedisKeys.STREAM, ReadOffset.lastConsumed()));
        process(messages);
    }

    private void process(List<MapRecord<String, Object, Object>> messages) {
        if (messages == null || messages.isEmpty()) return;
        for (MapRecord<String, Object, Object> message : messages) {
            try {
                DrawExecutionContext context = processMessage(message.getValue());
                Long acknowledged = redis.opsForStream().acknowledge(LotteryDrawQueueRedisKeys.STREAM,
                        LotteryDrawQueueRedisKeys.GROUP, message.getId());
                if (acknowledged != null && acknowledged > 0) {
                    inventory.clearReservation(context.activityId(), context.requestId());
                    redis.opsForStream().delete(LotteryDrawQueueRedisKeys.STREAM, message.getId());
                }
            } catch (RuntimeException error) {
                log.error("Lottery draw stream message {} failed; it remains pending for retry",
                        message.getId(), error);
            }
        }
    }

    private DrawExecutionContext processMessage(Map<?, ?> fields) {
        String payload = field(fields, "payload");
        String streamOrderId = field(fields, "orderId");
        if (!StringUtils.hasText(payload) || !StringUtils.hasText(streamOrderId)) {
            throw new IllegalArgumentException("Lottery draw stream message is incomplete");
        }
        DrawExecutionContext context = deserialize(payload);
        if (!Long.toString(context.orderId()).equals(streamOrderId)) {
            throw new IllegalArgumentException("Lottery draw stream order id does not match its payload");
        }
        DrawOrderRow order = orders.selectByRequestId(context.requestId());
        if (order == null || !order.getId().equals(context.orderId())) {
            throw new IllegalStateException("Lottery draw order for stream message is missing");
        }
        if (order.getStatus() != DrawOrderStatus.PROCESSING) {
            return context;
        }

        List<DrawPrizeCandidate> selected = selectPrizes(context);
        List<DrawPrizeCandidate> reserved = inventory.reserve(context, selected);
        DrawExecutionResult result = transactions.execute(context, reserved);
        for (int i = 0; i < result.items().size(); i++) {
            DrawPrizeCandidate prize = reserved.get(i);
            if (prize != null && result.items().get(i).resultType() == DrawResultType.NO_WIN) {
                inventory.markSoldOut(context.activityId(), prize.activityPrizeId());
            }
        }
        return context;
    }

    private String field(Map<?, ?> fields, String name) {
        Object value = fields.get(name);
        return value == null ? null : value.toString();
    }

    private List<DrawPrizeCandidate> selectPrizes(DrawExecutionContext context) {
        List<DrawPrizeCandidate> selected = new ArrayList<>(context.drawCount());
        List<com.dongqh.lottery.algorithm.WeightedPrize> weights = context.prizes().stream()
                .map(DrawPrizeCandidate::toWeightedPrize)
                .toList();
        for (int sequence = 0; sequence < context.drawCount(); sequence++) {
            DrawCandidate candidate = drawEngine.select(weights, context.noWinWeight());
            if (candidate.type() == DrawCandidate.Type.NO_WIN) {
                selected.add(null);
                continue;
            }
            DrawPrizeCandidate prize = context.prizes().stream()
                    .filter(item -> item.activityPrizeId() == candidate.activityPrizeId()
                            && item.prizeId() == candidate.prizeId())
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Draw result is absent from order snapshot"));
            selected.add(prize);
        }
        return selected;
    }

    private DrawExecutionContext deserialize(String payload) {
        try {
            return json.readValue(payload, DrawExecutionContext.class);
        } catch (JacksonException exception) {
            throw new IllegalArgumentException("Lottery draw stream payload is invalid", exception);
        }
    }
}
