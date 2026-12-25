package com.chx.saleswithagent.Agent.AgentController;

import com.chx.saleswithagent.Agent.AgentService.InternalQueryService;
import com.chx.saleswithagent.Agent.AgentService.ProductSearchService;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.OrdersDTO;
import com.chx.saleswithagent.DTO.Slot;
import com.chx.saleswithagent.Repository.ReviewsRepository;
import com.chx.saleswithagent.Repository.SupportRepository;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.ProductsService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
    @Resource
    private InternalQueryService internalQueryService;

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
    *获取历史上下文（纵深校验会话归属：非本人会话返回 403，不存在返回 404）
     */
    @GetMapping("/conversations/{id}/context")
    public ResponseEntity<Result<?>> agentGetContext(@PathVariable int id, @RequestParam int beforeMessageId){
        long userId = UserContext.requireUserId();
        Long ownerId = supportRepository.findConversationOwner(id);
        if (ownerId == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Result.fail(404, "会话不存在"));
        }
        if (userId <= 0 || !ownerId.equals(userId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Result.fail(403, "非当前用户会话"));
        }
        return ResponseEntity.ok(Result.ok(supportRepository.getMessages(id, AGENT_LIMIT, (long) beforeMessageId)));
    }

    /*
    *获取所有商品
     */
    @GetMapping("/products/all")
    public Result agentGetAllProducts(@RequestParam int currentProductId,@RequestParam int limit){
        return Result.ok(productSearchService.getAllProducts(currentProductId,limit));
    }

    /*
    *我的订单列表（分页）：status 默认 all，page 默认 1，size 默认 5、最大 20
    *不返回 addressSnapshot，避免姓名/完整手机号进入模型上下文
     */
    @GetMapping("/orders")
    public Result agentListOrders(@RequestParam(defaultValue = "all") String status,
                                  @RequestParam(defaultValue = "1") Integer page,
                                  @RequestParam(defaultValue = "5") Integer size) {
        long userId = UserContext.requireUserId();
        return Result.ok(internalQueryService.listOrders(userId, status, page, size));
    }

    /*
    *订单详情：复用 OrdersService.getOrderDetail 的归属校验，地址快照手机号脱敏
    *订单不存在或不属于当前用户时由服务层抛 ORDER_NOT_FOUND(40006)
     */
    @GetMapping("/orders/{orderNo}")
    public Result agentGetOrderDetail(@PathVariable String orderNo) {
        long userId = UserContext.requireUserId();
        return Result.ok(internalQueryService.getOrderDetail(userId, orderNo));
    }

    /*
    *订单试算：语义只读，不落库、不核销优惠券
     */
    @PostMapping("/orders/preview")
    public Result agentPreviewOrder(@RequestBody OrdersDTO ordersDTO) {
        long userId = UserContext.requireUserId();
        return Result.ok(internalQueryService.previewOrder(ordersDTO, userId));
    }

    /*
    *我的优惠券：status=ok|dead|all，过滤规则复用 CouponsRepository
     */
    @GetMapping("/coupons/mine")
    public Result agentMyCoupons(@RequestParam(defaultValue = "all") String status) {
        long userId = UserContext.requireUserId();
        return Result.ok(internalQueryService.myCoupons(userId, status));
    }

    /*
    *可领取的优惠券模板
     */
    @GetMapping("/coupons/available")
    public Result agentAvailableCoupons() {
        return Result.ok(internalQueryService.availableCoupons());
    }

    /*
    *我的购物车
     */
    @GetMapping("/cart")
    public Result agentGetCart() {
        long userId = UserContext.requireUserId();
        return Result.ok(internalQueryService.cart(userId));
    }

    /*
    *我的收藏（裁剪字段）
     */
    @GetMapping("/favorites")
    public Result agentGetFavorites() {
        long userId = UserContext.requireUserId();
        return Result.ok(internalQueryService.favorites(userId));
    }

    /*
    *收货地址（phone 替换为 phoneMasked，不返回明文手机号）
     */
    @GetMapping("/addresses")
    public Result agentGetAddresses() {
        long userId = UserContext.requireUserId();
        return Result.ok(internalQueryService.addresses(userId));
    }

    /*
    *商品评价列表（分页，size 最大 10，可按星级筛选）
    *与 /products/{id}/review 的汇总接口互补，用于分析差评集中在哪
     */
    @GetMapping("/products/{id}/reviews")
    public Result agentGetProductReviewList(@PathVariable long id,
                                            @RequestParam(defaultValue = "1") Integer page,
                                            @RequestParam(defaultValue = "5") Integer size,
                                            @RequestParam(required = false) Integer rating) {
        return Result.ok(internalQueryService.productReviews(id, page, size, rating));
    }
}
