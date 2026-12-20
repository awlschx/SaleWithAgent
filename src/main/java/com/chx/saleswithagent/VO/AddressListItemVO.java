package com.chx.saleswithagent.VO;

import lombok.Data;

/*
*内部收货地址项：phone 不出现在响应中，只返回脱敏后的 phoneMasked
 */
@Data
public class AddressListItemVO {
    private Long id;
    private String name;
    private String phoneMasked;
    private String region;
    private String detail;
    private Boolean isDefault;
}
