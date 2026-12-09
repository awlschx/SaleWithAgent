package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.VO.CouponsTemplateVO;
import com.chx.saleswithagent.VO.UserCouponsVO;
import org.springframework.stereotype.Service;

import java.util.List;


public interface CouponsService {
    List<CouponsTemplateVO> listCoupons();

    List<UserCouponsVO> mineCoupons(Long userId ,String  status);

    UserCouponsVO clickCoupons(Long userId, Long templateId);

    Boolean deleteCoupons(Long userId, Long userCouponsId);
}
