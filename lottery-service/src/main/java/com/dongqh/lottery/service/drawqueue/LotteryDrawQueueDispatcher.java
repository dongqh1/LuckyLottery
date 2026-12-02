package com.dongqh.lottery.service.drawqueue;

import com.dongqh.lottery.domain.po.draworder.DrawQueueRow;
import com.dongqh.lottery.mapper.draworder.DrawQueueMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class LotteryDrawQueueDispatcher {
    private static final Logger log = LoggerFactory.getLogger(LotteryDrawQueueDispatcher.class);
    private static final int BATCH_SIZE = 100;

    private final DrawQueueMapper queueMapper;
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<String> dispatchScript;

    public LotteryDrawQueueDispatcher(DrawQueueMapper queueMapper, StringRedisTemplate redis) {
        this.queueMapper = queueMapper;
        this.redis = redis;
        this.dispatchScript = new DefaultRedisScript<>();
        this.dispatchScript.setLocation(new ClassPathResource("redis/dispatch_lottery_draw.lua"));
        this.dispatchScript.setResultType(String.class);
    }

    @Scheduled(fixedDelayString = "${luckyhub.lottery.draw-queue.dispatch-interval-ms:500}")
    public void dispatchPending() {
        for (DrawQueueRow row : queueMapper.selectPending(BATCH_SIZE)) {
            try {
                String streamId = redis.execute(dispatchScript,
                        List.of(LotteryDrawQueueRedisKeys.dispatchKey(row.getOrderId())),
                        Long.toString(row.getOrderId()), row.getPayload());
                if (streamId == null || streamId.isBlank()) {
                    throw new IllegalStateException("Redis did not return a lottery stream message id");
                }
                queueMapper.markDispatched(row.getId(), streamId);
            } catch (RuntimeException error) {
                log.warn("Could not dispatch lottery draw order {}, it will be retried", row.getOrderId(), error);
                break;
            }
        }
    }
}
