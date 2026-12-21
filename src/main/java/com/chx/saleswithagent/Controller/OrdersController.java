package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.OrdersDTO;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.CouponsService;
import com.chx.saleswithagent.Service.OrdersService;
import com.chx.saleswithagent.Service.SeckillPaymentService;
import com.chx.saleswithagent.VO.SeckillPaymentCallbackVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

@Slf4j
@RestController
@RequestMapping("/api/orders")
public class OrdersController {


    @Resource
    private OrdersService ordersService;

    @Resource
    private CouponsService couponsService;

    @Resource
    private SeckillPaymentService seckillPaymentService;

    /*
    *页面加载时获取订单
    *
     */
    @GetMapping
    public Result getOrders(@RequestParam(defaultValue = "all") String status){
        Long userId = UserContext.getUserId();
        return Result.ok(ordersService.getOrders(userId,status));
    }
    /*
    *预结算：只算金额，不落库、不核销优惠券
     */
    @PostMapping("/preview")
    public Result previewOrders(@RequestBody OrdersDTO ordersDTO){
        log.info("预结算订单");
        Long userId = UserContext.getUserId();
        return Result.ok(ordersService.previewOrders(ordersDTO, userId));
    }

    /*
    *提交订单
    *前端每次结算生成一个 Idempotency-Key 并在重试时复用；同一用户同一键只会落一张订单
     */
    @PostMapping
    public Result addOrders(@RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                            @RequestBody OrdersDTO ordersDTO){
        log.info("添加订单");
        log.info(ordersDTO.toString());
        Long userId = UserContext.getUserId();
        return Result.ok(ordersService.addOrders(ordersDTO,userId,idempotencyKey));
    }

    /*
    *取消订单
    *
     */
    @PostMapping("/{orderNo}/cancel")
    public Result cancelOrders(@PathVariable String orderNo){
        Long userId = UserContext.getUserId();
        return Result.ok(ordersService.cancelOrders(orderNo, userId));
    }
    /*
    * 用户确认支付（秒杀模拟支付，不接真实支付渠道）：
    * 点击即视为支付成功并完成“待支付 -> 待发货”、销量入账、Outbox 支付事件。
     */
    @PostMapping("/{orderNo}/pay")
    public Result<SeckillPaymentCallbackVO> mockPay(@PathVariable String orderNo){
        long userId = UserContext.requireUserId();
        return Result.ok(seckillPaymentService.mockPay(orderNo, userId));
    }

    /*
    *模拟发货
    *
     */
    @PostMapping("/{orderNo}/ship")
    public Result shipOrders(@PathVariable String orderNo){

        return Result.ok(ordersService.shipOrders(orderNo));
    }

    /*
    *确认收货
    *
    *
     */
    @PostMapping("/{orderNo}/receive")
    public Result receiveOrders(@PathVariable String orderNo){
        Long userId = UserContext.getUserId();
        return Result.ok(ordersService.receiveOrders(orderNo, userId));
    }

    /*
    *订单详情（带明细），只能看自己的订单
     */
    @GetMapping("/{orderNo}")
    public Result orderDetail(@PathVariable String orderNo){
        Long userId = UserContext.getUserId();
        return Result.ok(ordersService.getOrderDetail(orderNo,userId));
    }
}
