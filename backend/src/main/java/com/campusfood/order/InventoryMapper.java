package com.campusfood.order;

import com.campusfood.order.OrderModels.ItemType;
import com.campusfood.order.OrderModels.Product;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface InventoryMapper {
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
}
