package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.AdminBannerDTO;
import com.chx.saleswithagent.Repository.AdminBannerRepository;
import com.chx.saleswithagent.Service.AdminBannerService;
import com.chx.saleswithagent.VO.AdminBannerVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

/** 轮播图管理；前台 /api/banners 只展示 enabled=1 且当前在档期的轮播。 */
@Service
@Slf4j
public class AdminBannerServiceImpl implements AdminBannerService {

    private static final Set<String> LINK_TYPES = Set.of("CATEGORY", "PRODUCT", "COUPON", "URL");

    @Resource
    private AdminBannerRepository adminBannerRepository;

    @Override
    public List<AdminBannerVO> list() {
        return adminBannerRepository.list();
    }

    @Override
    public AdminBannerVO get(long id) {
        AdminBannerVO vo = adminBannerRepository.findById(id);
        if (vo == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "轮播图不存在");
        }
        return vo;
    }

    @Override
    @Transactional
    public AdminBannerVO create(AdminBannerDTO dto, Long operatorId) {
        AdminBannerVO safe = validate(dto);
        long id = adminBannerRepository.insert(safe);
        log.info("后台创建轮播图 bannerId={} title={} operatorId={}", id, safe.getTitle(), operatorId);
        return get(id);
    }

    @Override
    @Transactional
    public AdminBannerVO update(long id, AdminBannerDTO dto, Long operatorId) {
        get(id);
        AdminBannerVO safe = validate(dto);
        int rows = adminBannerRepository.update(id, safe);
        if (rows != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "轮播图更新失败");
        }
        log.info("后台更新轮播图 bannerId={} operatorId={}", id, operatorId);
        return get(id);
    }

    @Override
    @Transactional
    public void delete(long id, Long operatorId) {
        get(id);
        adminBannerRepository.delete(id);
        log.info("后台删除轮播图 bannerId={} operatorId={}", id, operatorId);
    }

    private AdminBannerVO validate(AdminBannerDTO dto) {
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "轮播图参数不能为空");
        }
        String title = requireText(dto.getTitle(), "主标题", 50);
        String description = optionalText(dto.getDescription(), "副标题", 100);
        String buttonText = optionalText(dto.getButtonText(), "按钮文案", 20);
        String bgColor = optionalText(dto.getBgColor(), "背景色", 20);
        String linkType = requireText(dto.getLinkType(), "跳转类型", 20).toUpperCase();
        if (!LINK_TYPES.contains(linkType)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "跳转类型仅支持 CATEGORY/PRODUCT/COUPON/URL");
        }
        String linkTarget = requireText(dto.getLinkTarget(), "跳转目标", 100);
        String image = optionalText(dto.getImage(), "图片地址", 512);
        int sort = dto.getSort() == null ? 0 : dto.getSort();
        int enabled = dto.getEnabled() == null ? 1 : dto.getEnabled();
        if (enabled != 0 && enabled != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "轮播图启用状态仅支持 0/1");
        }
        if (dto.getStartAt() != null && dto.getEndAt() != null
                && !dto.getEndAt().isAfter(dto.getStartAt())) {
            throw new BizException(ErrorCode.COMMON_ERROR, "轮播结束时间必须晚于开始时间");
        }
        AdminBannerVO safe = new AdminBannerVO();
        safe.setTitle(title);
        safe.setDescription(description);
        safe.setButtonText(buttonText);
        safe.setBgColor(bgColor);
        safe.setLinkType(linkType);
        safe.setLinkTarget(linkTarget);
        safe.setSort(sort);
        safe.setEnabled(enabled);
        safe.setStartAt(dto.getStartAt());
        safe.setEndAt(dto.getEndAt());
        safe.setImage(image);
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

    private String optionalText(String value, String fieldName, int maxLength) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > maxLength) {
            throw new BizException(ErrorCode.COMMON_ERROR, fieldName + "长度不能超过 " + maxLength);
        }
        return trimmed;
    }
}
