package com.campusfood.messaging.mapper;

import com.campusfood.messaging.model.Events;
import com.campusfood.messaging.model.OutboxStatus;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface OutboxMapper {
    @Insert("""
            INSERT INTO message_outbox (id, business_id, merchant_id, event_type, payload)
            VALUES (#{id}, #{event.businessId}, #{event.merchantId}, #{event.type}, #{payload})
            """)
    void insert(@Param("id") String id, @Param("event") Events event, @Param("payload") String payload);

    @Select("""
            SELECT id, payload, attempts, target_group
            FROM message_outbox FORCE INDEX (idx_outbox_relay_due)
            WHERE relay_active = 1 AND next_attempt_at <= UTC_TIMESTAMP(6)
            ORDER BY next_attempt_at, id
            LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    List<Job> lockDue(int limit);

    @Update("""
            <script>
            UPDATE message_outbox FORCE INDEX (PRIMARY)
            SET status = 'SENDING', attempts = LEAST(attempts + 1, #{maxAttempts}),
                next_attempt_at = TIMESTAMPADD(SECOND, #{leaseSeconds}, UTC_TIMESTAMP(6)), lease_token = #{token}
            WHERE id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
              AND relay_active = 1 AND next_attempt_at &lt;= UTC_TIMESTAMP(6)
            </script>
            """)
    int lease(List<String> ids, String token, int leaseSeconds, int maxAttempts);

    @Update("""
            UPDATE message_outbox SET status = 'PENDING', attempts = #{previousAttempts}, lease_token = NULL,
                next_attempt_at = TIMESTAMPADD(SECOND, 1, UTC_TIMESTAMP(6)), last_error = '发送任务未启动，等待重新认领'
            WHERE id = #{id} AND status = 'SENDING' AND lease_token = #{token}
            """)
    int releaseUnsent(String id, String token, int previousAttempts);

    @Select("""
            SELECT COUNT(CASE WHEN status='PENDING' THEN 1 END) AS pending,
                   COUNT(CASE WHEN next_attempt_at <= UTC_TIMESTAMP(6) THEN 1 END) AS due,
                   COUNT(CASE WHEN status='SENDING' THEN 1 END) AS sending,
                   COALESCE(TIMESTAMPDIFF(SECOND, MIN(created_at), UTC_TIMESTAMP(6)), 0) AS oldest_seconds
            FROM message_outbox WHERE relay_active = 1
            """)
    Backlog backlog();

    record Backlog(long pending, long due, long sending, long oldestSeconds) {}

    @Update("""
            UPDATE message_outbox SET status = 'SENT', last_error = NULL, lease_token = NULL
            WHERE id = #{id} AND status = 'SENDING' AND lease_token = #{token}
            """)
    int sent(@Param("id") String id, @Param("token") String token);

    @Update("""
            UPDATE message_outbox SET status = #{status}, lease_token = NULL,
                next_attempt_at = TIMESTAMPADD(SECOND, #{delay}, UTC_TIMESTAMP(6)), last_error = #{error}
            WHERE id = #{id} AND status = 'SENDING' AND lease_token = #{token}
            """)
    int failed(@Param("id") String id, @Param("token") String token, @Param("status") OutboxStatus status,
               @Param("delay") long delay, @Param("error") String error);

    @Select("""
            <script>
            SELECT id, business_id, event_type, status, attempts, next_attempt_at, created_at, last_error,
                   target_group AS consumer_group
            FROM message_outbox
            WHERE merchant_id = #{merchantId}
            <if test="status != null">AND status = #{status}</if>
            ORDER BY created_at DESC, id DESC
            LIMIT #{limit}
            </script>
            """)
    List<Entry> list(@Param("merchantId") long merchantId, @Param("status") OutboxStatus status,
                     @Param("limit") int limit);

    @Update("""
            UPDATE message_outbox SET status = 'PENDING', attempts = 0, lease_token = NULL,
                next_attempt_at = UTC_TIMESTAMP(6)
            WHERE id = #{id} AND merchant_id = #{merchantId} AND status = 'DEAD' AND event_type <> 'COUPON_CLAIM'
            """)
    int retry(@Param("id") String id, @Param("merchantId") long merchantId);

    @Insert("""
            INSERT INTO message_dead_letter (id, event_id, business_id, merchant_id, event_type, payload,
                                             attempts, last_error, consumer_group)
            VALUES (#{generation}, #{event.id}, #{event.businessId}, #{event.merchantId}, #{event.type}, #{payload},
                #{attempts}, #{reason}, #{consumerGroup})
            ON DUPLICATE KEY UPDATE id = message_dead_letter.id
            """)
    void recordDead(@Param("generation") String generation, @Param("event") Events event,
                    @Param("payload") String payload, @Param("attempts") int attempts,
                    @Param("consumerGroup") String consumerGroup, @Param("reason") String reason);

    @Select("""
            SELECT id, business_id, event_type, 'DEAD' AS status, attempts, created_at AS next_attempt_at,
                created_at, last_error, consumer_group
            FROM message_dead_letter
            WHERE merchant_id = #{merchantId} AND replayed_at IS NULL
            ORDER BY created_at DESC, id DESC LIMIT #{limit}
            """)
    List<Entry> deadEntries(@Param("merchantId") long merchantId, @Param("limit") int limit);

    @Select("""
            SELECT id FROM message_dead_letter
            WHERE id = #{id} AND merchant_id = #{merchantId} AND replayed_at IS NULL AND event_type <> 'COUPON_CLAIM'
            FOR UPDATE
            """)
    String lockDead(@Param("id") String id, @Param("merchantId") long merchantId);

    @Insert("""
            INSERT INTO message_outbox (id, business_id, merchant_id, event_type, payload, target_group)
            SELECT #{jobId}, business_id, merchant_id, event_type, payload, consumer_group FROM message_dead_letter
            WHERE id = #{id} AND merchant_id = #{merchantId}
            """)
    void replayDead(@Param("id") String id, @Param("merchantId") long merchantId, @Param("jobId") String jobId);

    @Update("""
            UPDATE message_dead_letter SET replayed_at = UTC_TIMESTAMP(6), replay_outbox_id = #{jobId}
            WHERE id = #{id} AND merchant_id = #{merchantId}
            """)
    void markReplayed(@Param("id") String id, @Param("merchantId") long merchantId, @Param("jobId") String jobId);

    record Job(String id, String payload, int attempts, String targetGroup) {}

    record Entry(String id, long businessId, String eventType, OutboxStatus status, int attempts,
                 LocalDateTime nextAttemptAt, LocalDateTime createdAt, String lastError, String consumerGroup) {}
}
