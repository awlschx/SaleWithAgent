package com.chx.saleswithagent.Agent;


import com.chx.saleswithagent.Service.ProductsService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class LeadingTools {
    @Resource
    private ProductsService productsService;

    @Tool("")
    public
}
