package com.chx.saleswithagent.Agent.AgentService;

import com.chx.saleswithagent.DTO.OrdersDTO;
import com.chx.saleswithagent.DTO.ReviewQueryDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.AddressService;
import com.chx.saleswithagent.Service.CartService;
import com.chx.saleswithagent.Service.CouponsService;
import com.chx.saleswithagent.Service.FavoriteService;
import com.chx.saleswithagent.Service.OrdersService;
import com.chx.saleswithagent.Service.ReviewsService;
import com.chx.saleswithagent.Utils.PhoneMaskUtil;
import com.chx.saleswithagent.VO.AddressListItemVO;
import com.chx.saleswithagent.VO.AddressVO;
import com.chx.saleswithagent.VO.CartVO;
import com.chx.saleswithagent.VO.CouponsTemplateVO;
import com.chx.saleswithagent.VO.FavoriteProductVO;
import com.chx.saleswithagent.VO.MaskedAddressVO;
import com.chx.saleswithagent.VO.OrderDetailVO;
import com.chx.saleswithagent.VO.OrderListItemVO;
import com.chx.saleswithagent.VO.OrderPreviewVO;
import com.chx.saleswithagent.VO.OrdersVO;
import com.chx.saleswithagent.VO.ProductsVO;
import com.chx.saleswithagent.VO.ReviewItemVO;
import com.chx.saleswithagent.VO.ReviewVO;
import com.chx.saleswithagent.VO.UserCouponsVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;

/*
*Python 客服工具调用的查询编排层：
*1. 复用现有 Service（OrdersService / CouponsService / CartService / FavoriteService / AddressService / ReviewsService），不复制业务规则；
*2. 做内部接口的裁剪与脱敏：订单列表不返回 addressSnapshot，订单详情/地址列表的手机号统一脱敏；
*3. 分页参数在这里兜底：订单 size 最大 20，评价 size 最大 10。
 */
@Service
@Slf4j
public class InternalQueryService {

    private static final int DEFAULT_ORDER_PAGE_SIZE = 5;
    private static final int MAX_ORDER_PAGE_SIZE = 20;
    private static final int DEFAULT_REVIEW_PAGE_SIZE = 5;
    private static final int MAX_REVIEW_PAGE_SIZE = 10;

    private final OrdersService ordersService;
    private final CouponsService couponsService;
    private final CartService cartService;
    private final FavoriteService favoriteService;
    private final AddressService addressService;
    private final ReviewsService reviewsService;

    public InternalQueryService(OrdersService ordersService,
                                CouponsService couponsService,
                                CartService cartService,
                                FavoriteService favoriteService,
                                AddressService addressService,
                                ReviewsService reviewsService) {
        this.ordersService = ordersService;
        this.couponsService = couponsService;
        this.cartService = cartService;
        this.favoriteService = favoriteService;
        this.addressService = addressService;
        this.reviewsService = reviewsService;
    }

    /*
    *我的订单列表：复用 getOrders(userId, status)，在内存中做分页（单用户订单量有限，避免改现有查询签名）
     */
    @Transactional(readOnly = true)
    public PageResult<OrderListItemVO> listOrders(Long userId, String status, Integer page, Integer size) {
        int safePage = (page == null || page < 1) ? 1 : page;
        int safeSize = (size == null || size < 1)
                ? DEFAULT_ORDER_PAGE_SIZE
                : Math.min(size, MAX_ORDER_PAGE_SIZE);
        String safeStatus = (status == null || status.isBlank()) ? "all" : status.trim();

        List<OrdersVO> orders = ordersService.getOrders(userId, safeStatus);
        long total = orders.size();
        long offset = (long) (safePage - 1) * safeSize;
        List<OrderListItemVO> items;
        if (offset >= total) {
            items = List.of();
        } else {
            int from = (int) offset;
            int to = (int) Math.min(offset + safeSize, total);
            items = orders.subList(from, to).stream()
                    .map(this::toOrderListItem)
                    .toList();
        }
        return PageResult.of(items, total, safePage, safeSize);
    }

    /*
    *订单详情：复用 getOrderDetail(orderNo, userId) 的归属校验，异常由 GlobalExceptionHandler 转成 ORDER_NOT_FOUND(40006)
     */
    @Transactional(readOnly = true)
    public OrderDetailVO getOrderDetail(Long userId, String orderNo) {
        OrdersVO order = ordersService.getOrderDetail(orderNo, userId);
        OrderDetailVO vo = new OrderDetailVO();
        BeanUtils.copyProperties(order, vo);
        vo.setItems(order.getItems() == null ? List.of() : order.getItems());
        vo.setAddressSnapshot(toMaskedAddress(order.getAddressSnapshot()));
        return vo;
    }

