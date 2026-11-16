package com.tencent.supersonic.chat.server.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tencent.supersonic.chat.server.persistence.dataobject.AgentVersionDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AgentVersionMapper extends BaseMapper<AgentVersionDO> {

    @Select("SELECT * FROM s2_agent_version WHERE agent_id = #{agentId} AND version = #{version} FOR UPDATE")
    AgentVersionDO selectByAgentAndVersionForUpdate(@Param("agentId") Long agentId,
            @Param("version") Integer version);
}
