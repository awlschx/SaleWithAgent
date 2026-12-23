package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Entity.CouponsTemplateEntity;
import com.chx.saleswithagent.Outbox.ProfileEventPublisher;
import com.chx.saleswithagent.Repository.CouponsRepository;
import com.chx.saleswithagent.Service.CouponsService;
import com.chx.saleswithagent.VO.CouponsTemplateVO;
import com.chx.saleswithagent.VO.UserCouponsVO;
import jakarta.annotation.Resource;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

@Service
public class CouponsServiceImpl implements CouponsService {
    @Resource
    private CouponsRepository couponsRepository;
    @Resource
    private ProfileEventPublisher profileEventPublisher;
    @Override
    @Transactional
    public List<CouponsTemplateVO> listCoupons() {
        List<CouponsTemplateEntity> e = couponsRepository.listCoupons();
        List<CouponsTemplateVO> list = new ArrayList<>();
        for (CouponsTemplateEntity couponsTemplateEntity : e) {
            CouponsTemplateVO couponsTemplateVO = new CouponsTemplateVO();
            BeanUtils.copyProperties(couponsTemplateEntity, couponsTemplateVO);
            // 实体没有剩余数量字段：由发行总量 - 已领取数量推导，供客服回答“还剩多少张”
            long total = couponsTemplateEntity.getTotalStock() == null ? 0L : couponsTemplateEntity.getTotalStock();
            long claimed = couponsTemplateEntity.getClaimedCount() == null ? 0L : couponsTemplateEntity.getClaimedCount();
            couponsTemplateVO.setRemainingStock(Math.max(0L, total - claimed));
            list.add(couponsTemplateVO);
        }
        return list;
    }

    @Override
    @Transactional
    public List<UserCouponsVO> mineCoupons(Long userId,String status) {
       return  couponsRepository.mineCoupons(userId,status);

    }

    @Override
    @Transactional
    public UserCouponsVO clickCoupons(Long userId, Long templateId) {
        UserCouponsVO coupon = couponsRepository.clickCoupons(userId, templateId);
        if (userId != null && templateId != null) {
            profileEventPublisher.couponClaimed(userId, templateId);
        }
        return coupon;
    }

    @Override
    @Transactional
    public Boolean deleteCoupons(Long userId, Long userCouponsId) {
        return couponsRepository.deleteCoupons(userId, userCouponsId);
    }
}
