package com.tencent.supersonic.chat.server.rest;

import com.tencent.supersonic.auth.api.authentication.utils.UserHolder;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.prompt.PromptProperties;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.PromptReloadResult;
import com.tencent.supersonic.common.prompt.PromptSource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

class PromptControllerTest {

    @Test
    void catalogAndPreviewAndReloadRequireSuperAdminAndWorkEndToEnd() {
        PromptController controller = new PromptController();
        PromptRegistry registry = new PromptRegistry(new PromptProperties());
        ReflectionTestUtils.setField(controller, "promptRegistry", registry);

        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpServletResponse resp = mock(HttpServletResponse.class);

        User normalUser = new User(2L, "alice", "alice", "a@test.com", 0, null);
        User adminUser = new User(1L, "admin", "admin", "admin@test.com", 1, null);

        try (MockedStatic<UserHolder> holder = mockStatic(UserHolder.class)) {
            holder.when(() -> UserHolder.findUser(req, resp)).thenReturn(normalUser);
            ResponseStatusException forbidden = assertThrows(ResponseStatusException.class,
                    () -> controller.catalog(null, false, req, resp));
            assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());

            holder.when(() -> UserHolder.findUser(req, resp)).thenReturn(adminUser);
            Map<String, Object> catalog = controller.catalog("en-us", false, req, resp);
            assertEquals("en-us", catalog.get("requestedProfile"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> prompts = (List<Map<String, Object>>) catalog.get("prompts");
            assertTrue(prompts.size() >= 9);

            PromptController.PromptPreviewReq previewReq = new PromptController.PromptPreviewReq();
            previewReq.setPromptId("INTENT_ANALYSIS");
            previewReq.setProfile("en-us");
            previewReq.setVariables(Map.of("question", "top 5 products by sales"));
            PromptController.PromptPreviewResp previewResp =
                    controller.preview(previewReq, req, resp);
            assertEquals("INTENT_ANALYSIS", previewResp.getPromptId());
            assertEquals("en-us", previewResp.getProfile());
            assertEquals(PromptSource.BUILTIN_PROFILE, previewResp.getSource());
            assertTrue(previewResp.getRenderedText().contains("top 5 products by sales"));
            assertTrue(previewResp.getValidationErrors().isEmpty());

            // Draft validation catches undeclared variables
            PromptController.PromptPreviewReq draftReq = new PromptController.PromptPreviewReq();
            draftReq.setPromptId("INTENT_ANALYSIS");
            draftReq.setDraftTemplate("Draft {{question}} with {{unknown_var}}");
            draftReq.setVariables(Map.of("question", "hi"));
            PromptController.PromptPreviewResp draftResp = controller.preview(draftReq, req, resp);
            assertFalse(draftResp.getValidationErrors().isEmpty());

            PromptReloadResult reloadResult = controller.reload(req, resp);
            assertTrue(reloadResult.isSuccess());
        }
    }
}
