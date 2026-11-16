package com.tencent.supersonic.chat.server.service;

import com.tencent.supersonic.common.pojo.User;

public interface AgentVersionPermissionService {

    void requireAdmin(Integer agentId, User user);
}
