package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.After;
import org.junit.Test;

/**
 * 批次 11（附录 G.8 B6）：{@link ClientThreads} 的主线程投递不静默丢任务、按序补投、
 * 队列有上界、换会话清队列，以及后台任务提交口子可注入。
 */
public class ClientThreadsTest {

    private static final class ManualPoster implements ClientThreads.MainPoster {
        final List<Runnable> posted = new ArrayList<Runnable>();
        boolean accepting;

        @Override
        public boolean post(Runnable task) {
            if (!accepting) {
                return false;
            }
            posted.add(task);
            return true;
        }
    }

    @After
    public void tearDown() {
        ClientThreads.clearForTest();
    }

    @Test
    public void postToMainQueuesUntilAvailableThenFlushesInOrder() {
        ManualPoster poster = new ManualPoster();
        ClientThreads.setMainPosterForTest(poster);
        final List<String> order = new ArrayList<String>();
        ClientThreads.postToMain(new Runnable() {
            @Override
            public void run() {
                order.add("a");
            }
        });
        ClientThreads.postToMain(new Runnable() {
            @Override
            public void run() {
                order.add("b");
            }
        });

        assertEquals("主线程实例不可用时不能静默丢任务", 2, ClientThreads.pendingMainCount());
        assertTrue(poster.posted.isEmpty());

        poster.accepting = true;
        ClientThreads.flushPending();
        assertEquals(0, ClientThreads.pendingMainCount());
        assertEquals(2, poster.posted.size());
        for (Runnable task : poster.posted) {
            task.run();
        }
        assertEquals(Arrays.asList("a", "b"), order);
    }

    @Test
    public void newPostDrainsEarlierPendingBeforeNewTask() {
        ManualPoster poster = new ManualPoster();
        ClientThreads.setMainPosterForTest(poster);
        final List<String> order = new ArrayList<String>();
        ClientThreads.postToMain(new Runnable() {
            @Override
            public void run() {
                order.add("first");
            }
        });
        assertEquals(1, ClientThreads.pendingMainCount());

        poster.accepting = true;
        ClientThreads.postToMain(new Runnable() {
            @Override
            public void run() {
                order.add("second");
            }
        });

        assertEquals(0, ClientThreads.pendingMainCount());
        for (Runnable task : poster.posted) {
            task.run();
        }
        assertEquals(Arrays.asList("first", "second"), order);
    }

    @Test
    public void pendingMainIsBoundedAndDropsOldest() {
        ManualPoster poster = new ManualPoster();
        ClientThreads.setMainPosterForTest(poster);
        final List<Integer> ran = new ArrayList<Integer>();
        int total = ClientThreads.MAX_PENDING_MAIN + 3;
        for (int i = 0; i < total; i++) {
            final int seq = i;
            ClientThreads.postToMain(new Runnable() {
                @Override
                public void run() {
                    ran.add(Integer.valueOf(seq));
                }
            });
        }

        assertEquals(ClientThreads.MAX_PENDING_MAIN, ClientThreads.pendingMainCount());
        poster.accepting = true;
        ClientThreads.flushPending();
        for (Runnable task : poster.posted) {
            task.run();
        }
        assertEquals(ClientThreads.MAX_PENDING_MAIN, ran.size());
        assertEquals("溢出时丢弃最旧的 3 个", Integer.valueOf(3), ran.get(0));
    }

    @Test
    public void resetClearsPendingMainTasks() {
        ManualPoster poster = new ManualPoster();
        ClientThreads.setMainPosterForTest(poster);
        ClientThreads.postToMain(new Runnable() {
            @Override
            public void run() {
            }
        });
        assertEquals(1, ClientThreads.pendingMainCount());

        ClientThreads.reset();
        assertEquals(0, ClientThreads.pendingMainCount());

        poster.accepting = true;
        ClientThreads.flushPending();
        assertTrue(poster.posted.isEmpty());
    }

    @Test
    public void resetDropsAlreadyPostedMainTasksBySessionEpoch() {
        ManualPoster poster = new ManualPoster();
        poster.accepting = true;
        ClientThreads.setMainPosterForTest(poster);
        final List<String> ran = new ArrayList<String>();
        ClientThreads.postToMain(new Runnable() {
            @Override
            public void run() {
                ran.add("old");
            }
        });
        assertEquals("任务已投给 Minecraft 调度队列（不在 PENDING_MAIN 里）", 1, poster.posted.size());

        ClientThreads.reset();
        poster.posted.get(0).run();
        assertTrue("旧会话已投出的主线程回调在 reset 后不能再执行", ran.isEmpty());

        ClientThreads.postToMain(new Runnable() {
            @Override
            public void run() {
                ran.add("new");
            }
        });
        assertEquals("新会话的任务照常投出", 2, poster.posted.size());
        poster.posted.get(1).run();
        assertEquals(1, ran.size());
        assertEquals("new", ran.get(0));
    }

    @Test
    public void executeUsesInjectedScheduler() {
        final List<Runnable> captured = new ArrayList<Runnable>();
        ClientThreads.setSchedulerForTest(new ClientThreads.Scheduler() {
            @Override
            public void execute(ExecutorService fallback, Runnable task) {
                captured.add(task);
            }
        });
        ExecutorService real = Executors.newSingleThreadExecutor();
        try {
            Runnable task = new Runnable() {
                @Override
                public void run() {
                }
            };
            ClientThreads.execute(real, task);
            assertEquals(1, captured.size());
            assertSame(task, captured.get(0));
        } finally {
            real.shutdownNow();
        }
    }
}
