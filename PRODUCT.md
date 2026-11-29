# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

## Users

真实消费者，在桌面端或移动端浏览商品、搜索与筛选、查看详情、领取优惠券、管理购物车并完成结算，同时管理订单、收货地址和个人优惠券。

## Product Purpose

提供完整、顺畅的在线购物流程。成功标准是消费者能清楚理解商品与优惠信息，顺畅完成发现商品到提交订单的核心任务，并在不同设备上获得一致可用的体验。

## Positioning

差异化商业定位尚未确认；不得编造销量、服务、品质或物流方面的市场领先声明。

## Operating Context

响应式 Web 电商界面，需覆盖桌面和移动视口。现有后端商品接口不可用时会退回内置演示数据，保证页面可浏览。

## Capabilities and Constraints

- 保留商品列表、分类、搜索、排序、轮播、优惠券、限时商品、商品详情、规格选择、收藏、购物车、结算、订单、地址、登录与个人中心功能。
- 本轮必须保持 API、数据字段、路由和状态管理等接口与数据契约不变。
- 可以调整视觉样式、布局、导航与内容层级，但不得破坏核心业务流程。
- 技术栈为原生 HTML/CSS 与 Vue 3 全局构建，后端为 Spring Boot。

## Brand Commitments

产品名称为“拾光百货”。现有页脚明确标注演示站点，商品、评价与订单为模拟数据。

## Evidence on Hand

- 商品、分类、轮播、优惠券及评价演示数据：`src/main/resources/static/js/data.js`
- 商品接口与回退逻辑：`src/main/resources/static/js/app.js`、`src/main/resources/static/js/api.js`
- 页面与业务组件：`src/main/resources/static/js/components/`
- 接口说明：`docs/API-接口清单与后端开发指南.md`

## Product Principles

- 购物任务效率与信息清晰度优先于装饰。
- 价格、规格、库存、优惠与订单状态必须清楚可读。
- 桌面与移动端都保留完整功能，并采用适合各自输入方式的导航与操作。
- 表现层重构不得改变接口、数据契约和业务行为。

## Accessibility & Inclusion

界面需支持键盘焦点、清晰的操作反馈、足够的移动端触控区域，并尊重减少动态效果偏好。
