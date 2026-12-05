package com.tencent.supersonic.chat.server.util;

import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.agent.VisualConfig;
import com.tencent.supersonic.common.prompt.PromptScopeContext;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentPromptProfileResolverTest {

    @AfterEach
    void tearDown() {
        PromptScopeContext.clear();
    }

    @Test
    void resolvesExplicitAutoAndGlobalPromptProfiles() {
        SemanticLayerService semanticLayerService = mock(SemanticLayerService.class);
        AgentPromptProfileResolver resolver = new AgentPromptProfileResolver();
        ReflectionTestUtils.setField(resolver, "semanticLayerService", semanticLayerService);

        DataSetSchema enSchema = new DataSetSchema();
        enSchema.setDataSet(SchemaElement.builder().id(10L).name("global_sales").build());
        enSchema.setMetrics(Set.of(SchemaElement.builder().id(1L).name("total_revenue").build()));
        enSchema.setDimensions(Set.of(SchemaElement.builder().id(2L).name("region").build()));
        when(semanticLayerService.getDataSetSchema(10L)).thenReturn(enSchema);

        DataSetSchema zhSchema = new DataSetSchema();
        zhSchema.setDataSet(SchemaElement.builder().id(20L).name("全国销售数据").build());
        zhSchema.setMetrics(Set.of(SchemaElement.builder().id(3L).name("销售额").build()));
        zhSchema.setDimensions(Set.of(SchemaElement.builder().id(4L).name("省份").build()));
        when(semanticLayerService.getDataSetSchema(20L)).thenReturn(zhSchema);

        // 1. Blank -> follow global
        Agent globalAgent = new Agent();
        try (PromptScopeContext.Scope ignored = resolver.openScope(globalAgent, 10L)) {
            assertNull(PromptScopeContext.getProfile());
            assertFalse(PromptScopeContext.isAutoDetectBySchema());
        }

        // 2. Explicit profile
        Agent pinnedAgent = new Agent();
        VisualConfig pinnedVisual = new VisualConfig();
        pinnedVisual.setPromptProfile("en-us");
        pinnedAgent.setVisualConfig(pinnedVisual);
        try (PromptScopeContext.Scope ignored = resolver.openScope(pinnedAgent, 20L)) {
            assertEquals("en-us", PromptScopeContext.getProfile());
            assertFalse(PromptScopeContext.isAutoDetectBySchema());
        }

        // 3. Auto mode switches per target dataset language!
        Agent autoAgent = new Agent();
        VisualConfig autoVisual = new VisualConfig();
        autoVisual.setPromptProfile("auto");
        autoAgent.setVisualConfig(autoVisual);

        try (PromptScopeContext.Scope ignored = resolver.openScope(autoAgent, 10L)) {
            assertEquals("en-us", PromptScopeContext.getProfile());
            assertTrue(PromptScopeContext.isAutoDetectBySchema());
        }
        try (PromptScopeContext.Scope ignored = resolver.openScope(autoAgent, 20L)) {
            assertEquals("zh-cn", PromptScopeContext.getProfile());
            assertTrue(PromptScopeContext.isAutoDetectBySchema());
        }
    }
}
