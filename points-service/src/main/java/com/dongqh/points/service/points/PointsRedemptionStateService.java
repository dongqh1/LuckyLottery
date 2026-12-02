package com.dongqh.points.service.points;

import com.dongqh.points.domain.po.points.PointsRedemptionOrder;
import com.dongqh.points.enums.points.PointsErrorCode;
import com.dongqh.points.enums.points.PointsRedemptionStatus;
import com.dongqh.points.domain.exception.PointsDomainException;
import com.dongqh.points.mapper.points.PointsRedemptionOrderMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.function.Function;

@Service
public class PointsRedemptionStateService {

    private final PointsRedemptionOrderMapper orders;
    public PointsRedemptionStateService(PointsRedemptionOrderMapper orders) {
        this.orders = orders;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public <T> T withLockedOrder(String redemptionNo, Function<PointsRedemptionOrder, T> action) {
        Objects.requireNonNull(action, "action must not be null");
        return action.apply(requireLocked(redemptionNo));
    }

    private PointsRedemptionOrder requireLocked(String redemptionNo) {
        PointsRedemptionOrder order = orders.lockByRedemptionNo(redemptionNo);
        if (order == null) {
            throw error(PointsErrorCode.REDEMPTION_NOT_FOUND);
        }
        return order;
    }

    private PointsDomainException error(PointsErrorCode code) {
        return new PointsDomainException(code);
    }
}
