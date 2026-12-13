package com.campusfood.demo;

import com.campusfood.catalog.service.CatalogInvalidator;
import com.campusfood.order.mapper.InventoryMapper;
import com.campusfood.order.model.OrderModels.ItemType;
import com.campusfood.order.model.StockMovement.ActorType;
import com.campusfood.order.model.StockMovement.Reason;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "campusfood.demo.enabled", havingValue = "true")
public class DemoData implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final CatalogInvalidator invalidator;
    private final InventoryMapper inventory;
    private final String adminHash;

    public DemoData(JdbcTemplate jdbc, CatalogInvalidator invalidator, InventoryMapper inventory, BCryptPasswordEncoder encoder,
                    @Value("${campusfood.demo.admin-password}") String password) {
        if (password.isBlank() || password.length() < 8 || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw new IllegalArgumentException("启用演示数据时请设置 8 至 72 字节的 DEMO_ADMIN_PASSWORD");
        }
        this.jdbc = jdbc;
        this.invalidator = invalidator;
        this.inventory = inventory;
        this.adminHash = encoder.encode(password);
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (jdbc.update("INSERT IGNORE INTO demo_seed (id) VALUES (1)") != 1) {
            return;
        }
        long merchantId = insertMerchant();
        jdbc.update("""
                INSERT INTO employee (merchant_id, username, password_hash, display_name, role)
                VALUES (?, 'admin', ?, '食堂管理员', 'ADMIN')
                """, merchantId, adminHash);
        long rice = insertCategory(merchantId, "招牌饭", 10);
        long noodles = insertCategory(merchantId, "面食", 20);
        long light = insertCategory(merchantId, "轻食", 30);
        long drinks = insertCategory(merchantId, "饮品", 40);
        long combos = insertCategory(merchantId, "精选套餐", 50);

        long chicken = insertDish(merchantId, rice, "照烧鸡腿饭", "照烧鸡腿配青菜、溏心蛋和软糯米饭。", "chicken", "16.80", 50);
        insertDish(merchantId, rice, "番茄牛腩饭", "慢炖牛腩裹满酸甜番茄酱汁。", "beef", "22.80", 40);
        insertDish(merchantId, noodles, "葱油拌面", "手工面搭配炸葱、葱油与鲜酱。", "noodle", "11.80", 50);
        insertDish(merchantId, rice, "麻婆豆腐饭", "软嫩豆腐、豆瓣酱和香辣花椒。", "tofu", "12.80", 45);
        insertDish(merchantId, light, "时蔬鸡肉轻食", "煎鸡胸、当季蔬菜和烤南瓜。", "lowcarb", "17.80", 35);
        long tea = insertDish(merchantId, drinks, "柠檬茶", "现切柠檬与鲜萃红茶，清爽解腻。", "tea", "6.50", 65);
        int setmealStock = 30;
        jdbc.update("""
                INSERT INTO setmeal (merchant_id, category_id, name, description, image_url, price, stock)
                VALUES (?, ?, '招牌午餐套餐', '照烧鸡腿饭与柠檬茶。', '/food/combo.jpg', 21.80, ?)
                """, merchantId, combos, setmealStock);
        long setmealId = lastId();
        inventory.recordMovement(merchantId, ItemType.SETMEAL, setmealId, setmealStock, Reason.PRODUCT_CREATED, null,
                ActorType.SYSTEM, null);
        jdbc.update("INSERT INTO setmeal_dish (merchant_id, setmeal_id, dish_id, quantity) VALUES (?, ?, ?, 1), (?, ?, ?, 1)",
                merchantId, setmealId, chicken, merchantId, setmealId, tea);
        jdbc.update("""
                INSERT INTO coupon_activity (merchant_id, title, amount, min_amount, stock, total_stock, start_at, end_at, valid_until)
                VALUES (?, '开饭福利 · 满 20 减 5', 5, 20, 100, 100,
                        UTC_TIMESTAMP(6), TIMESTAMPADD(DAY, 30, UTC_TIMESTAMP(6)), TIMESTAMPADD(DAY, 37, UTC_TIMESTAMP(6)))
                """, merchantId);
        invalidator.mark(0);
        invalidator.mark(merchantId);
    }

    private long insertMerchant() {
        jdbc.update("""
                INSERT INTO merchant (name, description, address)
                VALUES ('校园一食堂', '当日现做的热饭、面食与轻食。', '校园生活区 · 一食堂一楼')
                """);
        return lastId();
    }

    private long insertCategory(long merchantId, String name, int sort) {
        jdbc.update("INSERT INTO category (merchant_id, name, sort) VALUES (?, ?, ?)", merchantId, name, sort);
        return lastId();
    }

    private long insertDish(long merchantId, long categoryId, String name, String description, String image, String price, int stock) {
        jdbc.update("""
                INSERT INTO dish (merchant_id, category_id, name, description, image_url, price, stock)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, merchantId, categoryId, name, description, "/food/" + image + ".jpg", new java.math.BigDecimal(price), stock);
        long dishId = lastId();
        inventory.recordMovement(merchantId, ItemType.DISH, dishId, stock, Reason.PRODUCT_CREATED, null,
                ActorType.SYSTEM, null);
        return dishId;
    }

    private long lastId() {
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }
}
