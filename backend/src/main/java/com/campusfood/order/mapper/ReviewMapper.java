package com.campusfood.order.mapper;

import com.campusfood.order.model.OrderModels.ReviewRow;
import com.campusfood.order.model.OrderModels.ReviewSummaryRow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface ReviewMapper {
    String ADMIN_SELECT = """
            SELECT r.id, r.order_id, r.order_detail_id, d.item_name AS product_name, r.rating, r.comment,
                   u.display_name, r.visible, r.created_at
            FROM review r
            JOIN order_detail d ON d.id = r.order_detail_id
            JOIN `user` u ON u.id = r.user_id
            """;

    @Select(ADMIN_SELECT + "WHERE r.order_id = #{orderId} AND r.order_detail_id = #{detailId}")
    ReviewRow findForOrder(@Param("orderId") long orderId, @Param("detailId") long detailId);

    @Insert("""
            INSERT INTO review (order_id, order_detail_id, user_id, merchant_id, item_type, item_id, rating, comment)
            SELECT o.id, d.id, o.user_id, o.merchant_id, d.item_type, d.item_id, #{rating}, #{comment}
            FROM order_detail d JOIN orders o ON o.id = d.order_id
            WHERE d.id = #{detailId} AND o.id = #{orderId} AND o.user_id = #{userId} AND o.status = 'COMPLETED'
            """)
    int insert(@Param("orderId") long orderId, @Param("detailId") long detailId, @Param("userId") long userId,
               @Param("rating") int rating, @Param("comment") String comment);

    @Select(ADMIN_SELECT + "WHERE r.merchant_id = #{merchantId} AND r.id = #{id}")
    ReviewRow find(@Param("merchantId") long merchantId, @Param("id") long id);

    @Select("<script>" + ADMIN_SELECT + """
            WHERE r.merchant_id = #{merchantId}
            <if test="beforeId != null">AND r.id &lt; #{beforeId}</if>
            ORDER BY r.id DESC LIMIT #{limit}
            </script>
            """)
    List<ReviewRow> list(@Param("merchantId") long merchantId, @Param("beforeId") Long beforeId, @Param("limit") int limit);

    @Update("""
            UPDATE review SET visible = #{visible}
            WHERE id = #{id} AND merchant_id = #{merchantId} AND visible <> #{visible}
            """)
    int visibility(@Param("merchantId") long merchantId, @Param("id") long id, @Param("visible") boolean visible);

    @Select("""
            SELECT r.rating, r.comment, u.display_name, r.created_at
            FROM review r JOIN `user` u ON u.id = r.user_id
            WHERE r.merchant_id = #{merchantId} AND r.item_type = #{type} AND r.item_id = #{productId}
              AND r.visible = TRUE
            ORDER BY r.id DESC LIMIT 12
            """)
    List<ReviewSummaryRow> publicSummaries(@Param("merchantId") long merchantId, @Param("type") String type,
                                           @Param("productId") long productId);
}
