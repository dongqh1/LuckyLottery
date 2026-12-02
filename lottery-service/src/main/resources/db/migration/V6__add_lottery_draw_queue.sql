CREATE TABLE lottery_draw_queue (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_id BIGINT NOT NULL,
    request_id VARCHAR(64) NOT NULL,
    payload JSON NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    stream_id VARCHAR(64) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    dispatched_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_lottery_draw_queue_order (order_id),
    UNIQUE KEY uk_lottery_draw_queue_request (request_id),
    KEY idx_lottery_draw_queue_status_id (status, id)
);
