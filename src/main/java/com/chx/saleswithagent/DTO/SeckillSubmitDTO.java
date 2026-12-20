package com.chx.saleswithagent.DTO;

import lombok.Data;

/**
 * 秒杀提交请求体。
 */
@Data
public class SeckillSubmitDTO {

    /** 收货地址 id：提交前校验归属，落单时做地址快照 */
    private Long addressId;
}
