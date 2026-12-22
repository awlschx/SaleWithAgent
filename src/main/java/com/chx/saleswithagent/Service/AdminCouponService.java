package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.AdminCouponDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.AdminCouponVO;

/** 商城后台优惠券模板管理 */
public interface AdminCouponService {

    PageResult<AdminCouponVO> list(int page, int size, String keyword, Integer status);

    AdminCouponVO get(long id);

    AdminCouponVO create(AdminCouponDTO dto, Long operatorId);

    AdminCouponVO update(long id, AdminCouponDTO dto, Long operatorId);

    void delete(long id, Long operatorId);
}
