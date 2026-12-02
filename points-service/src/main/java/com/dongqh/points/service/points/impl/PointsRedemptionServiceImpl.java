package com.dongqh.points.service.points.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.dongqh.hmapi.dto.InternalServiceErrorDTO;
import com.dongqh.points.domain.dto.points.CreatePointsRedemptionCommand;
import com.dongqh.points.domain.dto.points.PointsMutationCommand;
import com.dongqh.points.domain.dto.points.PointsRedemptionQuery;
import com.dongqh.points.domain.dto.points.PointsReversalCommand;
import com.dongqh.points.domain.dto.points.ReversePointsRedemptionCommand;
import com.dongqh.points.domain.po.points.PointsRedemptionOrder;
import com.dongqh.points.enums.points.PointsBusinessType;
import com.dongqh.points.enums.points.PointsErrorCode;
import com.dongqh.points.enums.points.PointsProductType;
import com.dongqh.points.enums.points.PointsRedemptionStatus;
import com.dongqh.points.enums.points.PointsRedemptionStep;
import com.dongqh.points.domain.exception.PointsDomainException;
import com.dongqh.points.integration.PointsIntegrationService;
import com.dongqh.points.mapper.points.PointsRedemptionOrderMapper;
import com.dongqh.points.service.points.PointsAccountService;
import com.dongqh.points.service.points.PointsRedemptionService;
import com.dongqh.points.service.points.PointsRedemptionStateService;

import com.dongqh.points.domain.vo.points.PointsPageResponse;
import com.dongqh.points.domain.vo.points.PointsRedemptionView;
import feign.FeignException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

@Service
public class PointsRedemptionServiceImpl implements PointsRedemptionService {

    private final PointsIntegrationService integration;
    private final PointsAccountService accounts;
    private final PointsRedemptionStateService state;
    private final PointsRedemptionOrderMapper orders;

    public PointsRedemptionServiceImpl(
            PointsIntegrationService integration,
            PointsAccountService accounts,
            PointsRedemptionStateService state,
            PointsRedemptionOrderMapper orders
    ) {
        this.integration = integration;
        this.accounts = accounts;
        this.state = state;
        this.orders = orders;
    }

    @Override
    public PointsRedemptionView create(long userId, CreatePointsRedemptionCommand command) {
        if (userId <= 0 || command == null || command.redemptionNo() == null
                || command.redemptionNo().isBlank() || command.redemptionNo().trim().length() > 64
                || command.quantity() == null || command.quantity() <= 0 || command.skuId() == null) {
            throw error(PointsErrorCode.POINTS_AMOUNT_INVALID);
        }
        String redemptionNo = command.redemptionNo().trim();
        String fingerprint = fingerprint(userId, command);
        PointsRedemptionOrder order = find(redemptionNo);
        if (order == null) {
            if (!integration.isEnabledUser(userId)) {
                throw error(PointsErrorCode.POINTS_USER_UNAVAILABLE);
            }
            order = newOrder(userId, command, redemptionNo, fingerprint);
            if (orders.claim(order) != 1) {
                order = require(redemptionNo);
            }
        }
        validateIdentity(order, userId, fingerprint);
        if (order.getStatus() == PointsRedemptionStatus.COMPENSATED) {
            throw originalError(order);
        }
        if (order.getStatus() == PointsRedemptionStatus.COMPLETED) {
            return view(order);
        }

        try {
            return process(redemptionNo);
        } catch (StepExecutionFailure failure) {
            RuntimeException cause = failure.failure();
            PointsErrorCode mapped = cause instanceof PointsDomainException domain
                    ? domain.errorCode()
                    : cause instanceof FeignException remote ? mapRemoteError(remote) : null;
            if (mapped == null) {
                throw cause;
            }
            if (compensatable(mapped)) {
                PointsRedemptionView concurrentWinner = compensate(redemptionNo, failure.expectedStep(), mapped);
                if (concurrentWinner != null) {
                    return concurrentWinner;
                }
            }
            throw error(mapped);
        }
    }

