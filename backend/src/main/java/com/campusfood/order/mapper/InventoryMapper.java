package com.campusfood.order.mapper;

import com.campusfood.order.model.OrderModels.ItemType;
import com.campusfood.order.model.OrderModels.Product;
import com.campusfood.order.model.StockMovement;
import com.campusfood.order.model.StockMovement.ActorType;
import com.campusfood.order.model.StockMovement.Reason;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface InventoryMapper {
    // 表名仅由枚举分支决定，商品 ID 和商家 ID 都通过参数绑定。
    String TABLE = """
            <choose>
              <when test="type.name() == 'DISH'">dish</when>
              <otherwise>setmeal</otherwise>
            </choose>
            """;
    String PRODUCT = "SELECT id, name, price, stock, available FROM " + TABLE
            + " WHERE id = #{id} AND merchant_id = #{merchantId}";

    @Select("<script>" + PRODUCT + "</script>")
    Product find(@Param("type") ItemType type, @Param("id") long id, @Param("merchantId") long merchantId);

    @Select("<script>" + PRODUCT + " FOR UPDATE</script>")
    Product lock(@Param("type") ItemType type, @Param("id") long id, @Param("merchantId") long merchantId);

    @Update("<script>UPDATE " + TABLE + """
            SET stock = stock - #{quantity}
            WHERE id = #{id} AND merchant_id = #{merchantId} AND available = TRUE AND stock &gt;= #{quantity}
            </script>
            """)
    int reserve(@Param("type") ItemType type, @Param("id") long id, @Param("merchantId") long merchantId,
                @Param("quantity") int quantity);

    @Update("<script>UPDATE " + TABLE + """
            SET stock = stock + #{quantity}
            WHERE id = #{id} AND merchant_id = #{merchantId}
            </script>
            """)
    int restore(@Param("type") ItemType type, @Param("id") long id, @Param("merchantId") long merchantId,
                @Param("quantity") int quantity);

    // 调用方已在本事务中写入 SKU 并持有排他锁，直接复制库内余额。
    @Insert("<script>" + """
            INSERT INTO inventory_movement
                (merchant_id, item_type, item_id, delta, stock_after, reason, order_id, actor_type, actor_id, created_at)
            SELECT merchant_id, #{type}, id, #{delta}, stock, #{reason}, #{orderId}, #{actorType}, #{actorId},
                   UTC_TIMESTAMP(6) FROM
            """ + TABLE + " WHERE id = #{id} AND merchant_id = #{merchantId}</script>")
    int insertMovement(long merchantId, ItemType type, long id, int delta, Reason reason, Long orderId,
                       ActorType actorType, Long actorId);

    default void recordMovement(long merchantId, ItemType type, long id, int delta, Reason reason, Long orderId,
                                ActorType actorType, Long actorId) {
        if (insertMovement(merchantId, type, id, delta, reason, orderId, actorType, actorId) != 1) {
            throw new IllegalStateException("写入库存流水时未找到商品 " + type + " #" + id);
        }
    }

    @Select("""
            <script>
            SELECT m.id, m.merchant_id, m.item_type AS type, m.item_id AS product_id, m.delta, m.stock_after,
                   m.reason, m.order_id, m.actor_type, m.actor_id, e.display_name AS actor_name, m.created_at
            FROM inventory_movement m
            LEFT JOIN employee e ON m.actor_type = 'EMPLOYEE' AND e.id = m.actor_id AND e.merchant_id = m.merchant_id
            WHERE m.merchant_id = #{merchantId} AND m.item_type = #{type} AND m.item_id = #{id}
            <if test="beforeId != null">
              AND (m.created_at, m.id) &lt; (SELECT created_at, id FROM inventory_movement
                WHERE id = #{beforeId} AND merchant_id = #{merchantId} AND item_type = #{type} AND item_id = #{id})
            </if>
            ORDER BY m.created_at DESC, m.id DESC LIMIT #{limit}
            </script>
            """)
    List<StockMovement> movements(long merchantId, ItemType type, long id, Long beforeId, int limit);
}
