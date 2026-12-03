package com.campusfood.coupon;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface CouponMapper {
    String ACTIVITY_COLUMNS = """
            a.id, a.merchant_id, a.title, a.total_stock, a.stock, a.amount, a.min_amount AS threshold,
            a.start_at, a.end_at, a.valid_until, a.revision, a.synced_revision, a.initialized
            """;
    String CLAIM_COLUMNS = "request_id, activity_id, user_id, status, message, accepted_at";

    @Select("SELECT " + ACTIVITY_COLUMNS + " FROM coupon_activity a WHERE a.id = #{id}")
    Activity activity(long id);

    @Select("SELECT " + ACTIVITY_COLUMNS + " FROM coupon_activity a WHERE a.id = #{id} FOR UPDATE")
    Activity lockActivity(long id);

    @Select("<script>SELECT " + ACTIVITY_COLUMNS + " FROM coupon_activity a JOIN merchant m ON a.merchant_id = m.id "
            + "WHERE m.enabled = TRUE AND a.end_at &gt; UTC_TIMESTAMP(6) - INTERVAL 7 DAY "
            + "<if test='merchantId != null'>AND a.merchant_id = #{merchantId}</if> "
            + "ORDER BY a.start_at DESC, a.id DESC LIMIT 100</script>")
    List<Activity> publicActivities(@Param("merchantId") Long merchantId);

    @Select("SELECT " + ACTIVITY_COLUMNS + " FROM coupon_activity a WHERE a.merchant_id = #{merchantId} "
            + "ORDER BY a.start_at DESC, a.id DESC LIMIT 100")
    List<Activity> merchantActivities(long merchantId);

    @Select("SELECT " + ACTIVITY_COLUMNS + " FROM coupon_activity a WHERE a.end_at > UTC_TIMESTAMP(6) "
            + "AND a.next_warm_at <= UTC_TIMESTAMP(6) ORDER BY a.next_warm_at, a.id LIMIT 24")
    List<Activity> needsWarm();

    @Insert("""
            INSERT INTO coupon_activity (merchant_id, title, total_stock, stock, amount, min_amount, start_at, end_at, valid_until)
            VALUES (#{merchantId}, #{title}, #{totalStock}, #{totalStock}, #{amount}, #{threshold}, #{startAt}, #{endAt}, #{validUntil})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    void insert(NewActivity activity);

    @Update("""
            UPDATE coupon_activity
            SET stock = stock + #{delta}, total_stock = total_stock + #{delta}, revision = revision + 1,
                next_warm_at = UTC_TIMESTAMP(6)
            WHERE id = #{id} AND UTC_TIMESTAMP(6) < start_at
                AND stock + #{delta} >= 0 AND total_stock + #{delta} BETWEEN 1 AND 1000000
            """)
    int adjustBeforeStart(@Param("id") long id, @Param("delta") int delta);

    @Update("UPDATE coupon_activity SET initialized = TRUE WHERE id = #{id} AND initialized = FALSE")
    void markInitialized(long id);

    @Update("UPDATE coupon_activity SET synced_revision = GREATEST(synced_revision, #{revision}), "
            + "next_warm_at = IF(revision <= #{revision}, NULL, next_warm_at) WHERE id = #{id}")
    void markWarmed(@Param("id") long id, @Param("revision") long revision);

    @Update("UPDATE coupon_activity SET next_warm_at = UTC_TIMESTAMP(6) + INTERVAL 10 SECOND "
            + "WHERE id = #{id} AND revision = #{revision} AND next_warm_at IS NOT NULL")
    void deferWarm(@Param("id") long id, @Param("revision") long revision);

    @Insert("""
            INSERT INTO coupon_claim_request (request_id, activity_id, user_id, status, accepted_at)
            VALUES (#{requestId}, #{activityId}, #{userId}, 'PENDING', #{acceptedAt})
            ON DUPLICATE KEY UPDATE request_id = coupon_claim_request.request_id
            """)
    void reserveReceipt(@Param("requestId") String requestId, @Param("activityId") long activityId,
                        @Param("userId") long userId, @Param("acceptedAt") LocalDateTime acceptedAt);

    @Select("SELECT " + CLAIM_COLUMNS + " FROM coupon_claim_request WHERE request_id = #{requestId} FOR UPDATE")
    Receipt lockReceipt(String requestId);

    @Select("SELECT " + CLAIM_COLUMNS + " FROM coupon_claim_request WHERE request_id = #{requestId} AND user_id = #{userId}")
    Receipt ownedReceipt(@Param("requestId") String requestId, @Param("userId") long userId);

    @Select("SELECT " + CLAIM_COLUMNS + " FROM coupon_claim_request WHERE redis_synced = FALSE "
            + "AND next_sync_at <= UTC_TIMESTAMP(6) AND status IN ('SUCCEEDED', 'FAILED') "
            + "ORDER BY next_sync_at, request_id LIMIT 32")
    List<Receipt> needsSettlementSync();

    @Update("UPDATE coupon_claim_request SET status = #{status}, message = #{message} WHERE request_id = #{requestId}")
    void finishReceipt(@Param("requestId") String requestId, @Param("status") ClaimStatus status,
                       @Param("message") String message);

    @Update("UPDATE coupon_claim_request SET redis_synced = TRUE WHERE request_id = #{requestId}")
    void receiptSynced(String requestId);

    @Update("UPDATE coupon_claim_request SET next_sync_at = UTC_TIMESTAMP(6) + INTERVAL 10 SECOND "
            + "WHERE request_id = #{requestId} AND redis_synced = FALSE")
    void deferSettlement(String requestId);

    @Select("SELECT COALESCE((SELECT enabled FROM `user` WHERE id = #{userId}), FALSE)")
    boolean userEnabled(long userId);

    @Select("SELECT COALESCE((SELECT enabled FROM merchant WHERE id = #{merchantId}), FALSE)")
    boolean merchantEnabled(long merchantId);

    @Select("SELECT id FROM user_coupon WHERE activity_id = #{activityId} AND user_id = #{userId}")
    Long existingCoupon(@Param("activityId") long activityId, @Param("userId") long userId);

    @Update("UPDATE coupon_activity SET stock = stock - 1 WHERE id = #{id} AND stock > 0")
    int takeStock(long id);

    @Insert("""
            INSERT INTO user_coupon (activity_id, user_id, status, valid_until)
            VALUES (#{activityId}, #{userId}, 'AVAILABLE', #{validUntil})
            """)
    void issue(@Param("activityId") long activityId, @Param("userId") long userId,
               @Param("validUntil") LocalDateTime validUntil);

    @Select("""
            <script>
            SELECT u.id, u.activity_id, a.title, a.amount, a.min_amount AS threshold,
                   CASE WHEN u.status = 'AVAILABLE' AND u.valid_until &lt;= UTC_TIMESTAMP(6)
                        THEN 'EXPIRED' ELSE u.status END AS status, u.valid_until
            FROM user_coupon u JOIN coupon_activity a ON u.activity_id = a.id
            WHERE u.user_id = #{userId}
            <if test='merchantId != null'>AND a.merchant_id = #{merchantId}</if>
            ORDER BY u.id DESC LIMIT 200
            </script>
            """)
    List<OwnedCoupon> myCoupons(@Param("userId") long userId, @Param("merchantId") Long merchantId);

    record Activity(long id, long merchantId, String title, int totalStock, int stock, BigDecimal amount,
                    BigDecimal threshold, LocalDateTime startAt, LocalDateTime endAt, LocalDateTime validUntil,
                    long revision, long syncedRevision, boolean initialized) {}

    record Receipt(String requestId, long activityId, long userId, ClaimStatus status, String message,
                   LocalDateTime acceptedAt) {}

    record OwnedCoupon(long id, long activityId, String title, BigDecimal amount, BigDecimal threshold,
                       UserCouponStatus status, LocalDateTime validUntil) {}

    final class NewActivity {
        private Long id;
        private final long merchantId;
        private final String title;
        private final int totalStock;
        private final BigDecimal amount;
        private final BigDecimal threshold;
        private final LocalDateTime startAt;
        private final LocalDateTime endAt;
        private final LocalDateTime validUntil;

        NewActivity(long merchantId, String title, int totalStock, BigDecimal amount, BigDecimal threshold,
                    LocalDateTime startAt, LocalDateTime endAt, LocalDateTime validUntil) {
            this.merchantId = merchantId;
            this.title = title;
            this.totalStock = totalStock;
            this.amount = amount;
            this.threshold = threshold;
            this.startAt = startAt;
            this.endAt = endAt;
            this.validUntil = validUntil;
        }

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }
    }
}
