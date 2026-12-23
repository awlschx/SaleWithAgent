package com.chx.saleswithagent.Service.Impl;


import com.chx.saleswithagent.DTO.ProductQueryDTO;
import com.chx.saleswithagent.Repository.ProductsRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Search.CatalogProductSearchService;
import com.chx.saleswithagent.Service.ProductsService;
import com.chx.saleswithagent.VO.ProductsVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@Service
@Slf4j
public class ProductsServiceImpl implements ProductsService {
    //注入repository
    private final ProductsRepository productsRepository;
    private final CatalogProductSearchService productSearchService;

    public ProductsServiceImpl(ProductsRepository productsRepository, CatalogProductSearchService productSearchService) {
        this.productsRepository = productsRepository;
        this.productSearchService = productSearchService;
    }

    @Override
    public List<ProductsVO> ListProducts() {
        return productsRepository.ListProducts();
    }

    @Override
    public PageResult<ProductsVO> pageProduct(ProductQueryDTO productQueryDTO) {
        return productSearchService.search(productQueryDTO);
    }

    @Override
    public PageResult<ProductsVO> flashProducts(ProductQueryDTO productQueryDTO) {
        return productsRepository.flashProducts(productQueryDTO);
    }

    @Override
    public ProductsVO  getProduct(long id) {
        return productsRepository.getProduct(id);
    }

    public record ProductDetail(int id, String name, List<String> spec, String category
            , BigDecimal price,int sales,int stock){
//        String toLine(){
//            return id+"|"+name+"规格|"+spec+"类别|"+category+"价格|"+price+"销量|"+sales+"库存|"+stock;
//        }
    }
    @Override
    public List<Map<String, Object>> getCategories() {
        return productsRepository.getCategories();
    }

    @Override
    public List<String> getProductSpecs(long id) {
        return productsRepository.getProductSpecs(id);
    }
}
