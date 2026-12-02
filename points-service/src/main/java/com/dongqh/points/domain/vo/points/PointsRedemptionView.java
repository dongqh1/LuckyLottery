package com.dongqh.points.domain.vo.points;

import com.dongqh.points.enums.points.PointsProductType;
import com.dongqh.points.enums.points.PointsRedemptionStatus;

import java.time.LocalDateTime;

public record PointsRedemptionView(
        Long id,
        String redemptionNo,
        Long userId,
        Long skuId,
        Integer quantity,
        Long unitPoints,
        Long totalPoints,
        String productCode,
        String productName,
        String skuCode,
        String skuName,
        PointsProductType productType,
        String imageUrl,
        PointsRedemptionStatus status,
        String reversalNo,
        String failureReason,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
