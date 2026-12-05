package com.tencent.supersonic.common.util;

import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.RenderedPrompt;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.Logger;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class KeyPipelineLogUtilsTest {

    @Test
    void logModelCallIncludesQuestionAndBoundaries() {
        Logger logger = mock(Logger.class);
        ArgumentCaptor<Object> messageCaptor = ArgumentCaptor.forClass(Object.class);

        KeyPipelineLogUtils.logModelCall(logger, "TestTag", "question", "request", "response");

        verify(logger).info(eq("{}"), messageCaptor.capture());
        String message = messageCaptor.getValue().toString();
        assertTrue(message.trim().startsWith("==================== [TestTag] LLM CALL BEGIN"));
        assertTrue(message.contains("\nqueryText: question\n"));
        assertTrue(message.contains("\nmodelReq:\nrequest\nmodelResp:\nresponse\n"));
        assertTrue(message.endsWith("==================== [TestTag] LLM CALL END ===================="));
    }

    @Test
    void logModelCallOmitsNullQuestion() {
        Logger logger = mock(Logger.class);
        ArgumentCaptor<Object> messageCaptor = ArgumentCaptor.forClass(Object.class);

        KeyPipelineLogUtils.logModelCall(logger, "TestTag", null, "request", "response");

        verify(logger).info(eq("{}"), messageCaptor.capture());
        assertFalse(messageCaptor.getValue().toString().contains("queryText:"));
    }

    @Test
    void logModelCallAutoIncludesPromptMetaFromRenderedPrompt() {
        Logger logger = mock(Logger.class);
        ArgumentCaptor<Object> messageCaptor = ArgumentCaptor.forClass(Object.class);
        RenderedPrompt rendered = PromptRegistry.getInstance()
                .render("INTENT_ANALYSIS", Map.of("question", "test q"));

        KeyPipelineLogUtils.logModelCall(logger, "IntentTest", "test q",
                rendered.getText(), "{\"intent\":\"DATA_QUERY\"}");

        verify(logger).info(eq("{}"), messageCaptor.capture());
        String message = messageCaptor.getValue().toString();
        assertTrue(message.contains("promptMeta: id=INTENT_ANALYSIS, profile=default"));
        assertTrue(message.contains("hash=" + rendered.getContentHash()));
    }
}
