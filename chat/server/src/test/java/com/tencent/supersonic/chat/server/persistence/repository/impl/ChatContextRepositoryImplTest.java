package com.tencent.supersonic.chat.server.persistence.repository.impl;

import com.tencent.supersonic.chat.server.persistence.dataobject.ChatContextDO;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatContextMapper;
import com.tencent.supersonic.chat.server.pojo.ChatContext;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatContextRepositoryImplTest {

    @Test
    void concurrentUpdateContextForNewChatIdDoesNotFailWithDuplicateKey() throws Exception {
        ChatContextMapper mapper = mock(ChatContextMapper.class);
        Set<Integer> storedChatIds = ConcurrentHashMap.newKeySet();
        AtomicInteger insertCount = new AtomicInteger();
        AtomicInteger updateCount = new AtomicInteger();

        // Simulate MyBatis-Plus non-atomic insertOrUpdate: check existence, sleep briefly to
        // expose races if unsynchronized, then insert (throwing DuplicateKeyException on conflict)
        // or update.
        doAnswer(invocation -> {
            ChatContextDO entity = invocation.getArgument(0);
            boolean exists = storedChatIds.contains(entity.getChatId());
            Thread.sleep(15);
            if (!exists) {
                if (!storedChatIds.add(entity.getChatId())) {
                    throw new DuplicateKeyException(
                            "PRIMARY KEY ON PUBLIC.s2_chat_context(chat_id)");
                }
                insertCount.incrementAndGet();
            } else {
                updateCount.incrementAndGet();
            }
            return true;
        }).when(mapper).insertOrUpdate(any(ChatContextDO.class));

        ChatContextRepositoryImpl repository = new ChatContextRepositoryImpl(mapper);
        int threadCount = 6;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threadCount; i++) {
                final int idx = i;
                futures.add(executor.submit(() -> {
                    ChatContext context = new ChatContext();
                    context.setChatId(5);
                    context.setQueryText("subquestion-" + idx);
                    SemanticParseInfo parseInfo = new SemanticParseInfo();
                    parseInfo.setId(idx + 1);
                    context.setParseInfo(parseInfo);
                    ready.countDown();
                    try {
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    repository.updateContext(context);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
            assertEquals(1, insertCount.get());
            assertEquals(threadCount - 1, updateCount.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void updateContextFallsBackToUpdateByIdOnExternalDuplicateKey() {
        ChatContextMapper mapper = mock(ChatContextMapper.class);
        when(mapper.insertOrUpdate(any(ChatContextDO.class)))
                .thenThrow(new DuplicateKeyException("duplicate chat_id"));
        when(mapper.updateById(any(ChatContextDO.class))).thenReturn(1);

        ChatContextRepositoryImpl repository = new ChatContextRepositoryImpl(mapper);
        ChatContext context = new ChatContext();
        context.setChatId(5);
        context.setQueryText("test");

        repository.updateContext(context);

        verify(mapper).insertOrUpdate(any(ChatContextDO.class));
        verify(mapper).updateById(any(ChatContextDO.class));
    }
}
