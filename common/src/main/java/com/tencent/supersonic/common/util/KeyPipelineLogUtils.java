package com.tencent.supersonic.common.util;

import org.slf4j.Logger;

public final class KeyPipelineLogUtils {

    private static final String SEPARATOR = "====================";

    private KeyPipelineLogUtils() {
    }

    public static void logModelCall(Logger log, String tag, String queryText, Object modelReq,
            Object modelResp) {
        StringBuilder message = new StringBuilder()
                .append(SEPARATOR).append(" [").append(tag).append("] LLM CALL BEGIN ")
                .append(SEPARATOR);
        if (queryText != null) {
            message.append("\nqueryText: ").append(queryText);
        }
        message.append("\nmodelReq:\n").append(modelReq)
                .append("\nmodelResp:\n").append(modelResp)
                .append("\n").append(SEPARATOR).append(" [").append(tag)
                .append("] LLM CALL END ").append(SEPARATOR);
        log.info("{}", message);
    }
}
