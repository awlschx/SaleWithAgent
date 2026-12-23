package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.AdminProductDTO;
import com.chx.saleswithagent.Repository.AdminProductRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Search.ProductSearchIndexService;
import com.chx.saleswithagent.Service.AdminProductService;
import com.chx.saleswithagent.VO.AdminProductVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/** 商品主数据编辑：价格/库存会影响后续下单，但不改历史订单快照。 */
@Service
@Slf4j
public class AdminProductServiceImpl implements AdminProductService {

    @Resource
    private AdminProductRepository adminProductRepository;
    @Resource
    private ProductSearchIndexService productSearchIndexService;

    @Override
    public PageResult<AdminProductVO> list(int page, int size, String keyword, String category) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(50, Math.max(1, size));
        String kw = keyword == null ? null : keyword.trim();
        if (kw != null && kw.isEmpty()) {
            kw = null;
        }
        String cat = category == null ? null : category.trim();
        if (cat != null && cat.isEmpty()) {
            cat = null;
        }
        long total = adminProductRepository.count(kw, cat);
        List<AdminProductVO> items = new ArrayList<>();
        if (total > 0) {
            items = adminProductRepository.list(kw, cat, (safePage - 1) * safeSize, safeSize);
        }
        return PageResult.of(items, total, safePage, safeSize);
    }

    @Override
    public AdminProductVO get(long id) {
        AdminProductVO vo = adminProductRepository.findById(id);
        if (vo == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品不存在");
        }
        return vo;
    }

    @Override
    @Transactional
    public AdminProductVO create(AdminProductDTO dto, Long operatorId) {
        AdminProductDTO safe = validate(dto);
        long id = adminProductRepository.insert(safe.getName(), safe.getSpec(), safe.getCategory(),
                safe.getDescription(), safe.getDetail(),
                safe.getPrice(), safe.getOriginalPrice(), safe.getStock(), safe.getHue(), safe.getAvatar());
        adminProductRepository.upsertSearchDoc(id);
        productSearchIndexService.syncAfterCommit(List.of(id));
        log.info("后台创建商品 productId={} name={} operatorId={}", id, safe.getName(), operatorId);
        return get(id);
    }

    @Override
    @Transactional
    public AdminProductVO update(long id, AdminProductDTO dto, Long operatorId) {
        get(id);
        AdminProductDTO safe = validate(dto);
        int rows = adminProductRepository.update(id, safe.getName(), safe.getSpec(), safe.getCategory(),
                safe.getDescription(), safe.getDetail(),
                safe.getPrice(), safe.getOriginalPrice(), safe.getStock(), safe.getHue(), safe.getAvatar());
        if (rows != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品更新失败，商品可能已不存在");
        }
        adminProductRepository.upsertSearchDoc(id);
        productSearchIndexService.syncAfterCommit(List.of(id));
        log.info("后台更新商品 productId={} name={} operatorId={}", id, safe.getName(), operatorId);
        return get(id);
    }

    @Override
    @Transactional
    public void delete(long id, Long operatorId) {
        get(id);
        if (adminProductRepository.countReferences(id) > 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品已被订单、购物车、秒杀活动、评价或收藏引用，不能删除");
        }
        adminProductRepository.delete(id);
        adminProductRepository.deleteSearchDoc(id);
        productSearchIndexService.deleteAfterCommit(id);
        log.info("后台删除商品 productId={} operatorId={}", id, operatorId);
    }

    private AdminProductDTO validate(AdminProductDTO dto) {
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品参数不能为空");
        }
        String name = requireText(dto.getName(), "商品名称", 100);
        String spec = dto.getSpec() == null || dto.getSpec().isBlank() ? "默认" : dto.getSpec().trim();
        if (spec.length() > 50) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品规格不能超过 50 字");
        }
        String category = requireText(dto.getCategory(), "商品分类", 20);
        BigDecimal price = dto.getPrice();
        if (price == null || price.signum() <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品价格必须大于 0");
        }
        price = price.setScale(2, RoundingMode.HALF_UP);
        BigDecimal originalPrice = dto.getOriginalPrice();
        if (originalPrice != null) {
            if (originalPrice.signum() < 0) {
                throw new BizException(ErrorCode.COMMON_ERROR, "商品原价不能为负数");
            }
            originalPrice = originalPrice.setScale(2, RoundingMode.HALF_UP);
        }
        Integer stock = dto.getStock();
        if (stock == null || stock < 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品库存不能为负数");
        }
        Integer hue = dto.getHue() == null ? 0 : dto.getHue();
        if (hue < 0 || hue > 360) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品色相必须在 0~360 之间");
        }
        String avatar = dto.getAvatar() == null ? null : dto.getAvatar().trim();
        if (avatar != null && avatar.isEmpty()) {
            avatar = null;
        }
        if (avatar != null && avatar.length() > 255) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品图片地址不能超过 255 字");
        }
        String description = optionalText(dto.getDescription(), "商品描述", 1000);
        String detail = optionalText(dto.getDetail(), "商品详情", 10000);
        AdminProductDTO safe = new AdminProductDTO();
        safe.setName(name);
        safe.setSpec(spec);
        safe.setCategory(category);
        safe.setDescription(description);
        safe.setDetail(detail);
        safe.setPrice(price);
        safe.setOriginalPrice(originalPrice);
        safe.setStock(stock);
        safe.setHue(hue);
        safe.setAvatar(avatar);
        return safe;
    }

    private String optionalText(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new BizException(ErrorCode.COMMON_ERROR, fieldName + "长度不能超过 " + maxLength);
        }
        return trimmed;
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
