package com.chx.saleswithagent.Agent;


import com.chx.saleswithagent.Agent.AgentService.ProductSearchService;
import com.chx.saleswithagent.DTO.Slot;
import com.chx.saleswithagent.Service.ProductsService;
import jakarta.annotation.Resource;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.BigInteger;

@Slf4j
@Component
@Data
public class LeadingTools {
    @Resource
    private ProductSearchService productSearchService;

    @Tool(description = """
            按用户的描述搜索商品。用户提到预算、类目、场景时把它填进对应参数；没提到就留空，不要猜，query 要把用户的话改写成一句独立的商品描述：
                  - 去掉"我想买""帮我看看"这类口语
                  - 把代词补全（"那个""便宜点的"要结合上文补成完整意思）
                  - 价格、数量不要写进 query，用 priceMax 参数表达""")
    public String searchProducts(
            @ToolParam(description = "改写后的商品检索语句，如 适合跑步时佩戴的运动耳机") String query,
            @ToolParam(description = "类目，只能是：数码 / 服饰 / 家居 / 美妆 / 运动 / 咖啡。不确定就留空") String category,
            @ToolParam(description = "预算上限，单位元。用户说'300以内'就传 300,用户明确说了数字才填；",required = false) BigDecimal priceMax,
            @ToolParam(description = "使用场景，如 跑步、通勤、送礼") String scene
    ){
        Slot slot = new Slot();
        slot.setCategory(category);
        slot.setPriceMax(priceMax);
        slot.setScene(scene);
        log.info("slot{}",slot.toString());
        return productSearchService.doSearch(query,slot);
    }


}
