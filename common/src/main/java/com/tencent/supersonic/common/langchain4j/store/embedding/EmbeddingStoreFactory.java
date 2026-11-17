package com.tencent.supersonic.common.langchain4j.store.embedding;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;

public interface EmbeddingStoreFactory {

    EmbeddingStore<TextSegment> create(String collectionName);
}
