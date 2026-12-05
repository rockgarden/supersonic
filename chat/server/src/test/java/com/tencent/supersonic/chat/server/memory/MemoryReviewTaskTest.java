package com.tencent.supersonic.chat.server.memory;

import com.tencent.supersonic.chat.server.pojo.ChatMemory;
import dev.langchain4j.model.input.Prompt;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryReviewTaskTest {

    @Test
    void supportsManagedPlaceholderTemplateAndLegacyPercentSTemplate() {
        MemoryReviewTask task = new MemoryReviewTask();
        ChatMemory memory = ChatMemory.builder()
                .question("昨天总访问次数")
                .dbSchema("Table=[visits]")
                .sideInfo("CurrentDate=[2026-12-05]")
                .s2sql("SELECT SUM(pv) FROM visits")
                .build();

        // Managed {{...}} template via PromptRegistry
        Prompt managed = task.createPrompt(memory, null);
        assertTrue(managed.text().contains("昨天总访问次数"));
        assertTrue(managed.text().contains("Table=[visits]"));
        assertTrue(managed.text().contains("SELECT SUM(pv) FROM visits"));
        assertFalse(managed.text().contains("{{question}}"));

        // Legacy DB prompt with %s positional placeholders
        String legacy = "#Q: %s\n#S: %s\n#I: %s\n#SQL: %s";
        Prompt legacyPrompt = task.createPrompt(memory, legacy);
        assertTrue(legacyPrompt.text().contains("#Q: 昨天总访问次数"));
        assertTrue(legacyPrompt.text().contains("#SQL: SELECT SUM(pv) FROM visits"));
    }
}