    /*
    *订单试算：直接委托 OrdersService.previewOrders（readOnly 事务，不落库、不核销）
     */
    @Transactional(readOnly = true)
    public OrderPreviewVO previewOrder(OrdersDTO ordersDTO, Long userId) {
        return ordersService.previewOrders(ordersDTO, userId);
    }

    /*
    *我的优惠券：status=ok/dead/all 的过滤规则留在 CouponsRepository，这里只做参数归一
     */
    @Transactional(readOnly = true)
    public List<UserCouponsVO> myCoupons(Long userId, String status) {
        String safeStatus = (status == null || status.isBlank())
                ? "all"
                : status.trim().toLowerCase(Locale.ROOT);
        return couponsService.mineCoupons(userId, safeStatus);
    }

    /*
    *可领取的优惠券模板
     */
    @Transactional(readOnly = true)
    public List<CouponsTemplateVO> availableCoupons() {
        return couponsService.listCoupons();
    }

    /*
    *购物车
     */
    @Transactional(readOnly = true)
    public CartVO cart(Long userId) {
        return cartService.buildCart(userId);
    }

    /*
    *我的收藏：只暴露裁剪字段，不带图片/秒杀等客服不需要的数据
     */
    @Transactional(readOnly = true)
    public List<FavoriteProductVO> favorites(Long userId) {
        List<ProductsVO> products = favoriteService.getFavoriteProducts(userId);
        return products.stream().map(product -> {
            FavoriteProductVO vo = new FavoriteProductVO();
            BeanUtils.copyProperties(product, vo);
            return vo;
        }).toList();
    }

    /*
    *收货地址：phone 不出现在响应里，只返回 phoneMasked
     */
    @Transactional(readOnly = true)
    public List<AddressListItemVO> addresses(Long userId) {
        List<AddressVO> addresses = addressService.getAddress(userId);
        return addresses.stream().map(address -> {
            AddressListItemVO vo = new AddressListItemVO();
            vo.setId(address.getId());
            vo.setName(address.getName());
            vo.setPhoneMasked(PhoneMaskUtil.mask(address.getPhone()));
            vo.setRegion(address.getRegion());
            vo.setDetail(address.getDetail());
            vo.setIsDefault(address.getIsDefault());
            return vo;
        }).toList();
    }

    /*
    *商品评价列表：复用 ReviewsService.getProductReviews，裁掉 userName/avatar 等 PII，size 上限 10
     */
    @Transactional(readOnly = true)
    public PageResult<ReviewItemVO> productReviews(long productId, Integer page, Integer size, Integer rating) {
        int safePage = (page == null || page < 1) ? 1 : page;
        int safeSize = (size == null || size < 1)
                ? DEFAULT_REVIEW_PAGE_SIZE
                : Math.min(size, MAX_REVIEW_PAGE_SIZE);
        ReviewQueryDTO query = new ReviewQueryDTO();
        query.setPage(safePage);
        query.setSize(safeSize);
        if (rating != null) {
            query.setRating(rating);
        }
        PageResult<ReviewVO> result = reviewsService.getProductReviews(productId, query);
        List<ReviewItemVO> items = result.getItems() == null
                ? List.of()
                : result.getItems().stream().map(this::toReviewItem).toList();
        return PageResult.of(items, result.getTotal(), result.getPage(), result.getSize());
    }

    private OrderListItemVO toOrderListItem(OrdersVO order) {
        OrderListItemVO vo = new OrderListItemVO();
        BeanUtils.copyProperties(order, vo);
        vo.setItems(order.getItems() == null ? List.of() : order.getItems());
        return vo;
    }

    private MaskedAddressVO toMaskedAddress(AddressVO address) {
        if (address == null) {
            return null;
        }
        MaskedAddressVO vo = new MaskedAddressVO();
        vo.setName(address.getName());
        vo.setPhoneMasked(PhoneMaskUtil.mask(address.getPhone()));
        vo.setRegion(address.getRegion());
        vo.setDetail(address.getDetail());
        return vo;
    }

    private ReviewItemVO toReviewItem(ReviewVO review) {
        ReviewItemVO vo = new ReviewItemVO();
        vo.setId(review.getId());
        vo.setProductId(review.getProductId());
        vo.setRating(review.getRating());
        vo.setContent(review.getContent());
        vo.setSpec(review.getSpec());
        vo.setUsefulCount(review.getUsefulCount());
        vo.setUpdateTime(review.getUpdateTime());
        // 现有 reviews 表/查询没有图片字段，统一返回空列表，保证契约字段稳定
        vo.setImages(review.getImages() == null ? List.of() : review.getImages());
        return vo;
    }
}
