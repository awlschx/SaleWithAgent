package com.chx.saleswithagent.Agent.AgentController;

import com.chx.saleswithagent.Agent.AgentService.ProductSearchService;
import com.chx.saleswithagent.DTO.Slot;
import com.chx.saleswithagent.Result.Result;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;


/*
*
* 转接python的调用接口，用来连接python接口
 */
@RestController
@Slf4j
@RequestMapping("/internal")
public class InternalController {

    @Resource
    private ProductSearchService productSearchService;


    // 对应 Python 发的 {"query": "...", "slot": {...}}
    public record SearchRequest(String query, Slot slot) {}

    /*
    *搜索商品,让python方面来调用，用来给python数据
     */
    @PostMapping("/products/search")
    public Result agentGetProducts(@RequestBody SearchRequest req){
        return Result.ok(productSearchService.doSearch(req.query(),req.slot()));
    }

}
