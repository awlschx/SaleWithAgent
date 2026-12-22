package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.Repository.AdminOrderRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.AdminOrderService;
import com.chx.saleswithagent.Service.OrdersService;
import com.chx.saleswithagent.VO.AdminOrderVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/** 后台订单发货复用原 OrdersService.shipOrders 的状态机与售后占用校验。 */
@Service
@Slf4j
public class AdminOrderServiceImpl implements AdminOrderService {

    @Resource
    private AdminOrderRepository adminOrderRepository;
    @Resource
    private OrdersService ordersService;

    @Override
    public PageResult<AdminOrderVO> list(int page, int size, String orderNo, Long userId,
                                         String status, Integer orderType) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(50, Math.max(1, size));
        if (orderType != null && orderType != 0 && orderType != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "订单类型仅支持 0/1");
        }
        long total = adminOrderRepository.count(orderNo, userId, status, orderType);
        List<AdminOrderVO> items = new ArrayList<>();
        if (total > 0) {
            items = adminOrderRepository.list(orderNo, userId, status, orderType,
                    (safePage - 1) * safeSize, safeSize);
        }
        return PageResult.of(items, total, safePage, safeSize);
    }

    @Override
    public AdminOrderVO get(String orderNo) {
        if (orderNo == null || orderNo.isBlank()) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在");
        }
        AdminOrderVO vo = adminOrderRepository.findByOrderNo(orderNo.trim());
        if (vo == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在");
        }
        return vo;
    }

    @Override
    @Transactional
    public AdminOrderVO ship(String orderNo, Long operatorId) {
        get(orderNo);
        ordersService.shipOrders(orderNo);
        log.info("后台订单发货 orderNo={} operatorId={}", orderNo, operatorId);
        return get(orderNo);
    }
}
