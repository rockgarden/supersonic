package com.tencent.supersonic.chat.server.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatAppConfigDO;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface ChatAppConfigMapper extends BaseMapper<ChatAppConfigDO> {
}
