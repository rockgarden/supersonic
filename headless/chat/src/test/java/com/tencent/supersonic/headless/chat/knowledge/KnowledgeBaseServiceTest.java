package com.tencent.supersonic.headless.chat.knowledge;

import com.tencent.supersonic.headless.chat.knowledge.helper.HanlpHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;

class KnowledgeBaseServiceTest {

    @AfterEach
    void tearDown() {
        KnowledgeBaseService.removeDimValueAlias(null);
    }

    @Test
    void reloadAllDataDoesNotMutateCallerListWhenDimValueAliasesExist() {
        DictWord baseWord = DictWord.builder()
                .word("利润同比增长")
                .nature("_6_11_2")
                .natureWithFrequency("_6_11_2 100000")
                .build();
        DictWord aliasWord = DictWord.builder()
                .word("周杰伦")
                .nature("_7_24")
                .natureWithFrequency("_7_24 100000")
                .alias("周杰伦")
                .build();
        KnowledgeBaseService.addDimValueAlias(24L, Collections.singletonList(aliasWord));

        List<DictWord> callerList = new ArrayList<>();
        callerList.add(baseWord);

        KnowledgeBaseService service = new KnowledgeBaseService();
        try (MockedStatic<HanlpHelper> hanlpMock = mockStatic(HanlpHelper.class);
                MockedStatic<SearchService> searchMock = mockStatic(SearchService.class)) {
            service.reloadAllData(callerList);

            assertEquals(Collections.singletonList(baseWord), callerList);
            hanlpMock.verify(HanlpHelper::reloadCustomDictionary);
            hanlpMock.verify(() -> HanlpHelper.addToCustomDictionary(baseWord));
            hanlpMock.verify(() -> HanlpHelper.addToCustomDictionary(aliasWord));
            searchMock.verify(SearchService::clear);
        }
    }

    @Test
    void reloadAllDataPreservesCustomDictTrieWhenReloadSucceeds() {
        DictWord baseWord = DictWord.builder()
                .word("利润同比增长")
                .nature("_6_11_2")
                .natureWithFrequency("_6_11_2 100000")
                .build();

        KnowledgeBaseService service = new KnowledgeBaseService();
        try (MockedStatic<HanlpHelper> hanlpMock = mockStatic(HanlpHelper.class);
                MockedStatic<SearchService> searchMock = mockStatic(SearchService.class)) {
            hanlpMock.when(HanlpHelper::reloadCustomDictionary).thenReturn(true);

            service.reloadAllData(Collections.singletonList(baseWord));

            searchMock.verify(SearchService::clearSuffix);
            searchMock.verify(SearchService::clear, never());
            hanlpMock.verify(() -> HanlpHelper.addToCustomDictionary(baseWord));
        }
    }

    @Test
    void reloadAllDataSerializesConcurrentInvocations() throws Exception {
        AtomicInteger activeReloads = new AtomicInteger(0);
        AtomicInteger maxConcurrentReloads = new AtomicInteger(0);
        CountDownLatch firstEntered = new CountDownLatch(1);
        KnowledgeBaseService service = new KnowledgeBaseService() {
            @Override
            protected boolean reloadCustomDictionary() {
                int current = activeReloads.incrementAndGet();
                maxConcurrentReloads.accumulateAndGet(current, Math::max);
                firstEntered.countDown();
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    activeReloads.decrementAndGet();
                }
                return true;
            }
        };

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> f1 = executor.submit(() -> service.reloadAllData(Collections.emptyList()));
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS));
            Future<?> f2 = executor.submit(() -> service.reloadAllData(Collections.emptyList()));

            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
            assertEquals(1, maxConcurrentReloads.get());
        } finally {
            executor.shutdownNow();
        }
    }
}
