package com.dongqh.lottery.service.draworder;

import com.dongqh.lottery.config.LotteryProperties;
import com.dongqh.lottery.exception.LotteryDomainException;
import com.dongqh.lottery.enums.drawchance.DrawChanceReservationStatus;
import com.dongqh.lottery.domain.model.drawchance.DrawChanceReservationCommand;
import com.dongqh.lottery.domain.model.drawchance.DrawChanceReservationResult;
import com.dongqh.lottery.service.drawchance.DrawChanceReservationService;
import com.dongqh.lottery.service.draweligibility.DrawEligibilityService;
import com.dongqh.lottery.domain.model.draweligibility.DrawEligibility;
import com.dongqh.lottery.domain.dto.draworder.DrawCommand;
import com.dongqh.lottery.domain.po.draworder.DrawOrderRow;
import com.dongqh.lottery.enums.draworder.DrawOrderStatus;
import com.dongqh.lottery.mapper.draworder.DrawOrderMapper;
import com.dongqh.lottery.domain.model.draworder.NewDrawOrder;
import com.dongqh.lottery.domain.vo.draworder.DrawOrderView;
import com.dongqh.lottery.domain.vo.draworder.DrawResultView;
import com.dongqh.lottery.domain.po.drawtransaction.DrawRecordRow;
import com.dongqh.lottery.enums.drawtransaction.DrawResultType;
import com.dongqh.lottery.mapper.drawtransaction.DrawRecordMapper;
import com.dongqh.lottery.domain.model.drawtransaction.DrawResultItem;
import com.dongqh.lottery.enums.LotteryErrorCode;
import com.dongqh.lottery.lock.DrawLockService;
import com.hmall.common.utils.UserContext;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@Service
public class LotteryDrawService {
    private final DrawOrderMapper orders;
    private final DrawRecordMapper records;
    private final DrawEligibilityService eligibility;
    private final DrawLockService locks;
    private final DrawOrderLifecycleService lifecycle;
    private final DrawChanceReservationService drawChances;

    public LotteryDrawService(DrawOrderMapper orders, DrawRecordMapper records,
                              DrawEligibilityService eligibility, DrawLockService locks,
                              DrawOrderLifecycleService lifecycle,
                              DrawChanceReservationService drawChances) {
        this.orders = orders;
        this.records = records;
        this.eligibility = eligibility;
        this.locks = locks;
        this.lifecycle = lifecycle;
        this.drawChances = drawChances;
    }

    /**
     * 校验并持久化抽奖命令，实际抽奖由 Redis Stream 消费组异步执行。
     * 相同 requestId 重试时返回已有订单状态，不重复扣减抽奖次数。
     */
    public DrawOrderView draw(DrawCommand command) {
        validate(command);
        Long contextUserId = UserContext.getUser();
        if (contextUserId == null || contextUserId <= 0) {
            throw new LotteryDomainException(LotteryErrorCode.DRAW_ACCESS_DENIED);
        }
        long userId = contextUserId;
        DrawOrderRow existing = orders.selectByRequestId(command.requestId());
        if (existing != null) return resolveExisting(existing, command, userId);

        DrawEligibility drawEligibility = eligibility.load(command.activityId());
        LocalDate drawDate = drawEligibility.evaluatedAt().toLocalDate();
        try {
            LockedDraw locked = locks.execute(command.activityId(), userId, () -> {
                DrawOrderRow second = orders.selectByRequestId(command.requestId());
                if (second != null) return new LockedDraw(resolveExisting(second, command, userId), null);

                DrawChanceReservationCommand chanceCommand = new DrawChanceReservationCommand(
                        command.requestId(), command.activityId(), userId, command.drawCount(), drawDate);

                DrawChanceReservationResult bonus = drawChances.reserve(chanceCommand);
                requireActiveChance(bonus);

                DrawOrderRow processing;
                try {
                    processing = lifecycle.createProcessing(new NewDrawOrder(command.requestId(), userId,
                            command.activityId(), command.drawCount(), drawDate), drawEligibility);
                } catch (RuntimeException error) {
                    drawChances.release(command.requestId());
                    throw error;
                }
                return new LockedDraw(null, processing);
            });

            if (locked.existingView() != null) return locked.existingView();
            return toStoredView(locked.order());
        } catch (LotteryDomainException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new LotteryDomainException(LotteryErrorCode.DRAW_TRANSACTION_FAILED);
        }
    }

