package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 业务经营看板。
 *
 * 口径：
 * - 订单/成交：按订单创建时间落在期间内统计；paid_at 非空算已支付；GMV 为已支付订单 pay_amount 合计（未扣退款）；
 * - 退款：按 after_sale_tickets.refunded_at 落在期间内且 status=COMPLETED 的 refund_amount 合计；
 * - 支付率：期间创建订单中已支付订单数 / 期间创建订单数；
 * - 库存/优惠券/活动/差异/售后待办为当前快照，不随期间变化。
 */
@Data
public class AdminBusinessOverviewVO {
    private LocalDateTime generatedAt;
    private int days;
    private LocalDate fromDate;
    private LocalDate toDate;

    private BigDecimal gmv;
    private BigDecimal refundAmount;
    private BigDecimal netGmv;
    private BigDecimal avgOrderValue;
    private BigDecimal payRate;

    private long totalOrders;
    private long paidOrders;
    private long canceledOrders;
    private long pendingPaymentOrders;

    private long paidSeckillOrders;
    private long paidNormalOrders;
    private BigDecimal seckillGmv;
    private BigDecimal normalGmv;

    private long userCount;
    private long productCount;
    private long lowStockProducts;
    private long lowStockThreshold;
    private long activeCoupons;
    private long enabledBanners;
    private long activeActivities;
    private long frozenActivities;
    private long openReconcileDiffs;
    private long outboxBacklog;
    private long pendingAfterSales;

    private List<DailyMetric> daily;
    private List<OrderTypeMetric> orderTypes;
    private List<TopProductMetric> topProducts;
    private List<AfterSaleMetric> afterSaleDistribution;

    @Data
    public static class DailyMetric {
        private LocalDate date;
        private long totalOrders;
        private long paidOrders;
        private BigDecimal gmv;
        private BigDecimal refundAmount;
    }

    @Data
    public static class OrderTypeMetric {
        private int orderType;
        private String label;
        private long totalOrders;
        private long paidOrders;
        private BigDecimal gmv;
    }

    @Data
    public static class TopProductMetric {
        private long productId;
        private String productName;
        private long quantity;
        private BigDecimal gmv;
    }

    @Data
    public static class AfterSaleMetric {
        private String status;
        private String label;
        private long count;
    }
}
