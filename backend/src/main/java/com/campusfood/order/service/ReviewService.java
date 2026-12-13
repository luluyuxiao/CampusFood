package com.campusfood.order.service;

import com.campusfood.catalog.service.CatalogInvalidator;
import com.campusfood.common.DomainException;
import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.order.mapper.ReviewMapper;
import com.campusfood.order.model.OrderModels.Review;
import com.campusfood.order.model.OrderModels.ReviewInput;
import com.campusfood.order.model.OrderModels.ReviewRow;
import com.campusfood.order.model.OrderModels.ReviewSummary;
import com.campusfood.order.model.OrderModels.ReviewSummaryRow;
import com.campusfood.order.model.OrderModels.Status;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class ReviewService {
    private final ReviewMapper reviews;
    private final OrderMapper orders;
    private final CatalogInvalidator cache;

    ReviewService(ReviewMapper reviews, OrderMapper orders, CatalogInvalidator cache) {
        this.reviews = reviews;
        this.orders = orders;
        this.cache = cache;
    }

    @Transactional
    public Review create(long userId, long id, ReviewInput input) {
        var order = orders.lock(id, userId, null);
        if (order == null) {
            throw OrderService.missing();
        }
        if (order.status() != Status.COMPLETED) {
            throw DomainException.conflict("REVIEW_ORDER_NOT_COMPLETED", "完成取餐后可以评价");
        }
        long detailId = input.orderDetailId();
        String comment = input.comment().strip();
        ReviewRow previous = reviews.findForOrder(id, detailId);
        if (previous != null) {
            if (previous.rating() != input.rating() || !previous.comment().equals(comment)) {
                throw DomainException.conflict("ALREADY_REVIEWED", "该菜品已评价");
            }
            return previous.view();
        }
        if (reviews.insert(id, detailId, userId, input.rating(), comment) != 1) {
            throw DomainException.notFound("ORDER_DETAIL_NOT_FOUND", "订单内没有该菜品");
        }
        cache.mark(order.merchantId());
        return reviews.findForOrder(id, detailId).view();
    }

    public List<Review> list(long merchantId, Long beforeId, int limit) {
        return reviews.list(merchantId, beforeId, limit).stream().map(ReviewRow::view).toList();
    }

    @Transactional
    public Review setVisible(long merchantId, long id, boolean visible) {
        int updated = reviews.visibility(merchantId, id, visible);
        ReviewRow review = reviews.find(merchantId, id);
        if (review == null) {
            throw DomainException.notFound("REVIEW_NOT_FOUND", "评价不存在");
        }
        if (updated == 1) {
            cache.mark(merchantId);
        }
        return review.view();
    }

    public List<ReviewSummary> productReviews(long merchantId, String type, long productId) {
        return reviews.publicSummaries(merchantId, type, productId).stream().map(ReviewSummaryRow::view).toList();
    }
}
