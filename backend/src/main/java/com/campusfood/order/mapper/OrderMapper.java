package com.campusfood.order.mapper;

import com.campusfood.order.model.OrderModels.CouponTerms;
import com.campusfood.order.model.OrderModels.DailyOrders;
import com.campusfood.order.model.OrderModels.DailyRevenue;
import com.campusfood.order.model.OrderModels.DueOrder;
import com.campusfood.order.model.OrderModels.OrderDetailRow;
import com.campusfood.order.model.OrderModels.OrderDraft;
import com.campusfood.order.model.OrderModels.OrderRow;
import com.campusfood.order.model.OrderModels.Payment;
import com.campusfood.order.model.OrderModels.PendingSummaryRow;
import com.campusfood.order.model.OrderModels.PickupRow;
import com.campusfood.order.model.OrderModels.Popular;
import com.campusfood.order.model.OrderModels.PricedLine;
import com.campusfood.order.model.OrderModels.Status;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface OrderMapper {
    String HEAD = """
            o.id, o.user_id, o.merchant_id, m.name AS merchant_name, o.status, o.subtotal, o.discount, o.total,
            o.expire_at, o.created_at, o.paid_at, o.remark, o.cancel_reason, o.last_urged_at, o.user_coupon_id AS coupon_id
            """;
    String ORDER_SELECT = "SELECT " + HEAD + "FROM orders o JOIN merchant m ON m.id = o.merchant_id ";

    @Select("SELECT UTC_TIMESTAMP(6)")
    LocalDateTime databaseNow();

    @Select("SELECT LAST_INSERT_ID()")
    long insertedId();

    @Select(ORDER_SELECT + "WHERE o.id = #{id}")
    OrderRow find(long id);

    @Select(ORDER_SELECT + "WHERE o.user_id = #{userId} AND o.request_key = #{requestKey}")
    OrderRow findRequest(@Param("userId") long userId, @Param("requestKey") String requestKey);

    @Select("""
            <script>
            SELECT id, user_id, merchant_id, NULL AS merchant_name, status, subtotal, discount, total,
                   expire_at, created_at, paid_at, remark, cancel_reason, last_urged_at, user_coupon_id AS coupon_id
            FROM orders
            WHERE id = #{id}
            <if test="userId != null">AND user_id = #{userId}</if>
            <if test="merchantId != null">AND merchant_id = #{merchantId}</if>
            FOR UPDATE
            </script>
            """)
    OrderRow lock(@Param("id") long id, @Param("userId") Long userId, @Param("merchantId") Long merchantId);

    @Select("<script>" + ORDER_SELECT + """
            WHERE 1 = 1
            <if test="userId != null">AND o.user_id = #{userId}</if>
            <if test="merchantId != null">AND o.merchant_id = #{merchantId}</if>
            <if test="status != null">AND o.status = #{status}</if>
            <if test="beforeId != null">AND o.id &lt; #{beforeId}</if>
            ORDER BY o.id DESC
            LIMIT #{limit}
            </script>
            """)
    List<OrderRow> list(@Param("userId") Long userId, @Param("merchantId") Long merchantId, @Param("status") Status status,
                        @Param("beforeId") Long beforeId, @Param("limit") int limit);

    // 一条语句读同一快照、同一数据库时刻。LIMIT 仅约束提醒 ID，不截断总数。
    @Select("""
            SELECT totals.*, overdue.id AS overdue_order_id
            FROM (
                SELECT COUNT(*) AS pending_count,
                       COUNT(CASE WHEN paid_at <= UTC_TIMESTAMP(6) - INTERVAL #{overdueAfterSeconds} SECOND
                                  THEN 1 END) AS overdue_count,
                       COALESCE(GREATEST(0, TIMESTAMPDIFF(SECOND, MIN(paid_at), UTC_TIMESTAMP(6))), 0)
                           AS oldest_waiting_seconds
                FROM orders WHERE merchant_id = #{merchantId} AND status = 'PAID'
            ) totals
            LEFT JOIN (
                SELECT id, paid_at FROM orders
                WHERE merchant_id = #{merchantId} AND status = 'PAID'
                  AND paid_at <= UTC_TIMESTAMP(6) - INTERVAL #{overdueAfterSeconds} SECOND
                ORDER BY paid_at, id LIMIT 20
            ) overdue ON TRUE
            ORDER BY overdue.paid_at, overdue.id
            """)
    List<PendingSummaryRow> pendingSummary(@Param("merchantId") long merchantId,
                                           @Param("overdueAfterSeconds") int overdueAfterSeconds);

    @Select("""
            <script>
            SELECT d.order_id, d.id, d.item_type AS type, d.item_id AS product_id, d.item_name AS name,
                   d.unit_price, d.quantity, d.unit_price * d.quantity AS line_total, r.id IS NOT NULL AS reviewed
            FROM order_detail d
            LEFT JOIN review r ON r.order_detail_id = d.id
            WHERE d.order_id IN <foreach collection="orderIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY d.order_id, d.item_type, d.item_id
            </script>
            """)
    List<OrderDetailRow> details(@Param("orderIds") List<Long> orderIds);

    @Insert("""
            INSERT INTO orders (user_id, merchant_id, request_key, user_coupon_id, status, subtotal, discount, total,
                                remark, created_at, expire_at, updated_at)
            VALUES (#{userId}, #{merchantId}, #{requestKey}, #{couponId}, 'PENDING_PAYMENT', #{subtotal},
                    #{discount}, #{total}, #{remark}, #{createdAt}, #{expireAt}, #{createdAt})
            """)
    int insertOrder(OrderDraft draft);

    @Insert("""
            <script>
            INSERT INTO order_detail (order_id, item_type, item_id, item_name, unit_price, quantity) VALUES
            <foreach collection="lines" item="line" separator=",">
                (#{orderId}, #{line.type}, #{line.productId}, #{line.name}, #{line.price}, #{line.quantity})
            </foreach>
            </script>
            """)
    int insertDetails(@Param("orderId") long orderId, @Param("lines") List<PricedLine> lines);

    @Select("""
            SELECT a.amount, a.min_amount AS minimum
            FROM user_coupon c JOIN coupon_activity a ON a.id = c.activity_id
            WHERE c.id = #{couponId} AND c.user_id = #{userId} AND a.merchant_id = #{merchantId}
              AND c.status = 'AVAILABLE' AND c.valid_until > UTC_TIMESTAMP(6)
            """)
    CouponTerms coupon(@Param("couponId") long couponId, @Param("userId") long userId,
                       @Param("merchantId") long merchantId);

    @Update("""
            UPDATE user_coupon SET status = 'LOCKED', locked_order_id = #{orderId}
            WHERE id = #{couponId} AND user_id = #{userId} AND status = 'AVAILABLE'
              AND locked_order_id IS NULL AND valid_until > UTC_TIMESTAMP(6)
            """)
    int lockCoupon(@Param("couponId") long couponId, @Param("userId") long userId, @Param("orderId") long orderId);

    @Update("""
            UPDATE user_coupon SET status = 'USED'
            WHERE id = #{couponId} AND locked_order_id = #{orderId} AND status = 'LOCKED'
            """)
    int useCoupon(@Param("couponId") long couponId, @Param("orderId") long orderId);

    @Update("""
            UPDATE user_coupon SET status = 'AVAILABLE', locked_order_id = NULL
            WHERE id = #{couponId} AND locked_order_id = #{orderId} AND status = #{expectedStatus}
            """)
    int releaseCoupon(@Param("couponId") long couponId, @Param("orderId") long orderId,
                      @Param("expectedStatus") String expectedStatus);

    @Update("""
            UPDATE orders SET status = 'PAID', paid_at = UTC_TIMESTAMP(6), updated_at = UTC_TIMESTAMP(6)
            WHERE id = #{id} AND status = 'PENDING_PAYMENT' AND expire_at > UTC_TIMESTAMP(6)
            """)
    int pay(long id);

    @Insert("""
            INSERT INTO payment_record (order_id, payment_reference, amount, status, paid_at)
            SELECT id, CONCAT('LOCAL-', id), total, 'SUCCEEDED', paid_at FROM orders WHERE id = #{id} AND status = 'PAID'
            """)
    int recordPayment(long id);

    @Select("SELECT amount, status, paid_at, refunded_at FROM payment_record WHERE order_id = #{id} FOR UPDATE")
    Payment lockPayment(long id);

    @Update("""
            UPDATE payment_record SET status = 'REFUNDED', refunded_at = UTC_TIMESTAMP(6)
            WHERE order_id = #{id} AND status = 'SUCCEEDED'
            """)
    int refundPayment(long id);

    @Update("""
            UPDATE orders SET status = #{next}, cancel_reason = #{reason}, updated_at = UTC_TIMESTAMP(6)
            WHERE id = #{id} AND status = #{expected}
            """)
    int move(@Param("id") long id, @Param("expected") Status expected, @Param("next") Status next,
             @Param("reason") String reason);

    @Update("""
            UPDATE orders SET pickup_digest = #{digest}, pickup_expires_at = #{expiresAt}
            WHERE id = #{id} AND user_id = #{userId} AND status = 'READY'
            """)
    int setPickupCode(long id, long userId, byte[] digest, LocalDateTime expiresAt);

    @Select("SELECT id FROM orders WHERE pickup_digest = #{digest} AND merchant_id = #{merchantId}")
    Long identifyPickup(byte[] digest, long merchantId);

    @Select("""
            SELECT id, user_id, status, pickup_redeemed_at FROM orders
            WHERE id = #{id} AND merchant_id = #{merchantId} AND pickup_digest = #{digest} FOR UPDATE
            """)
    PickupRow lockPickup(long id, long merchantId, byte[] digest);

    @Select("SELECT id FROM employee WHERE id = #{employeeId} AND merchant_id = #{merchantId} AND enabled = TRUE FOR SHARE")
    Long pickupEmployee(long merchantId, long employeeId);

    @Update("""
            UPDATE orders SET status = 'COMPLETED', pickup_redeemed_at = #{now},
                              pickup_employee_id = #{employeeId}, updated_at = #{now}
            WHERE id = #{id} AND status = 'READY' AND pickup_expires_at > #{now}
            """)
    int redeemPickup(long id, long employeeId, LocalDateTime now);

    @Update("""
            UPDATE orders SET status = 'CANCELLED', cancel_reason = '支付超时', updated_at = UTC_TIMESTAMP(6)
            WHERE id = #{id} AND status = 'PENDING_PAYMENT' AND expire_at <= UTC_TIMESTAMP(6)
            """)
    int cancelDue(long id);

    @Update("""
            UPDATE orders SET last_urged_at = UTC_TIMESTAMP(6), updated_at = UTC_TIMESTAMP(6)
            WHERE id = #{id} AND status IN ('PAID', 'PREPARING')
              AND (last_urged_at IS NULL OR last_urged_at <= UTC_TIMESTAMP(6) - INTERVAL 1 MINUTE)
            """)
    int urge(long id);

    @Select("""
            <script>
            SELECT id, expire_at FROM orders WHERE status = 'PENDING_PAYMENT' AND expire_at &lt;= UTC_TIMESTAMP(6)
            <if test="afterExpiry != null">
              AND (expire_at &gt; #{afterExpiry} OR (expire_at = #{afterExpiry} AND id &gt; #{afterId}))
            </if>
            ORDER BY expire_at, id LIMIT #{limit}
            </script>
            """)
    List<DueOrder> due(@Param("afterExpiry") LocalDateTime afterExpiry, @Param("afterId") long afterId,
                       @Param("limit") int limit);

    @Select("""
            SELECT DATE(created_at + INTERVAL 8 HOUR) AS date, COUNT(*) AS order_count,
                   SUM(status = 'COMPLETED') AS completed_count
            FROM orders
            WHERE merchant_id = #{merchantId} AND created_at >= #{start} AND created_at < #{end}
            GROUP BY DATE(created_at + INTERVAL 8 HOUR)
            """)
    List<DailyOrders> dailyOrders(@Param("merchantId") long merchantId, @Param("start") LocalDateTime start,
                                  @Param("end") LocalDateTime end);

    @Select("""
            SELECT DATE(paid_at + INTERVAL 8 HOUR) AS date, SUM(total) AS revenue
            FROM orders
            WHERE merchant_id = #{merchantId} AND paid_at >= #{start} AND paid_at < #{end} AND status <> 'CANCELLED'
            GROUP BY DATE(paid_at + INTERVAL 8 HOUR)
            """)
    List<DailyRevenue> dailyRevenue(@Param("merchantId") long merchantId, @Param("start") LocalDateTime start,
                                    @Param("end") LocalDateTime end);

    @Select("""
            SELECT MAX(d.item_name) AS name, SUM(d.quantity) AS quantity
            FROM orders o JOIN order_detail d ON d.order_id = o.id
            WHERE o.merchant_id = #{merchantId} AND o.paid_at >= #{start} AND o.paid_at < #{end}
              AND o.status <> 'CANCELLED'
            GROUP BY d.item_type, d.item_id
            ORDER BY quantity DESC, d.item_type, d.item_id
            LIMIT 8
            """)
    List<Popular> popular(@Param("merchantId") long merchantId, @Param("start") LocalDateTime start,
                          @Param("end") LocalDateTime end);
}
