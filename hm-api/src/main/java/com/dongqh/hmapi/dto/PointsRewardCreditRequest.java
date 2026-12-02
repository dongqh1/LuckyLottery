package com.dongqh.hmapi.dto;

public record PointsRewardCreditRequest(String businessNo, long targetUserId,
                                        long points, String reason) {
    public PointsRewardCreditRequest {
        if (businessNo == null || businessNo.isBlank() || businessNo.length() > 64
                || targetUserId <= 0 || points <= 0 || reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("points reward request is invalid");
        }
    }
}
