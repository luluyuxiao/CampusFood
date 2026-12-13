package com.campusfood.sales.mapper;

import com.campusfood.order.model.OrderModels.ItemType;
import com.campusfood.sales.model.SalesRecord;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface SalesMapper {
    @Select("""
            SELECT order_id, merchant_id, amount, sales_date, status
            FROM sales_order_record WHERE order_id = #{id} FOR UPDATE
            """)
    SalesRecord lock(long id);

    @Insert("""
            INSERT INTO sales_order_record (order_id, merchant_id, amount, sales_date, status)
            VALUES (#{orderId}, #{merchantId}, #{amount}, #{salesDate}, #{status})
            """)
    void insert(SalesRecord record);

    @Update("UPDATE sales_order_record SET status = 'REFUNDED' WHERE order_id = #{id} AND status = 'COUNTED'")
    int refund(long id);

    @Insert("""
            INSERT INTO merchant_daily_sales (merchant_id, sales_date, revenue, paid_orders)
            VALUES (#{merchantId}, #{salesDate}, #{amount}, 1)
            ON DUPLICATE KEY UPDATE revenue = revenue + #{amount}, paid_orders = paid_orders + 1
            """)
    void addOrder(SalesRecord record);

    @Update("""
            UPDATE merchant_daily_sales SET revenue = revenue - #{amount}, paid_orders = paid_orders - 1
            WHERE merchant_id = #{merchantId} AND sales_date = #{salesDate}
              AND paid_orders > 0 AND revenue >= #{amount}
            """)
    int subtractOrder(SalesRecord record);

    record Item(ItemType itemType, long itemId, int quantity) {}

    @Select("""
            SELECT item_type, item_id, quantity FROM order_detail
            WHERE order_id = #{id} ORDER BY item_type, item_id
            """)
    List<Item> items(long id);

    @Insert("""
            INSERT INTO merchant_daily_item_sales (merchant_id, sales_date, item_type, item_id, quantity)
            VALUES (#{sale.merchantId}, #{sale.salesDate}, #{item.itemType}, #{item.itemId}, #{item.quantity})
            ON DUPLICATE KEY UPDATE quantity = quantity + #{item.quantity}
            """)
    void addItem(SalesRecord sale, Item item);

    @Update("""
            UPDATE merchant_daily_item_sales SET quantity = quantity - #{item.quantity}
            WHERE merchant_id = #{sale.merchantId} AND sales_date = #{sale.salesDate}
              AND item_type = #{item.itemType} AND item_id = #{item.itemId} AND quantity >= #{item.quantity}
            """)
    int subtractItem(SalesRecord sale, Item item);
}
