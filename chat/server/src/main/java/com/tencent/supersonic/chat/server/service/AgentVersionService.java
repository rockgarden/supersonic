package com.tencent.supersonic.chat.server.service;

import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.persistence.dataobject.AgentVersionDO;
import com.tencent.supersonic.common.pojo.User;

import java.util.List;
import java.util.Map;

public interface AgentVersionService {

    List<AgentVersionDO> listVersions(Integer agentId, User user);

    Map<String, Object> getVersionDetail(Integer agentId, Integer version, User user);

    AgentVersionDO saveDraft(Agent agent, Integer version, User user);

    void publish(Integer agentId, Integer version, User user);

    void rollback(Integer agentId, Integer version, User user);
}
