package com.chx.saleswithagent.VO;

import lombok.Data;

/*
*点有用之后返回的最新状态
*前端拿它直接覆盖按钮上的数字和颜色，不用再查一次列表
 */
@Data
public class ReviewUsefulVO {
    private int usefulCount;   //这条评价最新的有用数
    private boolean useful;    //当前用户点完之后是不是「已点」
}
