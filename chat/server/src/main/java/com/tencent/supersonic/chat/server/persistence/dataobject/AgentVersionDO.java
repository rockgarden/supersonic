package com.tencent.supersonic.chat.server.persistence.dataobject;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("s2_agent_version")
public class AgentVersionDO {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long agentId;

    private Integer version;

    private String status;

    private String snapshot;

    private String createdBy;

    private Date createdAt;
}