    @Override
    public PointsRedemptionView get(long userId, String rawRedemptionNo) {
        PointsRedemptionOrder order = require(rawRedemptionNo == null ? "" : rawRedemptionNo.trim());
        if (!Objects.equals(order.getUserId(), userId)
                || order.getStatus() == PointsRedemptionStatus.COMPENSATED) {
            throw error(PointsErrorCode.REDEMPTION_NOT_FOUND);
        }
        return view(order);
    }

    @Override
    public PointsPageResponse<PointsRedemptionView> page(long userId, PointsRedemptionQuery query) {
        if (query.getStatus() == PointsRedemptionStatus.COMPENSATED) {
            return new PointsPageResponse<>(List.of(), 0, query.getPage(), query.getSize(), 0);
        }
        LambdaQueryWrapper<PointsRedemptionOrder> wrapper = new LambdaQueryWrapper<PointsRedemptionOrder>()
                .eq(PointsRedemptionOrder::getUserId, userId)
                .ne(PointsRedemptionOrder::getStatus, PointsRedemptionStatus.COMPENSATED)
                .eq(query.getStatus() != null, PointsRedemptionOrder::getStatus, query.getStatus())
                .orderByDesc(PointsRedemptionOrder::getCreatedAt)
                .orderByDesc(PointsRedemptionOrder::getId);
        Page<PointsRedemptionOrder> result = orders.selectPage(
                new Page<>(query.getPage(), query.getSize()), wrapper);
        List<PointsRedemptionView> records = result.getRecords().stream()
                .map(this::view).toList();
        return new PointsPageResponse<>(records, result.getTotal(), result.getCurrent(),
                result.getSize(), result.getPages());
    }

    @Override
    public PointsRedemptionView reverse(String rawRedemptionNo, ReversePointsRedemptionCommand command) {
        if (rawRedemptionNo == null || rawRedemptionNo.isBlank() || command == null
                || command.reversalNo() == null || command.reversalNo().isBlank()
                || command.reason() == null || command.reason().isBlank()) {
            throw error(PointsErrorCode.POINTS_AMOUNT_INVALID);
        }
        String redemptionNo = rawRedemptionNo.trim();
        String reversalNo = command.reversalNo().trim();
        String reason = command.reason().trim();
        PointsRedemptionOrder order = state.withLockedOrder(redemptionNo, current -> {
            if (current.getStatus() == PointsRedemptionStatus.REVERSED) {
                if (!Objects.equals(current.getReversalNo(), reversalNo)) {
                    throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
                }
                return current;
            }
            if (current.getStatus() != PointsRedemptionStatus.COMPLETED
                    || current.getSkuId() == null || current.getProductType() != PointsProductType.VIRTUAL
                    || (current.getReversalNo() != null && !Objects.equals(current.getReversalNo(), reversalNo))) {
                throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
            }
            if (orders.claimReversalNo(redemptionNo, reversalNo) != 1) {
                throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
            }
            return current;
        });
        if (order.getStatus() == PointsRedemptionStatus.REVERSED) {
            return view(order);
        }

        try {
            accounts.reverseDebit(new PointsReversalCommand(order.getUserId(), PointsBusinessType.REDEMPTION,
                    redemptionNo, reversalNo, bounded(reason)));
        } catch (PointsDomainException exception) {
            if (exception.errorCode() == PointsErrorCode.POINTS_REVERSAL_CONFLICT) {
                throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
            }
            throw exception;
        }
        integration.reverseConfirmed(redemptionNo);
        if (orders.reverseCompleted(redemptionNo, reversalNo, bounded(reason)) != 1) {
            PointsRedemptionOrder winner = require(redemptionNo);
            if (winner.getStatus() != PointsRedemptionStatus.REVERSED
                    || !Objects.equals(winner.getReversalNo(), reversalNo)) {
                throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
            }
        }
        return view(require(redemptionNo));
    }

