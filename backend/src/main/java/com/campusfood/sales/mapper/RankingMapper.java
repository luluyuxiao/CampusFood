package com.campusfood.sales.mapper;

import com.campusfood.catalog.mapper.CatalogMapper;
import com.campusfood.catalog.model.CatalogModels.ProductRow;
import com.campusfood.catalog.model.CatalogModels.ProductType;
import com.campusfood.sales.model.TodayStats.Score;
import com.campusfood.sales.model.TodayStats.Totals;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

@Mapper
public interface RankingMapper {
    @Select("""
            SELECT revenue, paid_orders FROM merchant_daily_sales
            WHERE merchant_id = #{merchantId} AND sales_date = #{date}
            """)
    Totals totals(long merchantId, LocalDate date);

    @Select("""
            SELECT item_type AS type, item_id AS id, quantity FROM merchant_daily_item_sales
            WHERE merchant_id = #{merchantId} AND sales_date = #{date} AND quantity > 0
            """)
    List<Score> scores(long merchantId, LocalDate date);

    @Select("<script>SELECT " + CatalogMapper.COLUMNS + " FROM " + CatalogMapper.TABLE + """
             WHERE merchant_id = #{merchantId}
             <if test="publicOnly">AND available = TRUE</if>
             AND id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<ProductRow> products(long merchantId, ProductType type, List<Long> ids, boolean publicOnly);
}
