package com.tencent.supersonic.common.prompt;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromptRegistryTest {

    @AfterEach
    void tearDown() {
        PromptOverrideContext.clear();
    }

    @Test
    void externalOverrideTakesPrecedenceAndSupportsAtomicReload(@TempDir Path tempDir)
            throws Exception {
        Path extDefault = tempDir.resolve("default/chat");
        Files.createDirectories(extDefault);
        Path overrideFile = extDefault.resolve("intent_analysis.md");
        Files.writeString(overrideFile, """
                ---
                id: INTENT_ANALYSIS
                name: Custom Intent
                module: CHAT
                scope: AGENT_OVERRIDABLE
                profile: default
                revision: 2
                variables:
                  required: [question]
                ---
                EXTERNAL_V1: {{question}}
                """, StandardCharsets.UTF_8);

        PromptProperties props = new PromptProperties();
        props.setExternalDir(tempDir.toString());
        PromptRegistry registry = new PromptRegistry(props);

        RenderedPrompt first = registry.render("INTENT_ANALYSIS", Map.of("question", "hello"));
        assertEquals(PromptSource.EXTERNAL_DEFAULT, first.getSource());
        assertEquals("EXTERNAL_V1: hello", first.getText());

        // Write invalid external file (undeclared placeholder) -> reload must fail atomically
        Files.writeString(overrideFile, """
                ---
                id: INTENT_ANALYSIS
                name: Broken Intent
                module: CHAT
                scope: AGENT_OVERRIDABLE
                profile: default
                revision: 3
                variables:
                  required: [question]
                ---
                BROKEN: {{question}} {{typo_var}}
                """, StandardCharsets.UTF_8);
        PromptReloadResult failedReload = registry.reload();
        assertFalse(failedReload.isSuccess());
        assertFalse(failedReload.getErrors().isEmpty());
        // Previous healthy snapshot must remain active
        assertEquals("EXTERNAL_V1: hello",
                registry.render("INTENT_ANALYSIS", Map.of("question", "hello")).getText());

        // Fix file -> reload succeeds and reports changed ID
        Files.writeString(overrideFile, """
                ---
                id: INTENT_ANALYSIS
                name: Custom Intent V2
                module: CHAT
                scope: AGENT_OVERRIDABLE
                profile: default
                revision: 3
                variables:
                  required: [question]
                ---
                EXTERNAL_V2: {{question}}
                """, StandardCharsets.UTF_8);
        PromptReloadResult okReload = registry.reload();
        assertTrue(okReload.isSuccess());
        assertTrue(okReload.getChangedIds().contains("INTENT_ANALYSIS"));
        assertEquals("EXTERNAL_V2: hello",
                registry.render("INTENT_ANALYSIS", Map.of("question", "hello")).getText());
    }

    @Test
    void externalProfileOverridesExternalDefaultAndBuiltinProfile(@TempDir Path tempDir)
            throws Exception {
        Path extDefault = tempDir.resolve("default/chat");
        Path extEn = tempDir.resolve("profiles/en-us/chat");
        Files.createDirectories(extDefault);
        Files.createDirectories(extEn);
        Files.writeString(extDefault.resolve("intent_analysis.md"), """
                ---
                id: INTENT_ANALYSIS
                module: CHAT
                scope: AGENT_OVERRIDABLE
                variables:
                  required: [question]
                ---
                EXT_DEFAULT: {{question}}
                """, StandardCharsets.UTF_8);
        Files.writeString(extEn.resolve("intent_analysis.md"), """
                ---
                id: INTENT_ANALYSIS
                module: CHAT
                scope: AGENT_OVERRIDABLE
                profile: en-us
                variables:
                  required: [question]
                ---
                EXT_EN_US: {{question}}
                """, StandardCharsets.UTF_8);

        PromptProperties props = new PromptProperties();
        props.setExternalDir(tempDir.toString());
        props.setProfile("en-us");
        PromptRegistry registry = new PromptRegistry(props);

        RenderedPrompt en = registry.render("INTENT_ANALYSIS", Map.of("question", "hi"));
        assertEquals(PromptSource.EXTERNAL_PROFILE, en.getSource());
        assertEquals("EXT_EN_US: hi", en.getText());

        RenderedPrompt def = registry.render("INTENT_ANALYSIS", "default", Map.of("question", "hi"));
        assertEquals(PromptSource.EXTERNAL_DEFAULT, def.getSource());
        assertEquals("EXT_DEFAULT: hi", def.getText());
    }

    @Test
    void debugRequestOverrideIsGatedByConfiguration() {
        PromptProperties disabledProps = new PromptProperties();
        disabledProps.getDebugOverride().setEnabled(false);
        PromptRegistry prodRegistry = new PromptRegistry(disabledProps);

        PromptOverrideContext.putTemplateOverride("INTENT_ANALYSIS", "DEBUG_OVERRIDE: {{question}}");
        RenderedPrompt ignored = prodRegistry.render("INTENT_ANALYSIS", Map.of("question", "q"));
        assertEquals(PromptSource.BUILTIN_DEFAULT, ignored.getSource());

        PromptProperties enabledProps = new PromptProperties();
        enabledProps.getDebugOverride().setEnabled(true);
        PromptRegistry devRegistry = new PromptRegistry(enabledProps);
        RenderedPrompt applied = devRegistry.render("INTENT_ANALYSIS", Map.of("question", "q"));
        assertEquals(PromptSource.REQUEST_OVERRIDE, applied.getSource());
        assertEquals("DEBUG_OVERRIDE: q", applied.getText());
    }

    @Test
    void rendererHandlesSpecialCharsAndPreventsRecursiveExpansion() {
        PromptRegistry registry = new PromptRegistry();
        RenderedPrompt rendered = registry.render("INTENT_ANALYSIS",
                Map.of("question", "cost is $100 \\ {{question}}"));
        assertTrue(rendered.getText().contains("cost is $100 \\ {{question}}"));

        assertThrows(IllegalArgumentException.class,
                () -> registry.render("INTENT_ANALYSIS", Map.of()));
    }

    @Test
    void resolvesProfiledExternalExemplarWithFallback(@TempDir Path tempDir) throws Exception {
        Path exemplarsDir = tempDir.resolve("exemplars");
        Files.createDirectories(exemplarsDir);
        Path defaultEx = exemplarsDir.resolve("s2-exemplar.json");
        Path enEx = exemplarsDir.resolve("s2-exemplar.en-us.json");
        Files.writeString(defaultEx, "[{\"question\":\"zh\"}]", StandardCharsets.UTF_8);
        Files.writeString(enEx, "[{\"question\":\"en\"}]", StandardCharsets.UTF_8);

        PromptProperties props = new PromptProperties();
        props.setExternalDir(tempDir.toString());
        props.setProfile("en-us");
        PromptRegistry registry = new PromptRegistry(props);

        assertEquals(enEx.toRealPath(),
                registry.resolveProfiledResource("s2-exemplar.json").getFile().toPath().toRealPath());
        assertEquals(defaultEx.toRealPath(),
                registry.resolveProfiledResource("s2-exemplar.json", "zh-cn")
                        .getFile().toPath().toRealPath());
        assertEquals("s2-exemplar.en-us.json",
                PromptRegistry.toProfiledFileName("s2-exemplar.json", "en-us"));
    }
}
