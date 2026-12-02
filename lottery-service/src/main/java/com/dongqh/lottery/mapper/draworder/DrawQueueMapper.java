package com.dongqh.lottery.mapper.draworder;

import com.dongqh.lottery.domain.po.draworder.DrawQueueRow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

public interface DrawQueueMapper {
    @Insert("""
            INSERT INTO lottery_draw_queue (order_id, request_id, payload, status)
            VALUES (#{orderId}, #{requestId}, CAST(#{payload} AS JSON), 'PENDING')
            ON DUPLICATE KEY UPDATE order_id = order_id
            """)
    int insertIfAbsent(@Param("orderId") long orderId, @Param("requestId") String requestId,
                       @Param("payload") String payload);

    @Select("""
            SELECT id, order_id AS orderId, request_id AS requestId, payload
            FROM lottery_draw_queue
            WHERE status = 'PENDING'
            ORDER BY id
            LIMIT #{limit}
            """)
    List<DrawQueueRow> selectPending(@Param("limit") int limit);

    @Update("""
            UPDATE lottery_draw_queue
            SET status = 'DISPATCHED', stream_id = #{streamId}, dispatched_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND status = 'PENDING'
            """)
    int markDispatched(@Param("id") long id, @Param("streamId") String streamId);
}
