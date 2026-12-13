package com.campusfood.sales.service;

import com.campusfood.catalog.mapper.CatalogMapper;
import com.campusfood.catalog.model.CatalogModels.BundleItem;
import com.campusfood.catalog.model.CatalogModels.Item;
import com.campusfood.catalog.model.CatalogModels.Product;
import com.campusfood.catalog.model.CatalogModels.ProductType;
import com.campusfood.common.DomainException;
import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.sales.mapper.RankingMapper;
import com.campusfood.sales.model.TodayStats;
import com.campusfood.sales.model.TodayStats.RankedProduct;
import com.campusfood.sales.model.TodayStats.Score;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class RankingService {
    private static final int LIMIT = 10;
    private static final ZoneId CAMPUS_TIME = ZoneId.of("Asia/Shanghai");
    private final OrderMapper orders;
    private final RankingMapper rankings;
    private final CatalogMapper menu;
    private final RankingCache cache;

    RankingService(OrderMapper orders, RankingMapper rankings, CatalogMapper menu, RankingCache cache) {
        this.orders = orders;
        this.rankings = rankings;
        this.menu = menu;
        this.cache = cache;
    }

    public void invalidate(long merchantId, LocalDate date) {
        cache.invalidate(key(merchantId, date));
    }

    public List<RankedProduct> today(long merchantId) {
        if (!menu.openMerchant(merchantId)) {
            throw DomainException.notFound("MERCHANT_NOT_FOUND", "商家不存在或暂停营业");
        }
        LocalDate date = businessDate();
        String key = key(merchantId, date);
        var top = cache.top(key, LIMIT, () -> load(merchantId, date));
        var visible = present(merchantId, top, true);
        if (top.size() == LIMIT && visible.size() < LIMIT) {
            // 缓存仅存销量，商品可能在榜单发布后下架。从同店的完整榜单补足在售商品。
            return present(merchantId, cache.top(key, Integer.MAX_VALUE, () -> load(merchantId, date)), true);
        }
        return visible;
    }

    @Transactional(readOnly = true)
    public TodayStats overview(long merchantId) {
        LocalDate date = businessDate();
        var totals = rankings.totals(merchantId, date);
        if (totals == null) return new TodayStats(date, BigDecimal.ZERO, 0, List.of());
        // 后台从同一数据库快照读取净额和销量，包含有历史销量的下架商品。
        return new TodayStats(date, totals.revenue(), totals.paidOrders(), present(merchantId, load(merchantId, date), false));
    }

    private LocalDate businessDate() {
        return orders.databaseNow().atOffset(ZoneOffset.UTC).atZoneSameInstant(CAMPUS_TIME).toLocalDate();
    }

    private String key(long merchantId, LocalDate date) {
        return "cf:ranking:daily:" + merchantId + ":" + date.format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    private List<Score> load(long merchantId, LocalDate date) {
        // 与 ZREVRANGE 一致，同分按 ASCII member 逆字典序，菜品与同 ID 的套餐分别排名。
        return rankings.scores(merchantId, date).stream()
                .sorted(Comparator.comparingLong(Score::quantity).thenComparing(Score::member).reversed()).toList();
    }

    private List<RankedProduct> present(long merchantId, List<Score> scores, boolean publicOnly) {
        var result = new ArrayList<RankedProduct>();
        for (int offset = 0; offset < scores.size() && result.size() < LIMIT; offset += LIMIT) {
            var batch = scores.subList(offset, Math.min(offset + LIMIT, scores.size()));
            Map<String, Product> current = new HashMap<>();
            for (ProductType type : ProductType.values()) {
                var ids = batch.stream().filter(item -> item.type() == type).map(Score::id).toList();
                if (ids.isEmpty()) continue;
                Map<Long, List<Item>> bundles = type == ProductType.SETMEAL
                        ? menu.bundleItems(merchantId, ids).stream().collect(Collectors.groupingBy(BundleItem::setmealId,
                                Collectors.mapping(BundleItem::item, Collectors.toList()))) : Map.of();
                for (var row : rankings.products(merchantId, type, ids, publicOnly)) {
                    current.put(type + ":" + row.id(), row.product(bundles.getOrDefault(row.id(), List.of()), List.of()));
                }
            }
            for (var score : batch) {
                Product product = current.get(score.member());
                if (product != null) result.add(new RankedProduct(product, score.quantity()));
                if (result.size() == LIMIT) break;
            }
        }
        return result;
    }
}
