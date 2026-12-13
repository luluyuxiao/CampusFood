package com.campusfood.order.mapper;

import com.campusfood.order.model.OrderModels.CartItem;
import com.campusfood.order.model.OrderModels.CartLine;
import com.campusfood.order.model.OrderModels.ItemType;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface CartMapper {
    @Select("SELECT id FROM `user` WHERE id = #{userId} AND enabled = TRUE FOR UPDATE")
    Long lockUser(long userId);

    @Select("SELECT COUNT(*) FROM merchant WHERE id = #{merchantId} AND enabled = TRUE")
    boolean merchantEnabled(long merchantId);

    @Select("""
            SELECT c.item_type AS type, c.item_id AS product_id, c.quantity
            FROM shopping_cart c
            WHERE c.user_id = #{userId} AND c.merchant_id = #{merchantId}
            ORDER BY c.item_type, c.item_id
            """)
    List<CartLine> checkoutLines(@Param("userId") long userId, @Param("merchantId") long merchantId);

    @Select("""
            SELECT c.item_type AS type, c.item_id AS product_id, COALESCE(d.name, s.name, '已移除的商品') AS name,
                   COALESCE(d.image_url, s.image_url, '') AS image_url, COALESCE(d.price, s.price, 0) AS price,
                   c.quantity, COALESCE(d.stock, s.stock, 0) AS stock,
                   COALESCE(d.available, s.available, FALSE) AS available,
                   COALESCE(d.price, s.price, 0) * c.quantity AS line_total
            FROM shopping_cart c
            LEFT JOIN dish d ON c.item_type = 'DISH' AND d.id = c.item_id AND d.merchant_id = c.merchant_id
            LEFT JOIN setmeal s ON c.item_type = 'SETMEAL' AND s.id = c.item_id AND s.merchant_id = c.merchant_id
            WHERE c.user_id = #{userId} AND c.merchant_id = #{merchantId}
            ORDER BY c.item_type, c.item_id
            """)
    List<CartItem> view(@Param("userId") long userId, @Param("merchantId") long merchantId);

    @Insert("""
            INSERT INTO shopping_cart (user_id, merchant_id, item_type, item_id, quantity)
            VALUES (#{userId}, #{merchantId}, #{type}, #{productId}, #{quantity})
            ON DUPLICATE KEY UPDATE quantity = #{quantity}
            """)
    int put(@Param("userId") long userId, @Param("merchantId") long merchantId, @Param("type") ItemType type,
            @Param("productId") long productId, @Param("quantity") int quantity);

    @Delete("""
            DELETE FROM shopping_cart
            WHERE user_id = #{userId} AND merchant_id = #{merchantId} AND item_type = #{type} AND item_id = #{productId}
            """)
    int remove(@Param("userId") long userId, @Param("merchantId") long merchantId, @Param("type") ItemType type,
               @Param("productId") long productId);

    @Delete("DELETE FROM shopping_cart WHERE user_id = #{userId} AND merchant_id = #{merchantId}")
    int clear(@Param("userId") long userId, @Param("merchantId") long merchantId);
}
