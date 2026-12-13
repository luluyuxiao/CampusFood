package com.campusfood.order.service;

import com.campusfood.common.DomainException;
import com.campusfood.order.mapper.CartMapper;
import com.campusfood.order.mapper.InventoryMapper;
import com.campusfood.order.model.OrderModels.Cart;
import com.campusfood.order.model.OrderModels.CartInput;
import com.campusfood.order.model.OrderModels.CartItem;
import com.campusfood.order.model.OrderModels.CartLine;
import com.campusfood.order.model.OrderModels.Product;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

@Service
public class CartService {
    private static final int MAX_LINES = 50;
    private final CartMapper cart;
    private final InventoryMapper inventory;

    CartService(CartMapper cart, InventoryMapper inventory) {
        this.cart = cart;
        this.inventory = inventory;
    }

    public Cart get(long userId, long merchantId) {
        List<CartItem> rows = cart.view(userId, merchantId);
        BigDecimal total = rows.stream().map(CartItem::lineTotal).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Cart(merchantId, rows, total);
    }

    @Transactional
    public Cart put(long userId, CartInput input) {
        lockBuyer(userId);
        if (input.quantity() == 0) {
            cart.remove(userId, input.merchantId(), input.type(), input.productId());
            return get(userId, input.merchantId());
        }

        checkMerchant(input.merchantId());
        Product product = inventory.find(input.type(), input.productId(), input.merchantId());
        if (product == null || !product.available()) {
            throw DomainException.conflict("PRODUCT_UNAVAILABLE", "商品暂不可售");
        }
        if (product.stock() < input.quantity()) {
            throw DomainException.conflict("STOCK_INSUFFICIENT", "商品库存不足");
        }
        List<CartLine> lines = cart.checkoutLines(userId, input.merchantId());
        if (lines.size() >= MAX_LINES && lines.stream().noneMatch(
                line -> line.type() == input.type() && line.productId() == input.productId())) {
            throw DomainException.conflict("CART_FULL", "购物车最多可添加 50 种商品");
        }

        cart.put(userId, input.merchantId(), input.type(), input.productId(), input.quantity());
        return get(userId, input.merchantId());
    }

    @Transactional
    public void clear(long userId, long merchantId) {
        lockBuyer(userId);
        cart.clear(userId, merchantId);
    }

    void lockBuyer(long userId) {
        // 所有购物车写入和下单先锁用户行，确保结算读取与清空这一组操作不会吞掉并行加购。
        if (cart.lockUser(userId) == null) {
            throw new DomainException(HttpStatus.FORBIDDEN, "ACCOUNT_DISABLED", "当前账号不可用");
        }
    }

    void checkMerchant(long merchantId) {
        if (!cart.merchantEnabled(merchantId)) {
            throw DomainException.notFound("MERCHANT_NOT_FOUND", "商家不存在或暂停营业");
        }
    }
}
