package com.tencent.supersonic.headless.chat.mapper;

import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.langchain4j.store.embedding.Retrieval;
import com.tencent.supersonic.common.langchain4j.store.embedding.RetrieveQuery;
import com.tencent.supersonic.common.langchain4j.store.embedding.RetrieveQueryResult;
import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.headless.api.pojo.enums.MapModeEnum;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.knowledge.EmbeddingResult;
import com.tencent.supersonic.headless.chat.knowledge.MetaEmbeddingService;
import dev.langchain4j.model.chat.ChatLanguageModel;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EmbeddingMatchStrategyTest {

    @Test
    void embeddingMapperSkipsWhenSkipEmbeddingMapperFlagIsSet() {
        EmbeddingMapper mapper = new EmbeddingMapper();
        QueryNLReq req = new QueryNLReq();
        req.setText2SQLType(Text2SQLType.LLM_OR_RULE);
        req.setMapModeEnum(MapModeEnum.STRICT);
        req.setSkipEmbeddingMapper(true);
        assertFalse(mapper.accept(new ChatQueryContext(req)));

        req.setSkipEmbeddingMapper(false);
        assertTrue(mapper.accept(new ChatQueryContext(req)));
    }

    @Test
    void detectMergesSlidingWindowAndHanlpSegmentsIntoSingleLlmFilterCall() {
        EmbeddingMatchStrategy strategy = new EmbeddingMatchStrategy();
        MapperConfig mapperConfig = mock(MapperConfig.class);
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_USE_LLM)).thenReturn("true");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_TEXT_SIZE)).thenReturn("3");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_TEXT_STEP)).thenReturn("2");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_ALLOWED_SEGMENT_NATURE))
                .thenReturn("w");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_BATCH)).thenReturn("50");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_THRESHOLD)).thenReturn("0.5");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_NUMBER)).thenReturn("5");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_ROUND_NUMBER)).thenReturn("10");

        MetaEmbeddingService embeddingService = mock(MetaEmbeddingService.class);
        when(embeddingService.retrieveQuery(any(RetrieveQuery.class), anyInt(), any(), any()))
                .thenAnswer(invocation -> {
                    RetrieveQuery rq = invocation.getArgument(0);
                    List<RetrieveQueryResult> out = new ArrayList<>();
                    for (String q : rq.getQueryTextsList()) {
                        RetrieveQueryResult rqr = new RetrieveQueryResult();
                        rqr.setQuery(q);
                        Retrieval r = new Retrieval();
                        r.setId("9_metric");
                        r.setQuery("利润");
                        r.setSimilarity(0.98);
                        Map<String, Object> meta = new HashMap<>();
                        meta.put("dataSetId", "2_");
                        meta.put("type", "METRIC");
                        r.setMetadata(meta);
                        rqr.setRetrieval(new ArrayList<>(Collections.singletonList(r)));
                        out.add(rqr);
                    }
                    return out;
                });

        ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>());
        ReflectionTestUtils.setField(strategy, "mapperConfig", mapperConfig);
        ReflectionTestUtils.setField(strategy, "metaEmbeddingService", embeddingService);
        ReflectionTestUtils.setField(strategy, "executor", executor);

        QueryNLReq req = new QueryNLReq();
        req.setQueryText("查询利润最高的品牌");
        ChatQueryContext ctx = new ChatQueryContext(req);
        ctx.setModelIdToDataSetIds(Collections.emptyMap());

        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(anyString())).thenReturn("[\"9_metric\"]");

        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any())).thenReturn(mockModel);

            List<EmbeddingResult> results = strategy.detect(ctx, Collections.emptyList(),
                    Set.of(2L));

            assertEquals(1, results.size());
            assertEquals("9_metric", results.get(0).getId());
            assertTrue(results.get(0).isLlmMatched());
            // 滑窗与分词合并后仅调用 1 次 LLM Filter（优化前为 2 次）
            verify(mockModel, times(1)).generate(anyString());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void detectSkipsLlmFilterWhenVectorRecallReturnsEmpty() {
        EmbeddingMatchStrategy strategy = new EmbeddingMatchStrategy();
        MapperConfig mapperConfig = mock(MapperConfig.class);
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_USE_LLM)).thenReturn("true");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_TEXT_SIZE)).thenReturn("3");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_TEXT_STEP)).thenReturn("2");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_ALLOWED_SEGMENT_NATURE))
                .thenReturn("w");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_BATCH)).thenReturn("50");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_THRESHOLD)).thenReturn("0.5");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_NUMBER)).thenReturn("5");
        when(mapperConfig.getParameterValue(MapperConfig.EMBEDDING_MAPPER_ROUND_NUMBER)).thenReturn("10");

        MetaEmbeddingService embeddingService = mock(MetaEmbeddingService.class);
        when(embeddingService.retrieveQuery(any(RetrieveQuery.class), anyInt(), any(), any()))
                .thenReturn(Collections.emptyList());

        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>());
        ReflectionTestUtils.setField(strategy, "mapperConfig", mapperConfig);
        ReflectionTestUtils.setField(strategy, "metaEmbeddingService", embeddingService);
        ReflectionTestUtils.setField(strategy, "executor", executor);

        QueryNLReq req = new QueryNLReq();
        req.setQueryText("查天气");
        ChatQueryContext ctx = new ChatQueryContext(req);
        ctx.setModelIdToDataSetIds(Collections.emptyMap());

        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any())).thenReturn(mockModel);

            List<EmbeddingResult> results = strategy.detect(ctx, Collections.emptyList(),
                    Set.of(1L));

            assertTrue(results.isEmpty());
            verifyNoInteractions(mockModel);
        } finally {
            executor.shutdownNow();
        }
    }
}
