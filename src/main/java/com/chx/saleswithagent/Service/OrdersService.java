package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.OrdersDTO;
import com.chx.saleswithagent.VO.OrderPreviewVO;
import com.chx.saleswithagent.VO.OrdersVO;

import java.util.List;

public interface OrdersService {
     List<OrdersVO> getOrders(Long userId,String status);

     OrdersVO addOrders(OrdersDTO ordersDTO, Long userId, String idempotencyKey);

    OrdersVO cancelOrders(String orderNo, Long userId);

    OrdersVO shipOrders(String orderNo);

    OrdersVO receiveOrders(String orderNo, Long userId);

    OrderPreviewVO previewOrders(OrdersDTO ordersDTO, Long userId);

    OrdersVO getOrderDetail(String orderNo, Long userId);
}
