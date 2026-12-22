package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.AdminOrderVO;

/** 商城后台订单查询与发货 */
public interface AdminOrderService {

    PageResult<AdminOrderVO> list(int page, int size, String orderNo, Long userId,
                                  String status, Integer orderType);

    AdminOrderVO get(String orderNo);

    AdminOrderVO ship(String orderNo, Long operatorId);
}
