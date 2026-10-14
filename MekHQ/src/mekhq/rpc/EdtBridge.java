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

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.swing.SwingUtilities;

/**
 * Runs RPC work on the Swing Event Dispatch Thread (where all campaign mutation happens) and hands the result back to
 * the calling HTTP worker thread.
 *
 * <p>Each call is queued with {@code invokeLater}. When the queued runnable starts it first checks the busy
 * supplier; if MekHQ reports a busy reason the work is skipped and a {@link BusyException} is returned instead. If
 * the EDT has not picked the work up before the timeout, the work is cancelled and never runs (HTTP 503). Once the
 * work has started, the caller waits for it to finish regardless of the timeout, so a mutation is never reported as
 * failed after it has actually happened.</p>
 *
 * <p>Every {@link Throwable} thrown by the work is captured and rethrown on the caller's thread, so nothing reaches
 * MekHQ's default uncaught-exception handler (which would open an error dialog).</p>
 */
public class EdtBridge {
    private static final int NEW = 0;
    private static final int RUNNING = 1;
    private static final int CANCELLED = 2;

    private final Executor edt;
    private final Supplier<Optional<String>> busyReason;
    private final Runnable onSuccess;

    /**
     * Creates a bridge that posts work to the real Swing EDT.
     *
     * @param busyReason evaluated on the EDT before each job; a present value aborts the job with that reason
     * @param onSuccess  run on the EDT after each successful job (may be {@code null})
     */
    public EdtBridge(Supplier<Optional<String>> busyReason, Runnable onSuccess) {
        this(SwingUtilities::invokeLater, busyReason, onSuccess);
    }

    /**
     * Creates a bridge that posts work to the given executor, which stands in for the EDT (used by tests).
     */
    public EdtBridge(Executor edt, Supplier<Optional<String>> busyReason, Runnable onSuccess) {
        this.edt = edt;
        this.busyReason = busyReason;
        this.onSuccess = onSuccess;
    }

    /**
     * Runs {@code work} on the EDT and returns its result.
     *
     * @param work    the job to run
     * @param timeout how long to wait for the EDT to start the job
     *
     * @return the job's result
     *
     * @throws BusyException        if MekHQ reported a busy reason
     * @throws RpcException         503 if the job was not started within {@code timeout} or the caller was
     *                              interrupted before it started, or whatever the job threw
     * @throws Exception            any other exception thrown by the job
     *
     * <p>If the calling thread is interrupted before the job starts, the job is cancelled (it never runs) and a 503 is
     * thrown; once the job has started, interrupts are deferred until it finishes.</p>
     */
    public <T> T call(Callable<T> work, Duration timeout) throws Exception {
        final AtomicInteger state = new AtomicInteger(NEW);
        final CompletableFuture<T> future = new CompletableFuture<>();

        edt.execute(() -> {
            if (!state.compareAndSet(NEW, RUNNING)) {
                return;
            }
            try {
                Optional<String> busy = busyReason.get();
                if (busy.isPresent()) {
                    future.completeExceptionally(new BusyException(busy.get()));
                    return;
                }
                T result = work.call();
                if (onSuccess != null) {
                    onSuccess.run();
                }
                future.complete(result);
            } catch (Throwable throwable) {
                future.completeExceptionally(throwable);
            }
        });

        try {
            try {
                return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                if (state.compareAndSet(NEW, CANCELLED)) {
                    throw new RpcException(503,
                          "MekHQ did not start the request within " + timeout.toSeconds() + " s (timed out)");
                }
                // Already running: never abandon a job that may be mutating the campaign
                return getUninterruptibly(future);
            } catch (InterruptedException ex) {
                if (state.compareAndSet(NEW, CANCELLED)) {
                    Thread.currentThread().interrupt();
                    throw new RpcException(503, "Request cancelled before MekHQ started it (interrupted)");
                }
                // Already running: report its real outcome rather than "not done" (the flag is restored after)
                try {
                    return getUninterruptibly(future);
                } finally {
                    Thread.currentThread().interrupt();
                }
            }
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw new RpcException(500, String.valueOf(cause), cause);
        }
    }

    /**
     * Waits for a job that has already started, ignoring interrupts (the job is bounded by the EDT work itself) and
     * restoring the interrupt flag afterwards.
     */
    private static <T> T getUninterruptibly(CompletableFuture<T> future) throws ExecutionException {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return future.get();
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
