package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.AdminCouponDTO;
import com.chx.saleswithagent.Repository.AdminCouponRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.AdminCouponService;
import com.chx.saleswithagent.VO.AdminCouponVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/** 优惠券模板管理；领取/核销规则仍由用户侧原有 CouponsRepository 负责。 */
@Service
@Slf4j
public class AdminCouponServiceImpl implements AdminCouponService {

    @Resource
    private AdminCouponRepository adminCouponRepository;

    @Override
    public PageResult<AdminCouponVO> list(int page, int size, String keyword, Integer status) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(50, Math.max(1, size));
        if (status != null && status != 0 && status != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "优惠券状态仅支持 0/1");
        }
        String kw = keyword == null ? null : keyword.trim();
        if (kw != null && kw.isEmpty()) {
            kw = null;
        }
        long total = adminCouponRepository.count(kw, status);
        List<AdminCouponVO> items = new ArrayList<>();
        if (total > 0) {
            items = adminCouponRepository.list(kw, status, (safePage - 1) * safeSize, safeSize);
        }
        return PageResult.of(items, total, safePage, safeSize);
    }

    @Override
    public AdminCouponVO get(long id) {
        AdminCouponVO vo = adminCouponRepository.findById(id);
        if (vo == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "优惠券模板不存在");
        }
        return vo;
    }

    @Override
    @Transactional
    public AdminCouponVO create(AdminCouponDTO dto, Long operatorId) {
        AdminCouponDTO safe = validate(dto, 0);
        long id = adminCouponRepository.insert(safe.getTitle(), safe.getMinAmount(), safe.getOffAmount(),
                safe.getCategory(), safe.getValidDays(), safe.getTotalStock(), safe.getStatus());
        log.info("后台创建优惠券模板 couponId={} title={} operatorId={}", id, safe.getTitle(), operatorId);
        return get(id);
    }

    @Override
    @Transactional
    public AdminCouponVO update(long id, AdminCouponDTO dto, Long operatorId) {
        AdminCouponVO current = get(id);
        AdminCouponDTO safe = validate(dto, current.getClaimedCount());
        int rows = adminCouponRepository.update(id, safe.getTitle(), safe.getMinAmount(), safe.getOffAmount(),
                safe.getCategory(), safe.getValidDays(), safe.getTotalStock(), safe.getStatus());
        if (rows != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "优惠券模板更新失败");
        }
        log.info("后台更新优惠券模板 couponId={} operatorId={}", id, operatorId);
        return get(id);
    }

    @Override
    @Transactional
    public void delete(long id, Long operatorId) {
        get(id);
        if (adminCouponRepository.countUserCoupons(id) > 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "优惠券已被用户领取，不能删除，请改为下架");
        }
        adminCouponRepository.delete(id);
        log.info("后台删除优惠券模板 couponId={} operatorId={}", id, operatorId);
    }

    private AdminCouponDTO validate(AdminCouponDTO dto, int claimedCount) {
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "优惠券参数不能为空");
        }
        String title = requireText(dto.getTitle(), "优惠券名称", 64);
        BigDecimal minAmount = dto.getMinAmount() == null ? BigDecimal.ZERO : dto.getMinAmount();
        if (minAmount.signum() < 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "使用门槛不能为负数");
        }
        minAmount = minAmount.setScale(2, RoundingMode.HALF_UP);
        BigDecimal offAmount = dto.getOffAmount();
        if (offAmount == null || offAmount.signum() <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "优惠金额必须大于 0");
        }
        offAmount = offAmount.setScale(2, RoundingMode.HALF_UP);
        if (minAmount.signum() > 0 && offAmount.compareTo(minAmount) > 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "优惠金额不能大于使用门槛");
        }
        String category = dto.getCategory() == null ? null : dto.getCategory().trim();
        if (category != null && category.isEmpty()) {
            category = null;
        }
        if (category != null && category.length() > 32) {
            throw new BizException(ErrorCode.COMMON_ERROR, "限定品类不能超过 32 字");
        }
        int validDays = dto.getValidDays() == null ? 7 : dto.getValidDays();
        if (validDays < 1 || validDays > 3650) {
            throw new BizException(ErrorCode.COMMON_ERROR, "有效天数必须在 1~3650 之间");
        }
        int totalStock = dto.getTotalStock() == null ? 0 : dto.getTotalStock();
        if (totalStock < claimedCount) {
            throw new BizException(ErrorCode.COMMON_ERROR, "发放总量不能小于已领取数量 " + claimedCount);
        }
        int status = dto.getStatus() == null ? 1 : dto.getStatus();
        if (status != 0 && status != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "优惠券状态仅支持 0/1");
        }
        AdminCouponDTO safe = new AdminCouponDTO();
        safe.setTitle(title);
        safe.setMinAmount(minAmount);
        safe.setOffAmount(offAmount);
        safe.setCategory(category);
        safe.setValidDays(validDays);
        safe.setTotalStock(totalStock);
        safe.setStatus(status);
        return safe;
    }

    private String requireText(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new BizException(ErrorCode.COMMON_ERROR, fieldName + "不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new BizException(ErrorCode.COMMON_ERROR, fieldName + "长度不能超过 " + maxLength);
        }
        return trimmed;
    }
}
