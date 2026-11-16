package com.tencent.supersonic.chat.server.service.impl;

import com.tencent.supersonic.auth.api.authentication.service.UserService;
import com.tencent.supersonic.chat.server.persistence.dataobject.AgentDO;
import com.tencent.supersonic.chat.server.persistence.mapper.AgentDOMapper;
import com.tencent.supersonic.chat.server.service.AgentVersionPermissionService;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.util.JsonUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

@Service
public class AgentVersionPermissionServiceImpl implements AgentVersionPermissionService {

    @Autowired
    private AgentDOMapper agentDOMapper;

    @Autowired
    private UserService userService;

    @Override
    public void requireAdmin(Integer agentId, User user) {
        AgentDO agent = agentDOMapper.selectById(agentId);
        if (agent == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Agent not found");
        }
        if (user == null || !StringUtils.hasText(user.getName())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Agent admin permission required");
        }
        if (user.isSuperAdmin() || user.getName().equals(agent.getCreatedBy())) {
            return;
        }
        List<String> admins = JsonUtil.toList(agent.getAdmin(), String.class);
        if (!CollectionUtils.isEmpty(admins) && admins.contains(user.getName())) {
            return;
        }
        List<String> adminOrgs = JsonUtil.toList(agent.getAdminOrg(), String.class);
        if (!CollectionUtils.isEmpty(adminOrgs)) {
            Set<String> userOrgIds = userService.getUserAllOrgId(user.getName());
            if (!CollectionUtils.isEmpty(userOrgIds)
                    && userOrgIds.stream().anyMatch(adminOrgs::contains)) {
                return;
            }
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Agent admin permission required");
    }
}
