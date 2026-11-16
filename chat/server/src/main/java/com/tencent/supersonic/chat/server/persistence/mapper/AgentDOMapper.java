package com.tencent.supersonic.chat.server.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tencent.supersonic.chat.server.persistence.dataobject.AgentDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AgentDOMapper extends BaseMapper<AgentDO> {

    @Select("SELECT * FROM s2_agent WHERE id = #{id} FOR UPDATE")
    AgentDO selectByIdForUpdate(@Param("id") Integer id);
}
