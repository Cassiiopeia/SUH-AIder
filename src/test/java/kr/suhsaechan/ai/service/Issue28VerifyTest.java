package kr.suhsaechan.ai.service;

import kr.suhsaechan.ai.model.PullProgress;
import kr.suhsaechan.ai.model.PullResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 이슈 #28 확인용: 실제 Ollama 서버에 대고 다섯 가지 방식을 돌린다 */
@Tag("integration")
@SpringBootTest(properties = {
        "suh.aider.base-url=http://localhost:11434",
        "suh.aider.model-refresh.load-on-startup=false",
        "suh.aider.model-refresh.scheduling-enabled=false"
})
class Issue28VerifyTest {

    private static final String SMALL = "all-minilm:22m";
    private static final String OTHER = "all-minilm:33m";
    private static final String LARGE = "qwen2.5:7b";

    @Autowired
    private SuhAiderEngine engine;

    @AfterEach
    void removeModels() {
        engine.refreshModels();
        for (String model : List.of(SMALL, OTHER)) {
            if (engine.isModelAvailable(model)) {
                engine.deleteModel(model);
            }
        }
    }

    private static void say(String text) {
        System.out.println("[#28] " + text);
    }

    @Test
    @DisplayName("동기: 끝날 때까지 기다리고, 끝나면 refreshModels 없이 모델 목록에 보인다")
    void syncPull() {
        engine.refreshModels();
        boolean before = engine.isModelAvailable(SMALL);
        boolean done = engine.pullModel(SMALL);
        boolean after = engine.isModelAvailable(SMALL);
        say("sync: result=" + done + ", available before=" + before + " after=" + after);
        assertFalse(before);
        assertTrue(done);
        assertTrue(after);
    }

    @Test
    @DisplayName("콜백: 진행률이 올라가고 완료 통지가 한 번 온다")
    void callbackPull() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicInteger progressCount = new AtomicInteger();
        AtomicInteger completeCount = new AtomicInteger();
        AtomicReference<PullResult> result = new AtomicReference<>();
        AtomicInteger lastTenth = new AtomicInteger(-1);
        PullHandle handle = engine.pullModelStream(SMALL, new PullCallback() {
            @Override
            public void onProgress(PullProgress progress) {
                progressCount.incrementAndGet();
                int tenth = (int) (progress.getPercent() / 25);
                if (progress.isDownloading() && tenth != lastTenth.getAndSet(tenth)) {
                    say("callback: " + progress.getFormattedProgress());
                }
            }

            @Override
            public void onComplete(PullResult r) {
                completeCount.incrementAndGet();
                result.set(r);
                latch.countDown();
            }
        });
        assertTrue(latch.await(5, TimeUnit.MINUTES));
        say("callback: progress=" + progressCount + ", complete=" + completeCount
                + ", success=" + result.get().isSuccess() + ", done=" + handle.isDone());
        assertTrue(progressCount.get() > 1);
        assertTrue(completeCount.get() == 1);
        assertTrue(result.get().isSuccess());
    }

    @Test
    @DisplayName("취소: 큰 모델을 받다가 멈추면 취소 결과로 끝나고 모델은 없다")
    void cancelPull() throws Exception {
        CountDownLatch downloading = new CountDownLatch(1);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<PullResult> result = new AtomicReference<>();
        PullHandle handle = engine.pullModelStream(LARGE, new PullCallback() {
            @Override
            public void onProgress(PullProgress progress) {
                if (progress.isDownloading()) {
                    downloading.countDown();
                }
            }

            @Override
            public void onComplete(PullResult r) {
                result.set(r);
                latch.countDown();
            }
        });
        assertTrue(downloading.await(2, TimeUnit.MINUTES));
        String at = handle.getLatestProgress().getFormattedProgress();
        long start = System.nanoTime();
        handle.cancel();
        assertTrue(latch.await(1, TimeUnit.MINUTES));
        engine.refreshModels();
        say("cancel: at " + at + ", ended after " + (System.nanoTime() - start) / 1_000_000 + " ms, cancelled="
                + result.get().isCancelled() + ", success=" + result.get().isSuccess()
                + ", available=" + engine.isModelAvailable(LARGE));
        assertTrue(result.get().isCancelled());
        assertFalse(engine.isModelAvailable(LARGE));
    }

    @Test
    @DisplayName("비동기: 바로 돌아오고 결과는 Future 로 온다")
    void asyncPull() throws Exception {
        var future = engine.pullModelAsync(SMALL);
        boolean doneAtReturn = future.isDone();
        PullResult result = future.get(5, TimeUnit.MINUTES);
        say("async: done at return=" + doneAtReturn + ", success=" + result.isSuccess()
                + ", took " + result.getFormattedDuration());
        assertFalse(doneAtReturn);
        assertTrue(result.isSuccess());
    }

    @Test
    @DisplayName("병렬: 두 모델을 함께 받고 둘 다 목록에 보인다. 없는 모델은 실패 결과로 온다")
    void parallelPull() throws Exception {
        List<PullResult> results = engine.pullModelsAsync(List.of(SMALL, OTHER, "no-such-model-28"))
                .get(5, TimeUnit.MINUTES);
        for (PullResult result : results) {
            say("parallel: " + result.getModelName() + " success=" + result.isSuccess()
                    + " error=" + result.getErrorMessage());
        }
        assertTrue(engine.isModelAvailable(SMALL));
        assertTrue(engine.isModelAvailable(OTHER));
        assertFalse(results.get(2).isSuccess());
    }
}