    private PointsRedemptionView process(String redemptionNo) {
        while (true) {
            PointsRedemptionOrder order = require(redemptionNo);
            if (order.getStatus() == PointsRedemptionStatus.COMPLETED) {
                return view(order);
            }
            if (order.getStatus() == PointsRedemptionStatus.COMPENSATED) {
                throw originalError(order);
            }
            PointsRedemptionStep step = order.getProcessStep();
            switch (step) {
                case CLAIMED -> {
                    withStepLock(redemptionNo, current -> {
                        if (!processingAt(current, PointsRedemptionStep.CLAIMED)) return null;
                        if (current.getSkuId() == null) {
                            throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
                        }
                        integration.reserve(current.getSkuId(), current.getQuantity(), current.getRedemptionNo());
                        advanceLocked(current, PointsRedemptionStep.SKU_RESERVED);
                        return null;
                    });
                }
                case OFFER_RESERVED -> throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
                case SKU_RESERVED -> {
                    withStepLock(redemptionNo, current -> {
                        if (!processingAt(current, PointsRedemptionStep.SKU_RESERVED)) {
                            return null;
                        }
                        accounts.debit(new PointsMutationCommand(current.getUserId(), PointsBusinessType.REDEMPTION,
                                redemptionNo, current.getTotalPoints(), "积分兑换虚拟权益"));
                        advanceLocked(current, PointsRedemptionStep.POINTS_DEBITED);
                        return null;
                    });
                }
                case POINTS_DEBITED -> {
                    withStepLock(redemptionNo, current -> {
                        if (!processingAt(current, PointsRedemptionStep.POINTS_DEBITED)) return null;
                        if (current.getSkuId() == null) {
                            throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
                        }
                        integration.confirm(redemptionNo);
                        advanceLocked(current, PointsRedemptionStep.SKU_CONFIRMED);
                        return null;
                    });
                }
                case SKU_CONFIRMED -> {
                    complete(redemptionNo);
                }
                case FULFILLMENT_ACCEPTED -> throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
                case COMPENSATING_POINTS, COMPENSATING_SKU, COMPENSATING_OFFER -> {
                    resumeCompensation(redemptionNo);
                }
                case COMPENSATED -> throw originalError(order);
                case COMPLETED -> {
                    return view(order);
                }
            }
        }
    }

    private PointsRedemptionView compensate(
            String redemptionNo,
            PointsRedemptionStep expectedStep,
            PointsErrorCode failure
    ) {
        boolean resume = state.withLockedOrder(redemptionNo, order -> {
            if (order.getStatus() == PointsRedemptionStatus.COMPLETED
                    || order.getStatus() == PointsRedemptionStatus.REVERSED
                    || order.getStatus() == PointsRedemptionStatus.COMPENSATED) {
                return false;
            }
            if (order.getStatus() != PointsRedemptionStatus.PROCESSING) {
                throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
            }
            PointsRedemptionStep current = order.getProcessStep();
            if (current == PointsRedemptionStep.COMPENSATING_POINTS
                    || current == PointsRedemptionStep.COMPENSATING_SKU) {
                return true;
            }
            if (current != expectedStep) {
                return false;
            }
            if (current == PointsRedemptionStep.FULFILLMENT_ACCEPTED
                    || current == PointsRedemptionStep.COMPLETED) {
                throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
            }
            if (current == PointsRedemptionStep.CLAIMED) {
                if (orders.compensate(redemptionNo, current.name(), failure.name(),
                        bounded(failure.message())) != 1) {
                    throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
                }
                return false;
            }
            PointsRedemptionStep compensation = current == PointsRedemptionStep.POINTS_DEBITED
                    || current == PointsRedemptionStep.SKU_CONFIRMED
                    ? PointsRedemptionStep.COMPENSATING_POINTS : PointsRedemptionStep.COMPENSATING_SKU;
            if (orders.setCompensation(redemptionNo, current.name(), compensation.name(), failure.name(),
                    bounded(failure.message())) != 1) {
                throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
            }
            return true;
        });
        PointsRedemptionOrder current = require(redemptionNo);
        if (current.getStatus() == PointsRedemptionStatus.COMPLETED
                || current.getStatus() == PointsRedemptionStatus.REVERSED) {
            return view(current);
        }
        if (resume) {
            resumeCompensation(redemptionNo);
        }
        return null;
    }

