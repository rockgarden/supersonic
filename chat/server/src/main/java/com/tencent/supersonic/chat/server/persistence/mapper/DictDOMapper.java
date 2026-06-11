package com.tencent.supersonic.chat.server.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tencent.supersonic.chat.server.persistence.dataobject.AgentDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.DictDO;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface DictDOMapper extends BaseMapper<DictDO> {
}
