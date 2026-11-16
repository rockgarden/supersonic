package com.tencent.supersonic.chat.server.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.persistence.dataobject.AgentDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.AgentVersionDO;
import com.tencent.supersonic.chat.server.persistence.mapper.AgentDOMapper;
import com.tencent.supersonic.chat.server.persistence.mapper.AgentVersionMapper;
import com.tencent.supersonic.chat.server.pojo.AgentVersionSnapshot;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.AgentVersionPermissionService;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.util.JsonUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

public class AgentVersionServiceImplTest {

    private final AgentVersionMapper versionMapper = Mockito.mock(AgentVersionMapper.class);
    private final AgentDOMapper agentMapper = Mockito.mock(AgentDOMapper.class);
    private final AgentVersionPermissionService permissionService =
            Mockito.mock(AgentVersionPermissionService.class);
    private final AgentService agentService = Mockito.mock(AgentService.class);
    private final AgentVersionServiceImpl service = new AgentVersionServiceImpl();
    private final User user = new User();

    @BeforeEach
    public void setUp() throws Exception {
        inject("agentVersionMapper", versionMapper);
        inject("agentDOMapper", agentMapper);
        inject("permissionService", permissionService);
        inject("agentService", agentService);
        user.setName("editor");
        doNothing().when(permissionService).requireAdmin(7, user);
        when(agentMapper.selectByIdForUpdate(7)).thenReturn(new AgentDO());
    }

    @Test
    public void saveDraftStoresOnlyVersionedAgentFields() {
        when(versionMapper.selectOne(any())).thenReturn(null);
        Agent agent = new Agent();
        agent.setId(7);
        agent.setName("sales");
        agent.setDescription("sales assistant");
        agent.setToolConfig("{\"tools\":[]}");
        agent.setAdmins(Collections.singletonList("admin"));
        agent.setExamples(Collections.singletonList("example"));
        agent.setChatAppConfig(Collections.emptyMap());

        service.saveDraft(agent, 1, user);

        ArgumentCaptor<AgentVersionDO> saved = ArgumentCaptor.forClass(AgentVersionDO.class);
        verify(versionMapper).insert(saved.capture());
        Map<String, Object> snapshot =
                JsonUtil.toMap(saved.getValue().getSnapshot(), String.class, Object.class);
        assertEquals(7L, saved.getValue().getAgentId().longValue());
        assertEquals(Integer.valueOf(1), saved.getValue().getVersion());
        assertEquals("draft", saved.getValue().getStatus());
        assertTrue(snapshot.containsKey("toolConfig"));
        assertFalse(snapshot.containsKey("admins"));
        assertFalse(snapshot.containsKey("examples"));
        assertFalse(snapshot.containsKey("chatAppConfig"));
        verify(agentMapper).selectByIdForUpdate(7);
        verify(agentMapper, never()).update(any(), any());
    }

