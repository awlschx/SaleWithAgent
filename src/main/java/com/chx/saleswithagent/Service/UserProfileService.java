package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.UserProfilePreferenceRequest;
import com.chx.saleswithagent.Outbox.OutboxEvent;
import com.chx.saleswithagent.VO.UserProfileVO;

public interface UserProfileService {

    /** 读取当前用户有效画像（显式偏好 + 未过期推断标签）。 */
    UserProfileVO getProfile(long userId);

    /**
     * 写入用户显式偏好候选（Java 校验白名单/证据、合并单值属性、幂等证据落库）。
     * 返回最新画像快照。
     */
    UserProfileVO recordExplicitPreferences(long userId, UserProfilePreferenceRequest request);

    /** 用户清除画像主数据与行为统计（保留业务源数据）。 */
    boolean clearProfile(long userId);

    /** 行为事件消费者调用：累计行为日统计并重算推断标签（需在消费者事务内执行）。 */
    void applyBehaviorEvent(OutboxEvent event);
}
