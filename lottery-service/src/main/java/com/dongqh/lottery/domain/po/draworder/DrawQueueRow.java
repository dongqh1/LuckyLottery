package com.dongqh.lottery.domain.po.draworder;

public class DrawQueueRow {
    private Long id;
    private Long orderId;
    private String requestId;
    private String payload;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getOrderId() { return orderId; }
    public void setOrderId(Long orderId) { this.orderId = orderId; }
    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }
    public String getPayload() { return payload; }
    public void setPayload(String payload) { this.payload = payload; }
}