    public DrawOrderView getByRequestId(String requestId) {
        validateRequestId(requestId);
        Long userId = UserContext.getUser();
        if (userId == null || userId <= 0) throw new LotteryDomainException(LotteryErrorCode.DRAW_ACCESS_DENIED);
        DrawOrderRow order = orders.selectByRequestId(requestId);
        if (order == null) throw new LotteryDomainException(LotteryErrorCode.DRAW_ORDER_FAILED);
        if (!userId.equals(order.getUserId())) throw new LotteryDomainException(LotteryErrorCode.DRAW_ACCESS_DENIED);
        return toStoredView(order);
    }

    private DrawOrderView resolveExisting(DrawOrderRow order, DrawCommand command, long userId) {
        if (!Long.valueOf(userId).equals(order.getUserId())) {
            throw new LotteryDomainException(LotteryErrorCode.IDEMPOTENCY_CONFLICT);
        }
        if (!command.activityId().equals(order.getActivityId())
                || !command.drawCount().equals(order.getDrawCount())) {
            throw new LotteryDomainException(LotteryErrorCode.IDEMPOTENCY_CONFLICT);
        }
        if (order.getStatus() == DrawOrderStatus.PROCESSING) return toStoredView(order);
        if (order.getStatus() == DrawOrderStatus.FAILED) {
            throw new LotteryDomainException(LotteryErrorCode.DRAW_ORDER_FAILED);
        }
        return toStoredView(order);
    }

    private DrawOrderView toStoredView(DrawOrderRow order) {
        List<DrawResultView> resultViews = order.getStatus() == DrawOrderStatus.SUCCESS
                ? records.selectByOrderId(order.getId()).stream().map(this::toView).toList() : List.of();
        return new DrawOrderView(order.getId(), order.getRequestId(), order.getActivityId(), order.getDrawCount(),
                order.getDrawDate(), order.getStatus(), order.getFailReason(), order.getCompletedAt(), resultViews);
    }

    private DrawResultView toView(DrawResultItem item) {
        return new DrawResultView(item.recordId(), item.sequenceNo(), item.resultType(), item.prizeId(),
                item.prizeName(), item.prizeType(), item.prizeImageUrl(), item.benefitId());
    }

    private DrawResultView toView(DrawRecordRow row) {
        return new DrawResultView(row.getId(), row.getSequenceNo(), row.getResultType(), row.getPrizeId(),
                row.getPrizeName(), row.getPrizeType(), row.getPrizeImageUrl(), row.getBenefitId());
    }

    private void requireActiveChance(DrawChanceReservationResult reservation) {
        if (reservation == null || reservation.status() != DrawChanceReservationStatus.RESERVED) {
            throw new LotteryDomainException(LotteryErrorCode.DRAW_ORDER_FAILED);
        }
    }

    private void validate(DrawCommand command) {
        if (command == null || command.activityId() == null || command.activityId() <= 0
                || command.drawCount() == null || (command.drawCount() != 1 && command.drawCount() != 10)) {
            throw new LotteryDomainException(LotteryErrorCode.DRAW_PARAMETER_INVALID);
        }
        validateRequestId(command.requestId());
    }

    private void validateRequestId(String requestId) {
        if (requestId == null || requestId.isBlank() || requestId.length() > 64) {
            throw new LotteryDomainException(LotteryErrorCode.DRAW_PARAMETER_INVALID);
        }
        try {
            if (!UUID.fromString(requestId).toString().equalsIgnoreCase(requestId)) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException error) {
            throw new LotteryDomainException(LotteryErrorCode.DRAW_PARAMETER_INVALID);
        }
    }

    private record LockedDraw(DrawOrderView existingView, DrawOrderRow order) {
    }
}
