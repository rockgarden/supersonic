package com.tencent.supersonic.headless.chat.knowledge;

import com.hankcs.hanlp.corpus.tag.Nature;
import com.hankcs.hanlp.dictionary.CoreDictionary;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiCustomDictionaryConcurrencyTest {

    @AfterEach
    void tearDown() {
        SearchService.clear();
    }

    @Test
    void concurrentLoadAndReloadWithHighFanoutPrefixDoesNotThrowArrayIndexOutOfBounds(
            @TempDir Path tempDir) throws Exception {
        Path dictFile = tempDir.resolve("dic_value_21_DIMENSION_154.txt");
        List<String> lines = new ArrayList<>();
        // High fan-out on the same first character ('王') reproduces the BinTrie Node.addChild
        // System.arraycopy race observed in dic_value_21_DIMENSION_154.txt.
        for (int i = 0; i < 600; i++) {
            char second = (char) (0x4E00 + i);
            lines.add("王" + second + "明 _21_154 1");
        }
        Files.write(dictFile, lines, StandardCharsets.UTF_8);

        MultiCustomDictionary dictionary = new MultiCustomDictionary(dictFile.toString());

        int threadCount = 6;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();

        try {
            // 2 concurrent reload threads
            for (int t = 0; t < 2; t++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < 5; i++) {
                        if (!dictionary.reload()) {
                            return false;
                        }
                    }
                    return true;
                }));
            }

            // 2 concurrent direct load() threads exercising SearchService.put write locking
            for (int t = 0; t < 2; t++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < 5; i++) {
                        TreeMap<String, CoreDictionary.Attribute> map = new TreeMap<>();
                        LinkedHashSet<Nature> collector = new LinkedHashSet<>();
                        if (!MultiCustomDictionary.load(dictFile.toString(), Nature.n, map,
                                collector, true)) {
                            return false;
                        }
                    }
                    return true;
                }));
            }

            // 2 concurrent reader threads calling SearchService.prefixSearch
            for (int t = 0; t < 2; t++) {
                futures.add(executor.submit((Callable<Boolean>) () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < 50; i++) {
                        SearchService.prefixSearch("王", 20,
                                Collections.singletonMap(21L, Collections.singletonList(100L)),
                                Collections.singleton(100L));
                    }
                    return true;
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            for (Future<Boolean> future : futures) {
                assertTrue(future.get(30, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        List<HanlpMapResult> results = SearchService.prefixSearch("王", 10,
                Collections.singletonMap(21L, Collections.singletonList(100L)),
                Collections.singleton(100L));
        assertFalse(results.isEmpty());
    }
}
