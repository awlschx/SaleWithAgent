package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.ReviewDTO;
import com.chx.saleswithagent.DTO.ReviewQueryDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.ReviewsService;
import com.chx.saleswithagent.VO.ReviewSummaryVO;
import com.chx.saleswithagent.VO.ReviewUsefulVO;
import com.chx.saleswithagent.VO.ReviewVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

/*
*评价的controller层
*统计和列表挂在商品下面，提交挂在订单下面，有用挂在评价下面
*所以类上只写到/api，方法里写全路径
*
*/
@Slf4j
@RestController
@RequestMapping("/api")
public class ReviewsController {

    @Resource
    private ReviewsService reviewsService;

    /*
    *获取某件商品的评价
    *在/api/products/**白名单里，未登录也能看，useful会全部返回false
     */
    @GetMapping("/products/{id}/reviews")
    public Result<PageResult<ReviewVO>> getProductReviews(@PathVariable long id,
                                                          ReviewQueryDTO reviewQueryDTO){
        return Result.ok(reviewsService.getProductReviews(id,reviewQueryDTO));
    }

    /*
    *某件商品的评价统计（平均分、总数、星级分布）
     */
    @GetMapping("/products/{id}/reviews/summary")
    public Result<ReviewSummaryVO> getReviewSummary(@PathVariable long id){
        return Result.ok(reviewsService.getReviewSummary(id));
    }

    /*
    *对订单里的商品发表评价
    *不在白名单里，未登录会先被拦截器拦掉
     */
    @PostMapping("/orders/{orderNo}/reviews")
    public Result<ReviewVO> reviewOrders(@PathVariable String orderNo,
                                         @RequestBody ReviewDTO reviewDTO){
        long userId = UserContext.requireUserId();
        return Result.ok(reviewsService.reviewOrders(orderNo,reviewDTO,userId));
    }

    /*
    *给一条评价点有用，再点一次取消
     */
    @PostMapping("/reviews/{reviewId}/useful")
    public Result<ReviewUsefulVO> toggleUseful(@PathVariable long reviewId){
        long userId = UserContext.requireUserId();
        return Result.ok(reviewsService.toggleUseful(reviewId,userId));
    }
}
