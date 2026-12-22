package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.Outbox.OutboxRepository;
import com.chx.saleswithagent.Repository.AdminBusinessRepository;
import com.chx.saleswithagent.Service.AdminBusinessService;
import com.chx.saleswithagent.VO.AdminBusinessOverviewVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 经营看板聚合：期间订单/成交、退款、商品 Top、售后分布、当前运营快照。 */
@Service
@Slf4j
public class AdminBusinessServiceImpl implements AdminBusinessService {

    private static final List<String> AFTER_SALE_STATUSES = List.of(
            "PENDING_REVIEW", "APPROVED", "RETURNING", "COMPLETED", "REJECTED", "CANCELLED");

    @Resource
    private AdminBusinessRepository adminBusinessRepository;

    @Resource
    private OutboxRepository outboxRepository;

    @Override
    public AdminBusinessOverviewVO overview(int days) {
        if (days < 1 || days > 365) {
            throw new BizException(ErrorCode.COMMON_ERROR, "统计天数必须在 1~365 之间");
        }
        LocalDate today = LocalDate.now();
        LocalDate fromDate = today.minusDays(days - 1L);
        LocalDateTime start = fromDate.atStartOfDay();
        LocalDateTime end = today.plusDays(1).atStartOfDay();

        AdminBusinessRepository.OrderSummary summary = adminBusinessRepository.summary(start, end);
        BigDecimal refundAmount = adminBusinessRepository.refundAmount(start, end);
        BigDecimal gmv = money(summary.gmv());
        BigDecimal netGmv = gmv.subtract(refundAmount);
        BigDecimal avgOrderValue = summary.paidOrders() > 0
                ? gmv.divide(BigDecimal.valueOf(summary.paidOrders()), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;
        BigDecimal payRate = summary.totalOrders() > 0
                ? BigDecimal.valueOf(summary.paidOrders())
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(summary.totalOrders()), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;

        AdminBusinessOverviewVO vo = new AdminBusinessOverviewVO();
        vo.setGeneratedAt(LocalDateTime.now());
        vo.setDays(days);
        vo.setFromDate(fromDate);
        vo.setToDate(today);
        vo.setGmv(scale(gmv));
        vo.setRefundAmount(scale(refundAmount));
        vo.setNetGmv(scale(netGmv));
        vo.setAvgOrderValue(scale(avgOrderValue));
        vo.setPayRate(payRate);
        vo.setTotalOrders(summary.totalOrders());
        vo.setPaidOrders(summary.paidOrders());
        vo.setCanceledOrders(summary.canceledOrders());
        vo.setPendingPaymentOrders(summary.pendingPaymentOrders());
        vo.setPaidSeckillOrders(summary.paidSeckillOrders());
        vo.setPaidNormalOrders(summary.paidNormalOrders());
        vo.setSeckillGmv(scale(summary.seckillGmv()));
        vo.setNormalGmv(scale(summary.normalGmv()));

        AdminBusinessRepository.Snapshot snapshot = adminBusinessRepository.snapshot();
        vo.setUserCount(snapshot.userCount());
        vo.setProductCount(snapshot.productCount());
        vo.setLowStockProducts(snapshot.lowStockProducts());
        vo.setLowStockThreshold(AdminBusinessRepository.LOW_STOCK_THRESHOLD);
        vo.setActiveCoupons(snapshot.activeCoupons());
        vo.setEnabledBanners(snapshot.enabledBanners());
        vo.setActiveActivities(snapshot.activeActivities());
        vo.setFrozenActivities(snapshot.frozenActivities());
        vo.setOpenReconcileDiffs(snapshot.openReconcileDiffs());
        vo.setPendingAfterSales(snapshot.pendingAfterSales());
        try {
            vo.setOutboxBacklog(outboxRepository.countPending());
        } catch (Exception e) {
            vo.setOutboxBacklog(-1);
        }

        vo.setDaily(buildDaily(fromDate, today, start, end));
        vo.setOrderTypes(buildOrderTypes(start, end));
        vo.setTopProducts(buildTopProducts(start, end));
        vo.setAfterSaleDistribution(buildAfterSaleDistribution(start, end));
        return vo;
    }

    private List<AdminBusinessOverviewVO.DailyMetric> buildDaily(LocalDate fromDate, LocalDate toDate,
                                                                 LocalDateTime start, LocalDateTime end) {
        Map<LocalDate, Long> totalByDay = adminBusinessRepository.totalOrdersByDay(start, end);
        Map<LocalDate, AdminBusinessRepository.DailyPaid> paidByDay = adminBusinessRepository.paidOrdersByDay(start, end);
        Map<LocalDate, BigDecimal> refundByDay = adminBusinessRepository.refundsByDay(start, end);
        List<AdminBusinessOverviewVO.DailyMetric> list = new ArrayList<>();
        for (LocalDate date = fromDate; !date.isAfter(toDate); date = date.plusDays(1)) {
            AdminBusinessOverviewVO.DailyMetric item = new AdminBusinessOverviewVO.DailyMetric();
            item.setDate(date);
            item.setTotalOrders(totalByDay.getOrDefault(date, 0L));
            AdminBusinessRepository.DailyPaid paid = paidByDay.get(date);
            item.setPaidOrders(paid == null ? 0L : paid.paidOrders());
            item.setGmv(scale(paid == null ? BigDecimal.ZERO : paid.gmv()));
            item.setRefundAmount(scale(refundByDay.getOrDefault(date, BigDecimal.ZERO)));
            list.add(item);
        }
        return list;
    }

    private List<AdminBusinessOverviewVO.OrderTypeMetric> buildOrderTypes(LocalDateTime start, LocalDateTime end) {
        Map<Integer, AdminBusinessRepository.TypeSummary> byType = new LinkedHashMap<>();
        for (AdminBusinessRepository.TypeSummary row : adminBusinessRepository.orderTypeSummary(start, end)) {
            byType.put(row.orderType(), row);
        }
        List<AdminBusinessOverviewVO.OrderTypeMetric> list = new ArrayList<>();
        appendOrderType(list, byType.get(0), 0, "普通订单");
        appendOrderType(list, byType.get(1), 1, "秒杀订单");
        return list;
    }

    private void appendOrderType(List<AdminBusinessOverviewVO.OrderTypeMetric> list,
                                 AdminBusinessRepository.TypeSummary row, int type, String label) {
        AdminBusinessOverviewVO.OrderTypeMetric item = new AdminBusinessOverviewVO.OrderTypeMetric();
        item.setOrderType(type);
        item.setLabel(label);
        item.setTotalOrders(row == null ? 0L : row.totalOrders());
        item.setPaidOrders(row == null ? 0L : row.paidOrders());
        item.setGmv(scale(row == null ? BigDecimal.ZERO : row.gmv()));
        list.add(item);
    }

    private List<AdminBusinessOverviewVO.TopProductMetric> buildTopProducts(LocalDateTime start, LocalDateTime end) {
        List<AdminBusinessOverviewVO.TopProductMetric> list = new ArrayList<>();
        for (AdminBusinessRepository.TopProduct row : adminBusinessRepository.topProducts(start, end, 5)) {
            AdminBusinessOverviewVO.TopProductMetric item = new AdminBusinessOverviewVO.TopProductMetric();
            item.setProductId(row.productId());
            item.setProductName(row.productName());
            item.setQuantity(row.quantity());
            item.setGmv(scale(row.gmv()));
            list.add(item);
        }
        return list;
    }

    private List<AdminBusinessOverviewVO.AfterSaleMetric> buildAfterSaleDistribution(LocalDateTime start, LocalDateTime end) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (AdminBusinessRepository.AfterSaleCount row : adminBusinessRepository.afterSaleCounts(start, end)) {
            counts.put(row.status(), row.count());
        }
        List<AdminBusinessOverviewVO.AfterSaleMetric> list = new ArrayList<>();
        for (String status : AFTER_SALE_STATUSES) {
            AdminBusinessOverviewVO.AfterSaleMetric item = new AdminBusinessOverviewVO.AfterSaleMetric();
            item.setStatus(status);
            item.setLabel(afterSaleLabel(status));
            item.setCount(counts.getOrDefault(status, 0L));
            list.add(item);
        }
        return list;
    }

    private String afterSaleLabel(String status) {
        return switch (status) {
            case "PENDING_REVIEW" -> "待审核";
            case "APPROVED" -> "待寄回";
            case "RETURNING" -> "退货中";
            case "COMPLETED" -> "已完成";
            case "REJECTED" -> "已拒绝";
            case "CANCELLED" -> "已取消";
            default -> status;
        };
    }

    private BigDecimal money(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private BigDecimal scale(BigDecimal value) {
        return money(value).setScale(2, RoundingMode.HALF_UP);
    }
}
