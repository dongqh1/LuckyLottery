package com.dongqh.lottery.service.drawtransaction;

import com.dongqh.lottery.algorithm.DrawCandidate;
import com.dongqh.lottery.algorithm.WeightedPrize;
import com.dongqh.lottery.algorithm.WeightedDrawEngine;
import com.dongqh.lottery.enums.draworder.DrawOrderStatus;
import com.dongqh.lottery.mapper.draworder.DrawOrderMapper;
import com.dongqh.lottery.domain.po.drawtransaction.DrawRecordRow;
import com.dongqh.lottery.domain.po.drawtransaction.UserBenefitRow;
import com.dongqh.lottery.domain.po.draworder.DrawOrderRow;
import com.dongqh.lottery.enums.drawtransaction.BenefitStatus;
import com.dongqh.lottery.enums.drawtransaction.DrawResultType;
import com.dongqh.lottery.mapper.drawtransaction.ActivityPrizeInventoryMapper;
import com.dongqh.lottery.mapper.drawtransaction.DrawRecordMapper;
import com.dongqh.lottery.mapper.drawtransaction.UserBenefitMapper;
import com.dongqh.lottery.domain.model.drawtransaction.DrawExecutionContext;
import com.dongqh.lottery.domain.model.drawtransaction.DrawExecutionResult;
import com.dongqh.lottery.domain.model.drawtransaction.DrawPrizeCandidate;
import com.dongqh.lottery.domain.model.drawtransaction.DrawResultItem;
import com.dongqh.lottery.exception.LotteryDomainException;
import com.dongqh.lottery.enums.LotteryErrorCode;
import com.dongqh.lottery.outbox.event.DrawConfirmedEvent;
import com.dongqh.lottery.outbox.event.DrawEventEnvelope;
import com.dongqh.lottery.outbox.event.DrawEventType;
import com.dongqh.lottery.outbox.event.PrizeRewardRequestedEvent;
import com.dongqh.lottery.outbox.service.OutboxService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

@Service
public class DrawTransactionService {
    private final WeightedDrawEngine drawEngine;
    private final ActivityPrizeInventoryMapper inventoryMapper;
    private final DrawOrderMapper orderMapper;
    private final DrawRecordMapper recordMapper;
    private final UserBenefitMapper benefitMapper;
    private final OutboxService outboxService;
    private final ObjectMapper objectMapper;

