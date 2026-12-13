package com.campusfood.coupon.mapper;

import com.campusfood.coupon.model.CouponModels.Activity;
import com.campusfood.coupon.model.CouponModels.NewActivity;
import com.campusfood.coupon.model.CouponModels.OwnedCoupon;
import com.campusfood.coupon.model.CouponModels.Receipt;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface CouponMapper {
    String ACTIVITY_COLUMNS = """
            a.id, a.merchant_id, a.title, a.total_stock, a.stock, a.amount, a.min_amount AS threshold,
            a.start_at, a.end_at, a.valid_until
            """;
    String CLAIM_COLUMNS = "request_id, activity_id, user_id, status, message, accepted_at";

    @Select("SELECT " + ACTIVITY_COLUMNS + " FROM coupon_activity a WHERE a.id = #{id}")
    Activity activity(long id);

    @Select("<script>SELECT " + ACTIVITY_COLUMNS + " FROM coupon_activity a JOIN merchant m ON a.merchant_id = m.id "
            + "WHERE m.enabled = TRUE AND a.end_at &gt; UTC_TIMESTAMP(6) - INTERVAL 7 DAY "
            + "<if test='merchantId != null'>AND a.merchant_id = #{merchantId}</if> "
            + "ORDER BY a.start_at DESC, a.id DESC LIMIT 100</script>")
    List<Activity> publicActivities(@Param("merchantId") Long merchantId);

    @Select("SELECT " + ACTIVITY_COLUMNS + " FROM coupon_activity a WHERE a.merchant_id = #{merchantId} "
            + "ORDER BY a.start_at DESC, a.id DESC LIMIT 100")
    List<Activity> merchantActivities(long merchantId);

    @Insert("""
            INSERT INTO coupon_activity (merchant_id, title, total_stock, stock, amount, min_amount, start_at, end_at, valid_until)
            VALUES (#{merchantId}, #{title}, #{totalStock}, #{totalStock}, #{amount}, #{threshold}, #{startAt}, #{endAt}, #{validUntil})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    void insert(NewActivity activity);

    @Update("""
            UPDATE coupon_activity
            SET stock = stock + #{delta}, total_stock = total_stock + #{delta}
            WHERE id = #{id} AND UTC_TIMESTAMP(6) < start_at
                AND stock + #{delta} >= 0 AND total_stock + #{delta} BETWEEN 1 AND 1000000
            """)
    int adjustBeforeStart(@Param("id") long id, @Param("delta") int delta);

    @Select("SELECT " + CLAIM_COLUMNS + " FROM coupon_claim_request WHERE request_id = #{requestId} AND user_id = #{userId}")
    Receipt ownedReceipt(@Param("requestId") String requestId, @Param("userId") long userId);

    @Update("""
            UPDATE coupon_activity a SET stock = stock - 1
            WHERE a.id = #{activityId} AND a.stock > 0
              AND a.start_at <= UTC_TIMESTAMP(6) AND UTC_TIMESTAMP(6) < a.end_at
              AND EXISTS (SELECT 1 FROM merchant m WHERE m.id = a.merchant_id AND m.enabled = TRUE)
              AND EXISTS (SELECT 1 FROM `user` u WHERE u.id = #{userId} AND u.enabled = TRUE)
            """)
    int takeStock(@Param("activityId") long activityId, @Param("userId") long userId);

    String ELIGIBILITY = """
                        WHEN m.enabled = FALSE THEN 'INACTIVE'
                        WHEN NOT EXISTS (SELECT 1 FROM `user` WHERE id = #{userId} AND enabled = TRUE) THEN 'USER_DISABLED'
                        WHEN UTC_TIMESTAMP(6) < a.start_at THEN 'NOT_STARTED'
                        WHEN UTC_TIMESTAMP(6) >= a.end_at THEN 'ENDED'
                        WHEN a.stock = 0 THEN 'SOLD_OUT' ELSE 'AVAILABLE' END
            FROM coupon_activity a JOIN merchant m ON m.id = a.merchant_id WHERE a.id = #{activityId}
            """;

    @Select("SELECT CASE " + ELIGIBILITY)
    String rejectionReason(@Param("activityId") long activityId, @Param("userId") long userId);

    // 在同一个快照中优先判断本人持券，避免两次查询之间恰好发完最后一张。
    @Select("""
            SELECT CASE WHEN EXISTS (SELECT 1 FROM user_coupon
                        WHERE activity_id = #{activityId} AND user_id = #{userId}) THEN 'OWNED'
            """ + ELIGIBILITY)
    String claimState(@Param("activityId") long activityId, @Param("userId") long userId);

    @Insert("""
            INSERT INTO user_coupon (activity_id, user_id, status, valid_until)
            SELECT id, #{userId}, 'AVAILABLE', valid_until FROM coupon_activity WHERE id = #{activityId}
            """)
    void issue(@Param("activityId") long activityId, @Param("userId") long userId);

    String OWNED_COUPONS = """
            SELECT u.id, u.activity_id, a.title, a.amount, a.min_amount AS threshold,
                   CASE WHEN u.status = 'AVAILABLE' AND u.valid_until <= UTC_TIMESTAMP(6)
                        THEN 'EXPIRED' ELSE u.status END AS status, u.valid_until, a.stock AS remaining_stock
            FROM user_coupon u JOIN coupon_activity a ON u.activity_id = a.id WHERE u.user_id = #{userId}
            """;

    @Select(OWNED_COUPONS + " AND u.activity_id = #{activityId}")
    OwnedCoupon ownedCoupon(@Param("activityId") long activityId, @Param("userId") long userId);

    @Select(OWNED_COUPONS + " AND (#{merchantId,jdbcType=BIGINT} IS NULL OR a.merchant_id = #{merchantId,jdbcType=BIGINT}) "
            + "ORDER BY u.id DESC LIMIT 200")
    List<OwnedCoupon> myCoupons(@Param("userId") long userId, @Param("merchantId") Long merchantId);
}
