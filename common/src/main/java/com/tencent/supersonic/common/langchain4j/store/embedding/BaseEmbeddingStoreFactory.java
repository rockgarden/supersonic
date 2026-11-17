package com.tencent.supersonic.common.langchain4j.store.embedding;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public abstract class BaseEmbeddingStoreFactory implements EmbeddingStoreFactory {
    protected final Map<String, EmbeddingStore<TextSegment>> collectionNameToStore =
            new ConcurrentHashMap<>();

    public EmbeddingStore<TextSegment> create(String collectionName) {
        return collectionNameToStore.computeIfAbsent(collectionName, this::createEmbeddingStore);
    }

    public abstract EmbeddingStore<TextSegment> createEmbeddingStore(String collectionName);

    public Map<String, EmbeddingStore<TextSegment>> getCollectionNameToStore() {
        return collectionNameToStore;
    }
}
