package com.chx.saleswithagent.Controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;


/*
*
* 转接python的调用接口，用来连接python接口
 */
@RestController
@Slf4j
@RequestMapping("/internal")
public class InternalController {


    /*
    *搜索商品,让python方面来调用，用来给python数据
     */
    @PostMapping("/products/search")
    public void agentGetProducts(@RequestBody RequestBody req){

    }

}
