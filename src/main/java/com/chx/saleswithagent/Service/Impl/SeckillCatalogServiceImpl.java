package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Repository.SeckillCatalogRepository;
import com.chx.saleswithagent.Repository.SeckillRedisRepository;
import com.chx.saleswithagent.Service.SeckillCatalogService;
import com.chx.saleswithagent.VO.SeckillActivityProductVO;
import com.chx.saleswithagent.VO.SeckillActivityVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import com.chx.saleswithagent.Service.SeckillAdmissionService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户端秒杀活动展示：DB 目录 + Redis 活动池库存（best-effort）。
 * 库存只是展示，真正的库存/资格判定仍由受理 Lua 与数据库完成。
 */
@Service
@Slf4j
public class SeckillCatalogServiceImpl implements SeckillCatalogService {

    @Resource
    private SeckillCatalogRepository catalogRepository;

    @Resource
    private SeckillRedisRepository seckillRedisRepository;

    @Resource
    private SeckillAdmissionService admissionService;

    @Override
    public List<SeckillActivityVO> listOpenActivities() {
        List<SeckillCatalogRepository.CatalogRow> rows = catalogRepository.listOpenActivityProductRows();
        Map<Long, SeckillActivityVO> activities = new LinkedHashMap<>();
        boolean redisReadable = true;
        for (SeckillCatalogRepository.CatalogRow row : rows) {
            SeckillActivityVO activity = activities.computeIfAbsent(row.activityId(), id -> {
                SeckillActivityVO vo = new SeckillActivityVO();
                vo.setId(row.activityId());
                vo.setName(row.activityName());
                vo.setStartAt(row.startAt());
                vo.setEndAt(row.endAt());
                vo.setStatus(row.status());
                vo.setFrozen(row.frozen());
                vo.setAdmissionEnabled(admissionService.isAdmissionEnabled());
                vo.setProducts(new ArrayList<>());
                return vo;
            });
            SeckillActivityProductVO product = new SeckillActivityProductVO();
            product.setProductId(row.productId());
            product.setProductName(row.productName());
            product.setSpec(row.spec());
            product.setCategory(row.category());
            product.setHue(row.hue());
            product.setAvatar(row.avatar());
            product.setSeckillPrice(row.seckillPrice());
            product.setOriginalPrice(row.originalPrice());
            product.setPerUserLimit(row.perUserLimit());
            if (redisReadable) {
                try {
                    String raw = seckillRedisRepository.getPoolStock(row.activityId(), row.productId());
                    product.setPoolStock(raw == null ? null : Integer.valueOf(raw));
                } catch (Exception e) {
                    // Redis 故障时本页后续商品不再重复等待连接超时；库存展示为空，提交仍以服务端受理为准
                    redisReadable = false;
                    product.setPoolStock(null);
                    log.warn("读取秒杀活动池库存失败，本页库存展示降级为空 activityId={} error={}",
                            row.activityId(), e.toString());
                }
            }
            activity.getProducts().add(product);
        }
        return new ArrayList<>(activities.values());
    }
}
