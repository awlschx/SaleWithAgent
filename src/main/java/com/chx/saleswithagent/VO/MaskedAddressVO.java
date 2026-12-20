package com.chx.saleswithagent.VO;

import lombok.Data;

/*
*脱敏后的收货地址（订单详情 addressSnapshot 用）
*不包含 phone 明文，也不暴露地址 id / 默认标记
 */
@Data
public class MaskedAddressVO {
    private String name;
    private String phoneMasked;
    private String region;
    private String detail;
}
