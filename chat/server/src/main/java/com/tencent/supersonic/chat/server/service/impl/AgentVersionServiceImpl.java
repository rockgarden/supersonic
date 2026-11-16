package com.tencent.supersonic.chat.server.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.persistence.dataobject.AgentDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.AgentVersionDO;
import com.tencent.supersonic.chat.server.persistence.mapper.AgentDOMapper;
import com.tencent.supersonic.chat.server.persistence.mapper.AgentVersionMapper;
import com.tencent.supersonic.chat.server.pojo.AgentVersionSnapshot;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.AgentVersionPermissionService;
import com.tencent.supersonic.chat.server.service.AgentVersionService;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.util.JsonUtil;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class AgentVersionServiceImpl implements AgentVersionService {

    private static final String DRAFT = "draft";
    private static final String ACTIVE = "active";
    private static final String ARCHIVED = "archived";

    @Autowired
    private AgentVersionMapper agentVersionMapper;

    @Autowired
    private AgentDOMapper agentDOMapper;

    @Autowired
    private AgentVersionPermissionService permissionService;

    @Autowired
    private AgentService agentService;

    @Override
    public List<AgentVersionDO> listVersions(Integer agentId, User user) {
        permissionService.requireAdmin(agentId, user);
        List<AgentVersionDO> versions = agentVersionMapper.selectList(
                new LambdaQueryWrapper<AgentVersionDO>().eq(AgentVersionDO::getAgentId, agentId)
                        .orderByDesc(AgentVersionDO::getVersion));
        versions.forEach(version -> version.setSnapshot(null));
        return versions;
    }

    @Override
    public Map<String, Object> getVersionDetail(Integer agentId, Integer version, User user) {
        validateVersionKey(agentId, version);
        permissionService.requireAdmin(agentId, user);
        AgentVersionDO selected = getVersion(agentId, version, false);
        AgentVersionDO active = agentVersionMapper.selectOne(
                new LambdaQueryWrapper<AgentVersionDO>().eq(AgentVersionDO::getAgentId, agentId)
                        .eq(AgentVersionDO::getStatus, ACTIVE));
        AgentVersionSnapshot selectedSnapshot = readSnapshot(selected);
        AgentVersionSnapshot activeSnapshot = active == null ? null : readSnapshot(active);
        Map<String, Object> selectedValues = snapshotValues(selectedSnapshot);
        Map<String, Object> activeValues =
                activeSnapshot == null ? new LinkedHashMap<>() : snapshotValues(activeSnapshot);
        Map<String, Object> diff = new LinkedHashMap<>();
        for (String key : selectedValues.keySet()) {
            if (!Objects.equals(selectedValues.get(key), activeValues.get(key))) {
                Map<String, Object> change = new LinkedHashMap<>();
                change.put("active", activeValues.get(key));
                change.put("version", selectedValues.get(key));
                diff.put(key, change);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("version", selected);
        result.put("snapshot", selectedSnapshot);
        result.put("diff", diff);
        return result;
    }

    @Override
    @Transactional
    public AgentVersionDO saveDraft(Agent agent, Integer version, User user) {
        if (agent == null || agent.getId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Agent id is required");
        }
        if (!StringUtils.hasText(agent.getName())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Agent name is required");
        }
        permissionService.requireAdmin(agent.getId(), user);
        if (agentDOMapper.selectByIdForUpdate(agent.getId()) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Agent not found");
        }
        if (version != null && version < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Version must be positive");
        }
        int targetVersion = version == null ? nextVersion(agent.getId()) : version;
        AgentVersionDO existing = agentVersionMapper.selectOne(
                new LambdaQueryWrapper<AgentVersionDO>()
                        .eq(AgentVersionDO::getAgentId, agent.getId())
                        .eq(AgentVersionDO::getVersion, targetVersion));
        if (existing != null && !DRAFT.equals(existing.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Version already published; save as a new version");
        }
        AgentVersionSnapshot snapshot = new AgentVersionSnapshot();
        BeanUtils.copyProperties(agent, snapshot);
        Date now = new Date();
        if (existing == null) {
            AgentVersionDO active = getActiveVersion(agent.getId());
            if (isSameContent(snapshot, active == null ? null : readSnapshot(active))) {
                return active;
            }
            existing = new AgentVersionDO();
            existing.setAgentId(agent.getId().longValue());
            existing.setVersion(targetVersion);
            existing.setStatus(DRAFT);
            existing.setCreatedBy(user.getName());
            existing.setCreatedAt(now);
            existing.setSnapshot(JsonUtil.toString(snapshot));
            try {
                agentVersionMapper.insert(existing);
            } catch (DuplicateKeyException e) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Version already exists; save as a new version", e);
            }
        } else {
            existing.setSnapshot(JsonUtil.toString(snapshot));
            agentVersionMapper.updateById(existing);
        }
        return existing;
    }

    @Override
    @Transactional
    public void publish(Integer agentId, Integer version, User user) {
        publishVersion(agentId, version, user, false);
    }

    @Override
    @Transactional
    public void rollback(Integer agentId, Integer version, User user) {
        publishVersion(agentId, version, user, true);
    }

    private void publishVersion(Integer agentId, Integer version, User user, boolean rollback) {
        validateVersionKey(agentId, version);
        permissionService.requireAdmin(agentId, user);
        AgentDO currentAgent = agentDOMapper.selectByIdForUpdate(agentId);
        if (currentAgent == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Agent not found");
        }
        AgentVersionDO target = getVersion(agentId, version, true);
        if (rollback && DRAFT.equals(target.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Draft versions cannot be rolled back");
        }
        if (ACTIVE.equals(target.getStatus())) {
            return;
        }
        if (!rollback && isSameContent(readSnapshot(target),
                activeSnapshot(agentId))) {
            return;
        }
        if (!DRAFT.equals(target.getStatus()) && !ARCHIVED.equals(target.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Agent version state is invalid");
        }
        AgentVersionSnapshot snapshot = readSnapshot(target);
        UpdateWrapper<AgentDO> update = new UpdateWrapper<>();
        update.eq("id", agentId).set("name", snapshot.getName())
                .set("description", snapshot.getDescription()).set("status", snapshot.getStatus())
                .set("tool_config", snapshot.getToolConfig())
                .set("visual_config", JsonUtil.toString(snapshot.getVisualConfig()))
                .set("enable_search", snapshot.getEnableSearch())
                .set("enable_feedback", snapshot.getEnableFeedback())
                .set("updated_by", user.getName()).set("updated_at", new Date());
        agentDOMapper.update(null, update);

        agentVersionMapper.update(null,
                new UpdateWrapper<AgentVersionDO>().eq("agent_id", agentId)
                        .eq("status", ACTIVE).ne("version", version)
                        .set("status", ARCHIVED));
        target.setStatus(ACTIVE);
        agentVersionMapper.updateById(target);
        agentService.refreshAgentExamples(agentId);
    }

    private int nextVersion(Integer agentId) {
        List<AgentVersionDO> versions = agentVersionMapper.selectList(
                new LambdaQueryWrapper<AgentVersionDO>().eq(AgentVersionDO::getAgentId, agentId));
        return versions.stream().map(AgentVersionDO::getVersion).filter(Objects::nonNull)
                .max(Integer::compareTo).orElse(0) + 1;
    }

    private AgentVersionDO getActiveVersion(Integer agentId) {
        return agentVersionMapper.selectOne(new LambdaQueryWrapper<AgentVersionDO>()
                .eq(AgentVersionDO::getAgentId, agentId)
                .eq(AgentVersionDO::getStatus, ACTIVE));
    }

    private AgentVersionSnapshot activeSnapshot(Integer agentId) {
        AgentVersionDO active = getActiveVersion(agentId);
        return active == null ? null : readSnapshot(active);
    }

    private boolean isSameContent(AgentVersionSnapshot a, AgentVersionSnapshot b) {
        return a != null && b != null && snapshotValues(a).equals(snapshotValues(b));
    }

    private AgentVersionDO getVersion(Integer agentId, Integer version, boolean forUpdate) {
        AgentVersionDO result = forUpdate
                ? agentVersionMapper.selectByAgentAndVersionForUpdate(agentId.longValue(), version)
                : agentVersionMapper.selectOne(
                        new LambdaQueryWrapper<AgentVersionDO>()
                                .eq(AgentVersionDO::getAgentId, agentId)
                                .eq(AgentVersionDO::getVersion, version));
        if (result == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Agent version not found");
        }
        return result;
    }

    private AgentVersionSnapshot readSnapshot(AgentVersionDO version) {
        AgentVersionSnapshot snapshot =
                JsonUtil.toObject(version.getSnapshot(), AgentVersionSnapshot.class);
        if (snapshot == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Agent version snapshot is invalid");
        }
        return snapshot;
    }

    private Map<String, Object> snapshotValues(AgentVersionSnapshot snapshot) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("name", snapshot.getName());
        values.put("description", snapshot.getDescription());
        values.put("status", snapshot.getStatus());
        values.put("toolConfig", snapshot.getToolConfig());
        values.put("visualConfig", snapshot.getVisualConfig());
        values.put("enableSearch", snapshot.getEnableSearch());
        values.put("enableFeedback", snapshot.getEnableFeedback());
        return values;
    }

    private void validateVersionKey(Integer agentId, Integer version) {
        if (agentId == null || agentId < 1 || version == null || version < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Agent id and positive version are required");
        }
    }
}
