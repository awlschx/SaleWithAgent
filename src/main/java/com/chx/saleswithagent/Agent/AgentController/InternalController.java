package com.chx.saleswithagent.Agent.AgentController;

import com.chx.saleswithagent.Agent.AgentService.ProductSearchService;
import com.chx.saleswithagent.DTO.Slot;
import com.chx.saleswithagent.Repository.ReviewsRepository;
import com.chx.saleswithagent.Repository.SupportRepository;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.ProductsService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;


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
    @Resource
    private ProductsService productsService;
    @Resource
    private ReviewsRepository reviewsRepository;
    @Resource
    private SupportRepository supportRepository;

    private static int  AGENT_LIMIT = 100 ;
    // 对应 Python 发的 {"query": "...", "slot": {...}}
    public record SearchRequest(String query, Slot slot) {}

    /*
    *搜索商品,让python方面来调用，用来给python数据
     */
    @PostMapping("/products/search")
    public Result agentGetProducts(@RequestBody SearchRequest req){
        return Result.ok(productSearchService.doSearch(req.query(),req.slot()));
    }

    /*
    *
    *回表查询
     */
    @GetMapping("/products/rebackSearch")
    public Result agentRebackSearch(@RequestParam List<Integer> ids){
        return Result.ok(productSearchService.agentRebackSearch(ids));
    }
    /*
    *获取商品详细
    *
     */
    @GetMapping("/products/{id}")
    public Result agentGetProductDetail(@PathVariable long id){
        return Result.ok(productSearchService.getProduct(id));
    }

    /*
    *获取商品评价
     */
    @GetMapping("/products/{id}/review")
    public Result agentGetProductReview(@PathVariable long id){
        //商品评价总结
        return Result.ok(reviewsRepository.getReviewSummary(id));
    }

    /*
    *获取历史上下文
     */
    @GetMapping("/conversations/{id}/context")
    public Result agentGetContext(@PathVariable int id,@RequestParam int beforeMessageId){
        return Result.ok(supportRepository.getMessages(id,AGENT_LIMIT, (long) beforeMessageId));
    }

    /*
    *获取所有商品
     */
    @GetMapping("/products/all")
    public Result agentGetAllProducts(@RequestParam int currentProductId,@RequestParam int limit){
        return Result.ok(productSearchService.getAllProducts(currentProductId,limit));
    }
}