    private void resumeCompensation(String redemptionNo) {
        while (true) {
            PointsRedemptionOrder order = require(redemptionNo);
            if (order.getStatus() == PointsRedemptionStatus.COMPENSATED) {
                return;
            }
            switch (order.getProcessStep()) {
                case COMPENSATING_POINTS -> {
                    state.withLockedOrder(redemptionNo, current -> {
                        if (!processingAt(current, PointsRedemptionStep.COMPENSATING_POINTS)) return null;
                        accounts.reverseDebit(new PointsReversalCommand(current.getUserId(),
                                PointsBusinessType.REDEMPTION, redemptionNo, redemptionNo + ":COMPENSATE",
                                current.getFailureReason()));
                        advanceLocked(current, PointsRedemptionStep.COMPENSATING_SKU);
                        return null;
                    });
                }
                case COMPENSATING_SKU -> {
                    state.withLockedOrder(redemptionNo, current -> {
                        if (!processingAt(current, PointsRedemptionStep.COMPENSATING_SKU)) return null;
                        integration.compensate(redemptionNo);
                        if (orders.compensate(redemptionNo, PointsRedemptionStep.COMPENSATING_SKU.name(),
                                current.getOriginalErrorCode(), current.getFailureReason()) != 1) {
                            throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
                        }
                        return null;
                    });
                }
                case COMPENSATED -> {
                    return;
                }
                default -> throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
            }
        }
    }

    private void complete(String redemptionNo) {
        state.withLockedOrder(redemptionNo, order -> {
            completeLocked(order);
            return null;
        });
    }

    private void completeLocked(PointsRedemptionOrder order) {
        if (order.getStatus() == PointsRedemptionStatus.COMPLETED
                || order.getStatus() == PointsRedemptionStatus.REVERSED) {
            return;
        }
        PointsRedemptionStep expectedStep = PointsRedemptionStep.SKU_CONFIRMED;
        if (!processingAt(order, expectedStep)
                || orders.complete(order.getRedemptionNo(), expectedStep.name()) != 1) {
            throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
        }
    }

    private boolean processingAt(PointsRedemptionOrder order, PointsRedemptionStep step) {
        return order.getStatus() == PointsRedemptionStatus.PROCESSING && order.getProcessStep() == step;
    }

    private void advanceLocked(PointsRedemptionOrder order, PointsRedemptionStep target) {
        if (!processingAt(order, order.getProcessStep())
                || orders.advanceStep(order.getRedemptionNo(), order.getProcessStep().name(), target.name()) != 1) {
            throw error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
        }
    }

    private <T> T withStepLock(String redemptionNo, Function<PointsRedemptionOrder, T> action) {
        AtomicReference<PointsRedemptionStep> expectedStep = new AtomicReference<>();
        try {
            return state.withLockedOrder(redemptionNo, order -> {
                expectedStep.set(order.getProcessStep());
                return action.apply(order);
            });
        } catch (RuntimeException failure) {
            PointsRedemptionStep step = expectedStep.get();
            if (step == null) {
                throw failure;
            }
            throw new StepExecutionFailure(step, failure);
        }
    }

    private PointsRedemptionOrder newOrder(
            long userId,
            CreatePointsRedemptionCommand command,
            String redemptionNo,
            String fingerprint
    ) {
        PointsRedemptionOrder order = new PointsRedemptionOrder();
        order.setRedemptionNo(redemptionNo);
        order.setUserId(userId);
        order.setQuantity(command.quantity());
        order.setRequestFingerprint(fingerprint);
        order.setStatus(PointsRedemptionStatus.PROCESSING);
        order.setProcessStep(PointsRedemptionStep.CLAIMED);

        PointsIntegrationService.RedeemableSkuSnapshot sku = integration.getRedeemableSku(command.skuId())
                .orElseThrow(() -> error(PointsErrorCode.REDEMPTION_SKU_UNAVAILABLE));
        order.setSkuId(sku.skuId());
        order.setUnitPoints(sku.pointsPrice());
        order.setProductCode(sku.productCode());
        order.setProductName(sku.productName());
        order.setSkuCode(sku.skuCode());
        order.setSkuName(sku.skuName());
        try {
            order.setProductType(PointsProductType.valueOf(sku.productType()));
        } catch (RuntimeException exception) {
            throw error(PointsErrorCode.REDEMPTION_SKU_UNAVAILABLE);
        }
        if (order.getProductType() != PointsProductType.VIRTUAL) {
            throw error(PointsErrorCode.REDEMPTION_SKU_UNAVAILABLE);
        }
        order.setImageUrl(sku.imageUrl());
        try {
            order.setTotalPoints(Math.multiplyExact(order.getUnitPoints(), command.quantity().longValue()));
        } catch (ArithmeticException exception) {
            throw error(PointsErrorCode.POINTS_AMOUNT_INVALID);
        }
        return order;
    }

