package com.campusfood.points.mapper;

import com.campusfood.points.model.Points;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface PointsMapper {
    @Insert("""
            INSERT INTO points_ledger (user_id, order_id, delta, reason, created_at)
            VALUES (#{userId}, #{orderId}, #{delta}, #{reason}, #{at})
            ON DUPLICATE KEY UPDATE id = points_ledger.id
            """)
    void append(long userId, long orderId, long delta, Points.Reason reason, LocalDateTime at);

    @Select("SELECT COALESCE(SUM(delta), 0) FROM points_ledger WHERE user_id = #{userId}")
    long balance(long userId);

    @Select("""
            SELECT id, order_id, delta, reason, created_at FROM points_ledger
            WHERE user_id = #{userId} ORDER BY created_at DESC, id DESC LIMIT 20
            """)
    List<Points.Entry> recent(long userId);
}
