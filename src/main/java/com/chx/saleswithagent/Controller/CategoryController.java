package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.ProductsService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/*
*分类的controller层
*分类是从商品表聚合出来的，所以数据还归商品域，只是路径单独开一个
*
*/
@Slf4j
@RestController
@RequestMapping("/api/categories")
public class CategoryController {

    @Resource
    private ProductsService productsService;

    /*
    *首页分类列表
    *返回 [{name, desc}]，desc 里带上该类商品数量
     */
    @GetMapping
    public Result<List<Map<String, Object>>> getCategories(){
        return Result.ok(productsService.getCategories());
    }
}
