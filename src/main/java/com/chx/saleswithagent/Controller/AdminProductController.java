package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.AdminProductDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Search.ProductSearchIndexService;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import com.chx.saleswithagent.Service.AdminProductService;
import com.chx.saleswithagent.VO.AdminProductVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 商城后台商品管理 */
@RestController
@RequestMapping("/api/admin/products")
public class AdminProductController {

    @Resource
    private AdminProductService adminProductService;
    @Resource
    private ProductSearchIndexService productSearchIndexService;

    @GetMapping
    @RequireAdminPermission(AdminPermission.PRODUCT_VIEW)
    public Result<PageResult<AdminProductVO>> list(
            @RequestParam(required = false, defaultValue = "1") int page,
            @RequestParam(required = false, defaultValue = "10") int size,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String category) {
        return Result.ok(adminProductService.list(page, size, keyword, category));
    }

    @GetMapping("/{id}")
    @RequireAdminPermission(AdminPermission.PRODUCT_VIEW)
    public Result<AdminProductVO> get(@PathVariable long id) {
        return Result.ok(adminProductService.get(id));
    }

    @PostMapping
    @RequireAdminPermission(AdminPermission.PRODUCT_MANAGE)
    public Result<AdminProductVO> create(@RequestBody AdminProductDTO dto) {
        return Result.ok(adminProductService.create(dto, UserContext.requireUserId()));
    }

    @PutMapping("/{id}")
    @RequireAdminPermission(AdminPermission.PRODUCT_MANAGE)
    public Result<AdminProductVO> update(@PathVariable long id, @RequestBody AdminProductDTO dto) {
        return Result.ok(adminProductService.update(id, dto, UserContext.requireUserId()));
    }

    @DeleteMapping("/{id}")
    @RequireAdminPermission(AdminPermission.PRODUCT_MANAGE)
    public Result<Void> delete(@PathVariable long id) {
        adminProductService.delete(id, UserContext.requireUserId());
        return Result.ok(null);
    }

    /**
     * 全量重建 Elasticsearch 商品索引：用于首次建索引、ES 恢复后补偿或映射升级后的重建。
     * 幂等；需要商品管理权限。
     */
    @PostMapping("/search/reindex")
    @RequireAdminPermission(AdminPermission.PRODUCT_MANAGE)
    public Result<Integer> reindexSearch() {
        return Result.ok(productSearchIndexService.rebuildAll());
    }
}