    @Test
    public void saveDraftCannotOverwritePublishedVersion() {
        AgentVersionDO published = new AgentVersionDO();
        published.setStatus("active");
        when(versionMapper.selectOne(any())).thenReturn(published);
        Agent agent = new Agent();
        agent.setId(7);
        agent.setName("sales");

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> service.saveDraft(agent, 1, user));
        assertEquals(HttpStatus.CONFLICT, exception.getStatusCode());
        verify(versionMapper, never()).insert(Mockito.<AgentVersionDO>any());
        verify(versionMapper, never()).updateById(Mockito.<AgentVersionDO>any());
    }

    @Test
    public void saveDraftSkipsInsertWhenContentMatchesActive() {
        AgentVersionSnapshot activeContent = new AgentVersionSnapshot();
        activeContent.setName("sales");
        activeContent.setDescription("sales assistant");
        activeContent.setStatus(1);
        activeContent.setToolConfig("{\"tools\":[]}");
        activeContent.setEnableSearch(1);
        activeContent.setEnableFeedback(0);
        AgentVersionDO active = new AgentVersionDO();
        active.setAgentId(7L);
        active.setVersion(1);
        active.setStatus("active");
        active.setSnapshot(JsonUtil.toString(activeContent));
        when(versionMapper.selectOne(any())).thenReturn(null).thenReturn(active);

        Agent agent = new Agent();
        agent.setId(7);
        agent.setName("sales");
        agent.setDescription("sales assistant");
        agent.setToolConfig("{\"tools\":[]}");

        AgentVersionDO result = service.saveDraft(agent, 1, user);

        assertEquals("active", result.getStatus());
        verify(versionMapper, never()).insert(Mockito.<AgentVersionDO>any());
        verify(versionMapper, never()).updateById(Mockito.<AgentVersionDO>any());
    }

    @Test
    public void saveDraftInsertsWhenContentDiffersFromActive() {
        AgentVersionDO active = new AgentVersionDO();
        active.setAgentId(7L);
        active.setVersion(1);
        active.setStatus("active");
        active.setSnapshot("{\"name\":\"sales\",\"description\":\"old\",\"status\":1,"
                + "\"toolConfig\":\"{}\",\"enableSearch\":1,\"enableFeedback\":0}");
        when(versionMapper.selectOne(any())).thenReturn(null).thenReturn(active);

        Agent agent = new Agent();
        agent.setId(7);
        agent.setName("sales");
        agent.setDescription("new");

        AgentVersionDO result = service.saveDraft(agent, 1, user);

        assertEquals("draft", result.getStatus());
        verify(versionMapper).insert(Mockito.<AgentVersionDO>any());
    }

    @Test
    public void publishSkipsUpdateWhenContentMatchesActive() {
        AgentVersionSnapshot snapshot = new AgentVersionSnapshot();
        snapshot.setName("sales");
        snapshot.setDescription("new");
        snapshot.setStatus(1);
        snapshot.setToolConfig("{}");
        snapshot.setEnableSearch(1);
        snapshot.setEnableFeedback(0);
        AgentVersionDO active = new AgentVersionDO();
        active.setAgentId(7L);
        active.setVersion(1);
        active.setStatus("active");
        active.setSnapshot(JsonUtil.toString(snapshot));
        when(versionMapper.selectOne(any())).thenReturn(active);
        AgentVersionDO target = new AgentVersionDO();
        target.setId(11L);
        target.setAgentId(7L);
        target.setVersion(2);
        target.setStatus("draft");
        target.setSnapshot(JsonUtil.toString(snapshot));
        when(versionMapper.selectByAgentAndVersionForUpdate(7L, 2)).thenReturn(target);

        service.publish(7, 2, user);

        verify(agentMapper, never()).update(any(), any());
        verify(versionMapper, never()).update(Mockito.<AgentVersionDO>any(), any());
        assertEquals("draft", target.getStatus());
        verify(agentService, never()).refreshAgentExamples(7);
    }

    @Test
    public void publishPromotesWhenContentDiffersFromActive() {
        AgentVersionDO active = new AgentVersionDO();
        active.setAgentId(7L);
        active.setVersion(1);
        active.setStatus("active");
        active.setSnapshot("{\"name\":\"sales\",\"description\":\"old\",\"status\":1,"
                + "\"toolConfig\":\"{}\",\"enableSearch\":1,\"enableFeedback\":0}");
        when(versionMapper.selectOne(any())).thenReturn(active);
        AgentVersionDO target = new AgentVersionDO();
        target.setId(11L);
        target.setAgentId(7L);
        target.setVersion(2);
        target.setStatus("draft");
        target.setSnapshot("{\"name\":\"sales\",\"description\":\"new\",\"status\":1,"
                + "\"toolConfig\":\"{}\",\"enableSearch\":1,\"enableFeedback\":0}");
        when(versionMapper.selectByAgentAndVersionForUpdate(7L, 2)).thenReturn(target);

        service.publish(7, 2, user);

        verify(agentMapper).update(isNull(), any());
        assertEquals("active", target.getStatus());
        verify(agentService).refreshAgentExamples(7);
    }

    @Test
    public void publishUpdatesOnlyVersionedColumnsOnAgent() {
        AgentDO agentDO = new AgentDO();
        when(agentMapper.selectByIdForUpdate(7)).thenReturn(agentDO);
        AgentVersionDO version = new AgentVersionDO();
        version.setId(11L);
        version.setAgentId(7L);
        version.setVersion(2);
        version.setStatus("draft");
        version.setSnapshot("{\"name\":\"sales\",\"description\":\"new\",\"status\":1,"
                + "\"toolConfig\":\"{}\",\"enableSearch\":1,\"enableFeedback\":0}");
        when(versionMapper.selectByAgentAndVersionForUpdate(7L, 2)).thenReturn(version);

        service.publish(7, 2, user);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<AgentDO>> wrapper =
                (ArgumentCaptor<Wrapper<AgentDO>>) (ArgumentCaptor<?>) ArgumentCaptor.forClass(Wrapper.class);
        verify(agentMapper).update(isNull(), wrapper.capture());
        String columns = ((UpdateWrapper<AgentDO>) wrapper.getValue()).getSqlSet();
        assertTrue(columns.contains("name"));
        assertTrue(columns.contains("tool_config"));
        assertFalse(columns.contains("admin"));
        assertFalse(columns.contains("examples"));
        assertFalse(columns.contains("chat_model_config"));
        assertEquals("active", version.getStatus());
        verify(agentService).refreshAgentExamples(7);
    }

    private void inject(String fieldName, Object value) throws Exception {
        java.lang.reflect.Field field =
                AgentVersionServiceImpl.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(service, value);
    }
}
