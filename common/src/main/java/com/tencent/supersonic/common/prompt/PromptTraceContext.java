package com.tencent.supersonic.common.prompt;

import java.util.Objects;

/**
 * Lightweight thread-local carrier for the most recently rendered prompt metadata on the current
 * thread so {@link com.tencent.supersonic.common.util.KeyPipelineLogUtils} can automatically enrich
 * LLM call logs with prompt fingerprint metadata without breaking existing log call signatures.
 */
public final class PromptTraceContext {

    private static final ThreadLocal<RenderedPrompt> LAST_RENDERED = new ThreadLocal<>();

    private PromptTraceContext() {
    }

    public static void record(RenderedPrompt renderedPrompt) {
        if (renderedPrompt == null) {
            LAST_RENDERED.remove();
        } else {
            LAST_RENDERED.set(renderedPrompt);
        }
    }

    public static RenderedPrompt consumeIfMatches(Object modelReq) {
        RenderedPrompt last = LAST_RENDERED.get();
        if (last == null || modelReq == null) {
            return null;
        }
        if (modelReq instanceof String text && Objects.equals(text, last.getText())) {
            LAST_RENDERED.remove();
            return last;
        }
        return null;
    }

    public static void clear() {
        LAST_RENDERED.remove();
    }
}
