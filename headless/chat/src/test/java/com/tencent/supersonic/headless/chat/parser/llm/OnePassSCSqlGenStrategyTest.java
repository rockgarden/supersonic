package com.tencent.supersonic.headless.chat.parser.llm;

import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.service.AiServices;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class OnePassSCSqlGenStrategyTest {

    @Test
    void ignoresEmptySqlWhenAnotherInferenceSucceeds() {
        PromptHelper helper = mock(PromptHelper.class);
        Text2SQLExemplar good = Text2SQLExemplar.builder().question("valid").build();
        Text2SQLExemplar bad = Text2SQLExemplar.builder().question("invalid").build();
        when(helper.getFewShotExemplars(any())).thenReturn(Arrays.asList(
                Collections.singletonList(good), Collections.singletonList(bad)));
        OnePassSCSqlGenStrategy strategy = strategy(helper);
        OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor =
                mock(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class);
        OnePassSCSqlGenStrategy.SemanticSql sql = new OnePassSCSqlGenStrategy.SemanticSql();
        sql.setSql("SELECT 1");
        when(extractor.generateSemanticSql(anyString())).thenAnswer(invocation ->
                invocation.<String>getArgument(0).contains("Question:valid") ? sql : null);

        try (MockedStatic<AiServices> services = mockStatic(AiServices.class)) {
            services.when(() -> AiServices.create(
                    eq(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class),
                    any(ChatLanguageModel.class))).thenReturn(extractor);
            assertEquals("SELECT 1", strategy.generate(request()).getSqlOutput());
        }
    }

    @Test
    void failsExplicitlyWhenNoInferenceReturnsSql() {
        PromptHelper helper = mock(PromptHelper.class);
        when(helper.getFewShotExemplars(any()))
                .thenReturn(Collections.singletonList(Collections.emptyList()));
        OnePassSCSqlGenStrategy strategy = strategy(helper);
        OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor =
                mock(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class);
        when(extractor.generateSemanticSql(anyString()))
                .thenReturn(new OnePassSCSqlGenStrategy.SemanticSql());

        try (MockedStatic<AiServices> services = mockStatic(AiServices.class)) {
            services.when(() -> AiServices.create(
                    eq(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class),
                    any(ChatLanguageModel.class))).thenReturn(extractor);
            IllegalStateException error =
                    assertThrows(IllegalStateException.class, () -> strategy.generate(request()));
            assertEquals("SQL generation returned no valid SQL", error.getMessage());
        }
    }

    private OnePassSCSqlGenStrategy strategy(PromptHelper helper) {
        OnePassSCSqlGenStrategy strategy = spy(new OnePassSCSqlGenStrategy());
        ReflectionTestUtils.setField(strategy, "promptHelper", helper);
        ReflectionTestUtils.setField(strategy, "parserConfig", mock(ParserConfig.class));
        doReturn(mock(ChatLanguageModel.class)).when(strategy).getChatLanguageModel(any());
        when(helper.buildSchemaStr(any())).thenReturn("schema");
        when(helper.buildSideInformation(any())).thenReturn("info");
        return strategy;
    }

    private LLMReq request() {
        LLMReq request = new LLMReq();
        request.setQueryText("question");
        request.setChatAppConfig(Collections.singletonMap(OnePassSCSqlGenStrategy.APP_KEY,
                ChatApp.builder().prompt("{{exemplar}} {{question}} {{schema}} {{information}}")
                        .chatModelConfig(ChatModelConfig.builder().build()).build()));
        return request;
    }
}
