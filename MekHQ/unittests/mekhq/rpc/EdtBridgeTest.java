/*
 * Copyright (C) 2026 The MegaMek Team. All Rights Reserved.
 *
 * This file is part of MekHQ.
 *
 * MekHQ is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License (GPL),
 * version 3 or (at your option) any later version,
 * as published by the Free Software Foundation.
 *
 * MekHQ is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty
 * of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * A copy of the GPL should have been included with this project;
 * if not, see <https://www.gnu.org/licenses/>.
 *
 * NOTICE: The MegaMek organization is a non-profit group of volunteers
 * creating free software for the BattleTech community.
 *
 * MechWarrior, BattleMech, `Mech and AeroTech are registered trademarks
 * of The Topps Company, Inc. All Rights Reserved.
 *
 * Catalyst Game Labs and the Catalyst Game Labs logo are trademarks of
 * InMediaRes Productions, LLC.
 *
 * MechWarrior Copyright Microsoft Corporation. MekHQ was created under
 * Microsoft's "Game Content Usage Rules"
 * <https://www.xbox.com/en-US/developers/rules> and it is not endorsed by or
 * affiliated with Microsoft.
 */
package mekhq.rpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

class EdtBridgeTest {
    private static final Duration SHORT = Duration.ofMillis(100);

    @Test
    void returnsResultAndRunsOnSuccess() throws Exception {
        AtomicInteger successes = new AtomicInteger();
        EdtBridge bridge = new EdtBridge(Runnable::run, Optional::empty, successes::incrementAndGet);

        assertEquals(42, bridge.call(() -> 42, SHORT));
        assertEquals(1, successes.get());
    }

    @Test
    void busyReasonSkipsWork() {
        AtomicBoolean ran = new AtomicBoolean();
        AtomicInteger successes = new AtomicInteger();
        EdtBridge bridge = new EdtBridge(Runnable::run, () -> Optional.of("modal dialog open: Options"),
              successes::incrementAndGet);

        BusyException ex = assertThrows(BusyException.class, () -> bridge.call(() -> {
            ran.set(true);
            return 1;
        }, SHORT));
        assertEquals(409, ex.getStatus());
        assertEquals("modal dialog open: Options", ex.getReason());
        assertFalse(ran.get());
        assertEquals(0, successes.get());
    }

    @Test
    void timeoutBeforeStartCancelsWork() {
        List<Runnable> queued = new ArrayList<>();
        AtomicBoolean ran = new AtomicBoolean();
        EdtBridge bridge = new EdtBridge(queued::add, Optional::empty, null);

        RpcException ex = assertThrows(RpcException.class, () -> bridge.call(() -> {
            ran.set(true);
            return 1;
        }, SHORT));
        assertEquals(503, ex.getStatus());

        // The EDT finally gets round to the job: it must not run
        assertEquals(1, queued.size());
        queued.getFirst().run();
        assertFalse(ran.get());
    }

    @Test
    void interruptBeforeStartCancelsWork() throws Exception {
        List<Runnable> queued = new CopyOnWriteArrayList<>();
        AtomicBoolean ran = new AtomicBoolean();
        EdtBridge bridge = new EdtBridge(queued::add, Optional::empty, null);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicBoolean interruptFlag = new AtomicBoolean();

        Thread caller = new Thread(() -> {
            try {
                bridge.call(() -> {
                    ran.set(true);
                    return 1;
                }, Duration.ofSeconds(30));
            } catch (Throwable throwable) {
                thrown.set(throwable);
            }
            interruptFlag.set(Thread.currentThread().isInterrupted());
        });
        caller.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queued.isEmpty() && (System.nanoTime() < deadline)) {
            Thread.onSpinWait();
        }
        assertEquals(1, queued.size());
        caller.interrupt();
        caller.join(5_000);
        assertFalse(caller.isAlive());

        RpcException ex = assertInstanceOf(RpcException.class, thrown.get());
        assertEquals(503, ex.getStatus());
        assertTrue(interruptFlag.get(), "interrupt flag must be restored");
        // The EDT finally gets round to the job: it must not run
        queued.getFirst().run();
        assertFalse(ran.get());
    }

    @Test
    void interruptAfterStartWaitsForCompletion() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        EdtBridge bridge = new EdtBridge(runnable -> new Thread(runnable).start(), () -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return Optional.empty();
        }, null);
        AtomicReference<Object> outcome = new AtomicReference<>();
        AtomicBoolean interruptFlag = new AtomicBoolean();

        Thread caller = new Thread(() -> {
            try {
                outcome.set(bridge.call(() -> "done", Duration.ofSeconds(30)));
            } catch (Throwable throwable) {
                outcome.set(throwable);
            }
            interruptFlag.set(Thread.currentThread().isInterrupted());
        });
        caller.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));
        caller.interrupt();
        Thread.sleep(200);
        assertTrue(caller.isAlive(), "caller must keep waiting for a job that already started");
        release.countDown();
        caller.join(5_000);
        assertEquals("done", outcome.get());
        assertTrue(interruptFlag.get(), "interrupt flag must be restored");
    }

    @Test
    void timeoutAfterStartWaitsForCompletion() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Duration timeout = Duration.ofMillis(300);
        // The busy check runs right after the job is claimed: hold the job there until well past the timeout
        EdtBridge bridge = new EdtBridge(runnable -> new Thread(runnable).start(), () -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return Optional.empty();
        }, null);

        CompletableFuture<String> result = CompletableFuture.supplyAsync(() -> {
            try {
                return bridge.call(() -> "done", timeout);
            } catch (Exception ex) {
                throw new CompletionException(ex);
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        Thread.sleep(timeout.toMillis() * 2);
        assertFalse(result.isDone(), "caller must keep waiting for a job that already started");
        release.countDown();
        assertEquals("done", result.get(5, TimeUnit.SECONDS));
    }

    @Test
    void exceptionInWorkIsPropagatedNotThrownOnEdt() {
        IllegalStateException boom = new IllegalStateException("boom");
        AtomicInteger successes = new AtomicInteger();
        // A direct executor: anything escaping the queued runnable would surface here instead of in call()'s result
        EdtBridge bridge = new EdtBridge(Runnable::run, Optional::empty, successes::incrementAndGet);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> bridge.call(() -> {
            throw boom;
        }, SHORT));
        assertSame(boom, thrown);
        assertEquals(0, successes.get());
    }

    @Test
    void errorInWorkBecomes500() {
        EdtBridge bridge = new EdtBridge(Runnable::run, Optional::empty, null);

        RpcException thrown = assertThrows(RpcException.class, () -> bridge.call(() -> {
            throw new AssertionError("bad");
        }, SHORT));
        assertEquals(500, thrown.getStatus());
    }

    @Test
    void rpcExceptionFromWorkKeepsStatus() {
        EdtBridge bridge = new EdtBridge(Runnable::run, Optional::empty, null);

        RpcException thrown = assertThrows(RpcException.class, () -> bridge.call(() -> {
            throw new RpcException(404, "nope");
        }, SHORT));
        assertEquals(404, thrown.getStatus());
    }
}
