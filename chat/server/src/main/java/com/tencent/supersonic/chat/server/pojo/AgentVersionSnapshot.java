package com.tencent.supersonic.chat.server.pojo;

import com.tencent.supersonic.chat.server.agent.VisualConfig;
import lombok.Data;

@Data
public class AgentVersionSnapshot {

    private String name;

    private String description;

    private Integer status;

    private String toolConfig;

    private VisualConfig visualConfig;

    private Integer enableSearch;

    private Integer enableFeedback;
}
