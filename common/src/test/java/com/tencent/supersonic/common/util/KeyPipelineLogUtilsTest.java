package com.tencent.supersonic.common.util;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.Logger;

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
        assertTrue(message.startsWith("==================== [TestTag] LLM CALL BEGIN"));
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
}