    public DrawTransactionService(WeightedDrawEngine drawEngine, ActivityPrizeInventoryMapper inventoryMapper,
                                  DrawOrderMapper orderMapper, DrawRecordMapper recordMapper,
                                  UserBenefitMapper benefitMapper, OutboxService outboxService,
                                  ObjectMapper objectMapper) {
        this.drawEngine = drawEngine;
        this.inventoryMapper = inventoryMapper;
        this.orderMapper = orderMapper;
        this.recordMapper = recordMapper;
        this.benefitMapper = benefitMapper;
        this.outboxService = outboxService;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public DrawExecutionResult execute(DrawExecutionContext context) {
        List<WeightedPrize> weights = context.prizes().stream()
                .map(DrawPrizeCandidate::toWeightedPrize)
                .toList();
        List<DrawPrizeCandidate> selected = new ArrayList<>(context.drawCount());
        for (int sequence = 1; sequence <= context.drawCount(); sequence++) {
            DrawCandidate candidate = drawEngine.select(weights, context.noWinWeight());
            selected.add(resolveSelectedPrize(candidate, context.prizes()));
        }
        return persistExecution(context, selected);
    }

    /**
     * Stream-consumer entry point. The selected outcomes have already passed the Redis Lua stock gate.
     * MySQL still applies the conditional decrement as the durable final guard.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public DrawExecutionResult execute(DrawExecutionContext context, List<DrawPrizeCandidate> reservedPrizes) {
        if (reservedPrizes == null || reservedPrizes.size() != context.drawCount()) {
            throw new LotteryDomainException(LotteryErrorCode.DRAW_TRANSACTION_FAILED);
        }
        DrawOrderRow order = orderMapper.selectByRequestIdForUpdate(context.requestId());
        if (order == null || !Long.valueOf(context.orderId()).equals(order.getId())) {
            throw new LotteryDomainException(LotteryErrorCode.DRAW_TRANSACTION_FAILED);
        }
        if (order.getStatus() != DrawOrderStatus.PROCESSING) {
            return new DrawExecutionResult(context.orderId(), context.requestId(), order.getStatus(),
                    order.getCompletedAt(), List.of());
        }
        return persistExecution(context, reservedPrizes);
    }

    private DrawExecutionResult persistExecution(DrawExecutionContext context,
                                                  List<DrawPrizeCandidate> selectedPrizes) {
        if (selectedPrizes.size() != context.drawCount()) {
            throw new LotteryDomainException(LotteryErrorCode.DRAW_TRANSACTION_FAILED);
        }
        List<DrawResultItem> results = new ArrayList<>(context.drawCount());
        for (int sequence = 1; sequence <= context.drawCount(); sequence++) {
            DrawPrizeCandidate wonPrize = resolveFinalWin(selectedPrizes.get(sequence - 1), context.prizes());
            results.add(persistResult(context, sequence, wonPrize));
        }

        if (orderMapper.markSuccessIfProcessing(context.orderId(), context.drawTime()) != 1) {
            throw new LotteryDomainException(LotteryErrorCode.DRAW_TRANSACTION_FAILED);
        }

        appendConfirmedEvent(context);
        results.stream()
                .filter(item -> item.resultType() == DrawResultType.WIN)
                .forEach(item -> appendFulfillmentEvent(context, item));

        return new DrawExecutionResult(context.orderId(), context.requestId(), DrawOrderStatus.SUCCESS,
                context.drawTime(), results);
    }

    private DrawPrizeCandidate resolveFinalWin(DrawPrizeCandidate selectedCandidate,
                                                List<DrawPrizeCandidate> candidates) {
        if (selectedCandidate == null) return null;
        DrawPrizeCandidate candidateSnapshot = candidates.stream()
                .filter(prize -> prize.activityPrizeId() == selectedCandidate.activityPrizeId()
                        && prize.prizeId() == selectedCandidate.prizeId())
                .findFirst()
                .orElseThrow(() -> new LotteryDomainException(LotteryErrorCode.DRAW_TRANSACTION_FAILED));
        return inventoryMapper.decrementIfAvailable(candidateSnapshot.activityPrizeId()) == 1
                ? candidateSnapshot : null;
    }

    private DrawPrizeCandidate resolveSelectedPrize(DrawCandidate candidate,
                                                     List<DrawPrizeCandidate> candidates) {
        if (candidate.type() == DrawCandidate.Type.NO_WIN) return null;
        return candidates.stream()
                .filter(prize -> prize.activityPrizeId() == candidate.activityPrizeId()
                        && prize.prizeId() == candidate.prizeId())
                .findFirst()
                .orElseThrow(() -> new LotteryDomainException(LotteryErrorCode.DRAW_TRANSACTION_FAILED));
    }

    private DrawResultItem persistResult(DrawExecutionContext context, int sequence, DrawPrizeCandidate prize) {
        DrawRecordRow record = new DrawRecordRow();
        record.setOrderId(context.orderId());
        record.setRequestId(context.requestId());
        record.setSequenceNo(sequence);
        record.setUserId(context.userId());
        record.setActivityId(context.activityId());
        record.setResultType(prize == null ? DrawResultType.NO_WIN : DrawResultType.WIN);
        record.setDrawTime(context.drawTime());
        if (prize != null) {
            record.setPrizeId(prize.prizeId());
        }
        recordMapper.insert(record);

        Long benefitId = prize == null ? null : persistPendingBenefit(context, record, prize);
        return new DrawResultItem(record.getId(), sequence, record.getResultType(), record.getPrizeId(),
                prize == null ? null : prize.prizeName(), prize == null ? null : prize.prizeType(),
                prize == null ? null : prize.prizeImageUrl(), benefitId);
    }

    private Long persistPendingBenefit(DrawExecutionContext context, DrawRecordRow record,
                                      DrawPrizeCandidate prize) {
        UserBenefitRow benefit = new UserBenefitRow();
        benefit.setDrawRecordId(record.getId());
        benefit.setUserId(context.userId());
        benefit.setPrizeId(prize.prizeId());
        benefit.setQuantity(1);
        benefit.setStatus(BenefitStatus.PENDING);
        benefit.setObtainedAt(context.drawTime());
        benefitMapper.insert(benefit);
        return benefit.getId();
    }

    private void appendConfirmedEvent(DrawExecutionContext context) {
        outboxService.append(DrawEventEnvelope.create(DrawEventType.DRAW_CONFIRMED,
                context.requestId(), context.userId(), context.activityId(), context.orderId(),
                context.drawTime(), new DrawConfirmedEvent(context.drawCount(), context.drawDate()), objectMapper));
    }

    private void appendFulfillmentEvent(DrawExecutionContext context, DrawResultItem item) {
        outboxService.append(DrawEventEnvelope.create(DrawEventType.PRIZE_FULFILLMENT_REQUESTED,
                context.requestId(), context.userId(), context.activityId(), context.orderId(), context.drawTime(),
                new PrizeRewardRequestedEvent(item.benefitId(), item.recordId(), item.prizeId()), objectMapper));
    }
}
