package com.campusfood.catalog.mapper;

import com.campusfood.catalog.model.CatalogModels.*;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface CatalogMapper {
    String TABLE = "<choose><when test=\"type.name() == 'DISH'\">dish</when><otherwise>setmeal</otherwise></choose>";
    String COLUMNS = "id, #{type} AS type, category_id, name, description, image_url, price, stock, available";
    String PRODUCT_OWNER = " WHERE id = #{id} AND merchant_id = #{merchantId}";

    @Select("SELECT id, name, description, address FROM merchant WHERE enabled = TRUE ORDER BY id")
    List<Merchant> merchants();

    @Select("SELECT EXISTS(SELECT 1 FROM merchant WHERE id = #{merchantId} AND enabled = TRUE)")
    boolean openMerchant(long merchantId);

    @Select("SELECT id, name, sort FROM category WHERE merchant_id = #{merchantId} ORDER BY sort, id")
    List<Category> categories(long merchantId);

    @Select("SELECT id, name, sort FROM category WHERE id = #{id} AND merchant_id = #{merchantId}")
    Category category(long merchantId, long id);

    @Insert("INSERT INTO category (merchant_id, name, sort) VALUES (#{merchantId}, #{name}, #{sort})")
    void insertCategory(long merchantId, String name, int sort);

    @Update("UPDATE category SET name = #{name}, sort = #{sort} WHERE id = #{id} AND merchant_id = #{merchantId}")
    int updateCategory(long merchantId, long id, String name, int sort);

    @Delete("DELETE FROM category WHERE id = #{id} AND merchant_id = #{merchantId}")
    int deleteCategory(long merchantId, long id);

    @Select("""
            <script>
            SELECT
            """ + COLUMNS + " FROM " + TABLE + """
            WHERE merchant_id = #{merchantId}
            <if test="publicOnly"> AND available = TRUE </if>
            <if test="categoryId != null"> AND category_id = #{categoryId} </if>
            <if test="keyword != null">
                AND (LOCATE(#{keyword}, name) &gt; 0 OR LOCATE(#{keyword}, description) &gt; 0)
            </if>
            ORDER BY category_id, id
            </script>
            """)
    List<ProductRow> products(long merchantId, ProductType type, Long categoryId, String keyword, boolean publicOnly);

    @Select("<script>SELECT " + COLUMNS + " FROM " + TABLE + PRODUCT_OWNER + "</script>")
    ProductRow product(long merchantId, ProductType type, long id);

    @Select("<script>SELECT id, stock, available FROM " + TABLE + PRODUCT_OWNER + "</script>")
    SaleState saleState(long merchantId, ProductType type, long id);

    @Select("<script>SELECT id, stock, available FROM " + TABLE + """
             WHERE merchant_id = #{merchantId} AND available = TRUE AND id IN
             <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<SaleState> saleStates(long merchantId, ProductType type, List<Long> ids);

    @Insert("<script>INSERT INTO " + TABLE + """
             (merchant_id, category_id, name, description, image_url, price, stock, available)
            VALUES (#{merchantId}, #{input.categoryId}, #{input.name}, #{input.description},
                    #{input.imageUrl}, #{input.price}, #{input.stock}, #{input.available})
            </script>
            """)
    void insertProduct(long merchantId, ProductType type, ProductInput input);

    @Update("<script>UPDATE " + TABLE + """
             SET category_id = #{input.categoryId}, name = #{input.name}, description = #{input.description},
                 image_url = #{input.imageUrl}, price = #{input.price}, available = #{input.available}
            """ + PRODUCT_OWNER + "</script>")
    int updateProduct(long merchantId, ProductType type, long id, ProductInput input);

    @Update("<script>UPDATE " + TABLE + " SET stock = stock + #{delta}" + PRODUCT_OWNER + """
             AND stock + #{delta} BETWEEN 0 AND 1000000
            </script>
            """)
    int adjustStock(long merchantId, ProductType type, long id, int delta);

    @Update("<script>UPDATE " + TABLE + " SET available = #{available}" + PRODUCT_OWNER + "</script>")
    int updateAvailability(long merchantId, ProductType type, long id, boolean available);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Select("""
            <script>
            SELECT count(*) FROM dish WHERE merchant_id = #{merchantId} AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int ownedDishes(long merchantId, List<Long> ids);

    @Select("""
            <script>
            SELECT sd.setmeal_id, sd.dish_id, d.name, sd.quantity
            FROM setmeal_dish sd JOIN dish d ON d.id = sd.dish_id AND d.merchant_id = sd.merchant_id
            WHERE sd.merchant_id = #{merchantId} AND sd.setmeal_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY sd.setmeal_id, sd.dish_id
            </script>
            """)
    List<BundleItem> bundleItems(long merchantId, List<Long> ids);

    @Delete("DELETE FROM setmeal_dish WHERE setmeal_id = #{id} AND merchant_id = #{merchantId}")
    void deleteBundle(long merchantId, long id);

    @Insert("""
            <script>
            INSERT INTO setmeal_dish (merchant_id, setmeal_id, dish_id, quantity)
            VALUES
            <foreach collection="items" item="item" separator=",">
                (#{merchantId}, #{id}, #{item.dishId}, #{item.quantity})
            </foreach>
            </script>
            """)
    void insertBundle(long merchantId, long id, List<ItemInput> items);
}
