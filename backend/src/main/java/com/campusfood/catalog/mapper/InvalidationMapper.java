package com.campusfood.catalog.mapper;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface InvalidationMapper {
    record Change(long merchantId, String changeToken, int attempts) {
    }

    @Insert("""
            INSERT INTO catalog_invalidation (merchant_id, change_token, attempts, next_attempt_at)
            VALUES (#{merchantId}, #{changeToken}, 0, UTC_TIMESTAMP(6))
            ON DUPLICATE KEY UPDATE change_token = #{changeToken}, attempts = 0, next_attempt_at = UTC_TIMESTAMP(6)
            """)
    void mark(long merchantId, String changeToken);

    @Select("""
            SELECT merchant_id, change_token, attempts FROM catalog_invalidation
            WHERE next_attempt_at <= UTC_TIMESTAMP(6)
            ORDER BY next_attempt_at, merchant_id LIMIT 30
            """)
    List<Change> pending();

    @Delete("DELETE FROM catalog_invalidation WHERE merchant_id = #{merchantId} AND change_token = #{changeToken}")
    void remove(long merchantId, String changeToken);

    @Update("""
            UPDATE catalog_invalidation
            SET attempts = attempts + 1, next_attempt_at = TIMESTAMPADD(SECOND, #{delay}, UTC_TIMESTAMP(6))
            WHERE merchant_id = #{merchantId} AND change_token = #{changeToken} AND attempts = #{attempts}
            """)
    void postpone(long merchantId, String changeToken, int attempts, int delay);
}
