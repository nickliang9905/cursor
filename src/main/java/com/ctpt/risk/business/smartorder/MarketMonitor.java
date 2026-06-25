package com.ctpt.risk.business.smartorder;

import com.ctpt.risk.bean.qi.Market;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Groups market watchers by productId and dispatches market messages to them.
 *
 * <p>This type holds the <B>global concurrency control</B> across caching market
 * watchers and receiving concerned messages. We must prevent any message from
 * <B>coming in between the beginning and the end of a watcher construction</B>.
 */
class MarketMonitor {

    /**
     * A queue that guarantees the order of market messages.
     */
    private final Queue<Market> consumingMarkets = new ConcurrentLinkedQueue<>();

    /**
     * Concurrency control on async queue polling.
     * This field could also serve as an approximate queue size.
     */
    private final AtomicInteger cnt = new AtomicInteger();

    private final Queue<MarketWatcher> watchers = new ConcurrentLinkedQueue<>();

    /**
     * Register a market message into this monitor and ensureConsume.
     * This method itself must be fast and not block, thus ensureConsume is called asynchronously.
     */
    void accept(Market market) {
        consumingMarkets.offer(market);
        if (cnt.getAndIncrement() == 0) {
            CompletableFuture.runAsync(this::ensureConsume);
        }
    }

    /**
     * Consume market messages.
     */
    private void ensureConsume() {
        do { // always supposed to execute at least once
            for (; ; ) {
                Market m = consumingMarkets.poll();
                if (m == null)
                    break;
                informWatchers(m);
                cnt.decrementAndGet();
            }
        } while (cnt.get() > 0);
    }

    /**
     * Inform watchers of given market message.
     */
    private void informWatchers(Market market) {
        for (MarketWatcher watcher : watchers) {
            watcher.onMarketMsg(market);
        }
        watchers.removeIf(MarketWatcher::decayed);
    }

    void add(MarketWatcher watcher) { // insert at head
        watchers.offer(watcher);
    }
}