    private void validateIdentity(PointsRedemptionOrder order, long userId, String fingerprint) {
        if (!Objects.equals(order.getUserId(), userId)
                || !Objects.equals(order.getRequestFingerprint(), fingerprint)) {
            throw error(PointsErrorCode.POINTS_IDEMPOTENCY_CONFLICT);
        }
    }

    private String fingerprint(long userId, CreatePointsRedemptionCommand command) {
        String value = userId + "|" + command.skuId() + "|" + command.quantity();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256不可用", exception);
        }
    }

    private PointsRedemptionView view(PointsRedemptionOrder order) {
        return new PointsRedemptionView(order.getId(), order.getRedemptionNo(), order.getUserId(), order.getSkuId(),
                order.getQuantity(), order.getUnitPoints(), order.getTotalPoints(), order.getProductCode(), order.getProductName(),
                order.getSkuCode(), order.getSkuName(), order.getProductType(), order.getImageUrl(),
                order.getStatus(), order.getReversalNo(), order.getFailureReason(),
                order.getCreatedAt(), order.getUpdatedAt());
    }

    private PointsRedemptionOrder find(String redemptionNo) {
        return orders.selectOne(new LambdaQueryWrapper<PointsRedemptionOrder>()
                .eq(PointsRedemptionOrder::getRedemptionNo, redemptionNo));
    }

    private PointsRedemptionOrder require(String redemptionNo) {
        PointsRedemptionOrder order = find(redemptionNo);
        if (order == null) {
            throw error(PointsErrorCode.REDEMPTION_NOT_FOUND);
        }
        return order;
    }

    private PointsErrorCode mapRemoteError(FeignException exception) {
        if (exception.status() < 100 || exception.status() >= 500) {
            return null;
        }
        String code = null;
        try {
            code = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(exception.contentUTF8(), InternalServiceErrorDTO.class).code();
        } catch (Exception ignored) {
            // Status fallback below keeps unknown internal responses fail-closed.
        }
        if ("INVENTORY_INSUFFICIENT".equals(code) || "INVENTORY_NOT_FOUND".equals(code)) {
            return PointsErrorCode.REDEMPTION_SKU_UNAVAILABLE;
        }
        if (code != null) {
            return PointsErrorCode.REDEMPTION_STATE_CONFLICT;
        }
        return PointsErrorCode.REDEMPTION_STATE_CONFLICT;
    }

    private boolean compensatable(PointsErrorCode errorCode) {
        return errorCode != PointsErrorCode.REDEMPTION_STATE_CONFLICT
                && errorCode != PointsErrorCode.POINTS_IDEMPOTENCY_CONFLICT;
    }

    private PointsDomainException originalError(PointsRedemptionOrder order) {
        try {
            return error(PointsErrorCode.valueOf(order.getOriginalErrorCode()));
        } catch (RuntimeException ignored) {
            return error(PointsErrorCode.REDEMPTION_STATE_CONFLICT);
        }
    }

    private String bounded(String value) {
        if (value == null) {
            return "兑换补偿";
        }
        return value.length() <= 500 ? value : value.substring(0, 500);
    }

    private PointsDomainException error(PointsErrorCode code) {
        return new PointsDomainException(code);
    }

    private static final class StepExecutionFailure extends RuntimeException {
        private final PointsRedemptionStep expectedStep;
        private final RuntimeException failure;

        private StepExecutionFailure(PointsRedemptionStep expectedStep, RuntimeException failure) {
            super(failure);
            this.expectedStep = expectedStep;
            this.failure = failure;
        }

        private PointsRedemptionStep expectedStep() {
            return expectedStep;
        }

        private RuntimeException failure() {
            return failure;
        }
    }
}
