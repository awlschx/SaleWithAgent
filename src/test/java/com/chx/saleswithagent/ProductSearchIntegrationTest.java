package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.DTO.AdminProductDTO;
import com.chx.saleswithagent.DTO.ProductQueryDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.AdminProductService;
import com.chx.saleswithagent.Service.ProductsService;
import com.chx.saleswithagent.VO.AdminProductVO;
import com.chx.saleswithagent.VO.ProductsVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 商品内容字段与 MySQL 搜索降级路径集成测试（真实 MySQL，事务回滚；关闭 ES 验证回退）。
 */
@SpringBootTest(properties = "app.search.elasticsearch.enabled=false")
@Transactional
class ProductSearchIntegrationTest {

    @Resource
    private AdminProductService adminProductService;
    @Resource
    private ProductsService productsService;
    @Resource
    private JdbcTemplate jdbc;

    @Test
    void adminProductDescriptionDetailCrudAndValidation() {
        String token = String.valueOf(System.nanoTime() % 1_000_000L);
        AdminProductDTO dto = new AdminProductDTO();
        dto.setName("搜索测试商品-" + token);
        dto.setSpec("规格-" + token);
        dto.setCategory("分类-" + token);
        dto.setDescription("商品描述卖点-" + token);
        dto.setDetail("商品详情参数-" + token);
        dto.setPrice(new BigDecimal("88.00"));
        dto.setOriginalPrice(new BigDecimal("99.00"));
        dto.setStock(20);
        dto.setHue(30);

        AdminProductVO created = adminProductService.create(dto, 1L);
        assertEquals("商品描述卖点-" + token, created.getDescription());
        assertEquals("商品详情参数-" + token, created.getDetail());

        dto.setDescription("更新描述-" + token);
        dto.setDetail("更新详情-" + token);
        AdminProductVO updated = adminProductService.update(created.getId(), dto, 1L);
        assertEquals("更新描述-" + token, updated.getDescription());
        assertEquals("更新详情-" + token, updated.getDetail());

        ProductsVO detail = productsService.getProduct(created.getId());
        assertEquals("更新描述-" + token, detail.getDescription());
        assertEquals("更新详情-" + token, detail.getDetail());

        AdminProductDTO tooLongDescription = copy(dto);
        tooLongDescription.setDescription("x".repeat(1001));
        BizException descEx = assertThrows(BizException.class,
                () -> adminProductService.create(tooLongDescription, 1L));
        assertTrue(descEx.getMessage().contains("商品描述长度不能超过 1000"), descEx.getMessage());

        AdminProductDTO tooLongDetail = copy(dto);
        tooLongDetail.setDetail("x".repeat(10001));
        BizException detailEx = assertThrows(BizException.class,
                () -> adminProductService.create(tooLongDetail, 1L));
        assertTrue(detailEx.getMessage().contains("商品详情长度不能超过 10000"), detailEx.getMessage());
    }

    @Test
    void mysqlFallbackSearchCoversNameCategorySpecDescriptionAndDetail() {
        String token = String.valueOf(System.nanoTime() % 1_000_000L);
        AdminProductDTO dto = new AdminProductDTO();
        dto.setName("搜索字段商品-" + token);
        dto.setSpec("规格词-" + token + "A");
        dto.setCategory("分类词-" + token + "B");
        dto.setDescription("描述词-" + token + "C");
        dto.setDetail("详情词-" + token + "D\n第二行说明");
        dto.setPrice(new BigDecimal("66.00"));
        dto.setStock(9);
        dto.setHue(180);
        AdminProductVO created = adminProductService.create(dto, 1L);

        assertFound("分类词-" + token + "B", created.getId());
        assertFound("规格词-" + token + "A", created.getId());
        assertFound("描述词-" + token + "C", created.getId());
        assertFound("详情词-" + token + "D", created.getId());

        // 确认数据库中已落库 description/detail（非 API 临时生成）
        String savedDescription = jdbc.queryForObject(
                "SELECT description FROM products WHERE id = ?", String.class, created.getId());
        String savedDetail = jdbc.queryForObject(
                "SELECT detail FROM products WHERE id = ?", String.class, created.getId());
        assertEquals("描述词-" + token + "C", savedDescription);
        assertNotNull(savedDetail);
        assertTrue(savedDetail.contains("详情词-" + token + "D"));
    }

    private void assertFound(String keyword, long expectedId) {
        ProductQueryDTO query = new ProductQueryDTO();
        query.setQ(keyword);
        query.setPage(1);
        query.setSize(10);
        PageResult<ProductsVO> result = productsService.pageProduct(query);
        assertTrue(result.getItems().stream().anyMatch(p -> p.getId().equals((int) expectedId)),
                "keyword=" + keyword + " total=" + result.getTotal());
    }

    private static AdminProductDTO copy(AdminProductDTO source) {
        AdminProductDTO dto = new AdminProductDTO();
        dto.setName(source.getName());
        dto.setSpec(source.getSpec());
        dto.setCategory(source.getCategory());
        dto.setDescription(source.getDescription());
        dto.setDetail(source.getDetail());
        dto.setPrice(source.getPrice());
        dto.setOriginalPrice(source.getOriginalPrice());
        dto.setStock(source.getStock());
        dto.setHue(source.getHue());
        dto.setAvatar(source.getAvatar());
        return dto;
    }
}
