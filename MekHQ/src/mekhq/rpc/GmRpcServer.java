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

import java.awt.Dialog;
import java.awt.Window;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import javax.swing.JFrame;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import megamek.common.event.Subscribe;
import megamek.logging.MMLogger;
import mekhq.MekHQ;
import mekhq.campaign.Campaign;
import mekhq.campaign.events.NewDayEvent;
import mekhq.gui.CampaignGUI;
import mekhq.gui.dialog.DataLoadingDialog;

/**
 * Embedded localhost HTTP server that lets an external game-master tool read the live campaign and inject hand-authored
 * missions and scenarios into it.
 *
 * <p>The server is off unless the JVM is started with {@code -Dmekhq.rpc.port=<port>}. It binds to the loopback
 * address only, rejects requests whose {@code Host} header is not {@code 127.0.0.1:<port>} or
 * {@code localhost:<port>} (DNS rebinding), and requires every POST to carry the header {@code X-MekHQ-RPC: 1} and
 * {@code Content-Type: application/xml} (which a browser cannot send cross-origin without a preflight).</p>
 *
 * <p>Endpoints:</p>
 * <ul>
 *     <li>{@code GET /status} - liveness plus the campaign name and date; never waits on the EDT</li>
 *     <li>{@code GET /campaign.xml} - the campaign serialized exactly as in a save file (uncompressed)</li>
 *     <li>{@code POST /import/mission} - import a {@code <mission>} fragment (see {@link FragmentImporter})</li>
 *     <li>{@code POST /import/scenario?mission=<id>} - import a {@code <scenario>} fragment into a mission</li>
 * </ul>
 *
 * <p>All campaign access happens on the EDT through an {@link EdtBridge}, which refuses work while a modal dialog is
 * open, while a campaign is being loaded, while no campaign window is showing, or while a MegaMek game is hosted. At
 * most {@code THREADS - 1} requests wait on the EDT at once, so one worker always stays free for {@code /status}.</p>
 */
public class GmRpcServer {
    private static final MMLogger LOGGER = MMLogger.create(GmRpcServer.class);

    /** System property holding the port to listen on; the server is disabled when it is absent. */
    public static final String PORT_PROPERTY = "mekhq.rpc.port";
    /** Protocol version reported by {@code /status}. */
    public static final int RPC_VERSION = 1;
    static final String AUTH_HEADER = "X-MekHQ-RPC";
    static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    private static final long MAX_DRAIN_BYTES = 32L * 1024 * 1024;
    static final Duration EDT_TIMEOUT = Duration.ofSeconds(30);
    private static final int THREADS = 4;
    /** EDT-bound requests allowed at once; the remaining worker is kept free for {@code /status}. */
    static final int EDT_SLOTS = THREADS - 1;
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Snapshot(String campaign, String date) {
    }

    private HttpServer server;
    private ExecutorService pool;
    private EdtBridge bridge;
    private Supplier<Campaign> campaignSupplier;
    private boolean eventHandlerRegistered;
    private volatile Snapshot snapshot = new Snapshot(null, null);
    private final Semaphore edtSlots = new Semaphore(EDT_SLOTS);
    /** How long to wait for the EDT to start a request; only changed by tests. */
    volatile Duration edtTimeout = EDT_TIMEOUT;

    /**
     * Starts the server for the given MekHQ instance if {@value #PORT_PROPERTY} is set. Must be called on the EDT.
     * Calling it again while running only refreshes the status snapshot. Never throws: a failure is logged and MekHQ
     * continues without the server.
     */
    public synchronized void start(MekHQ app) {
        try {
            Integer port = Integer.getInteger(PORT_PROPERTY);
            if (port == null) {
                return;
            }
            if (server == null) {
                start(port,
                      app::getCampaign,
                      new EdtBridge(() -> busyReason(app), this::refreshSnapshot));
                MekHQ.registerHandler(this);
                eventHandlerRegistered = true;
            }
            refreshSnapshot();
        } catch (Throwable throwable) {
            LOGGER.error(throwable, "GM RPC server failed to start; continuing without it");
            stop();
        }
    }

    /**
     * Starts the server on {@code port} (0 picks a free port) with the given campaign source and EDT bridge. Used
     * directly by tests.
     */
    synchronized void start(int port, Supplier<Campaign> campaignSupplier, EdtBridge bridge) throws IOException {
        if (server != null) {
            return;
        }
        this.campaignSupplier = campaignSupplier;
        this.bridge = bridge;
        HttpServer newServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        pool = Executors.newFixedThreadPool(THREADS, runnable -> {
            Thread thread = new Thread(runnable, "GmRpcServer-worker");
            thread.setDaemon(true);
            return thread;
        });
        newServer.setExecutor(pool);
        newServer.createContext("/", this::handle);
        newServer.start();
        server = newServer;
        LOGGER.info("GM RPC server listening on {}", newServer.getAddress());
    }

    /**
     * Stops the server if it is running. Safe to call at any time.
     */
    public synchronized void stop() {
        if (eventHandlerRegistered) {
            MekHQ.unregisterHandler(this);
            eventHandlerRegistered = false;
        }
        if (server != null) {
            server.stop(0);
            server = null;
            LOGGER.info("GM RPC server stopped");
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
        snapshot = new Snapshot(null, null);
    }

    /**
     * @return the port actually bound, or -1 when not running
     */
    synchronized int getPort() {
        return (server == null) ? -1 : server.getAddress().getPort();
    }

    /**
     * @return the address actually bound, or {@code null} when not running
     */
    synchronized InetSocketAddress getAddress() {
        return (server == null) ? null : server.getAddress();
    }

    @Subscribe
    public void handleNewDay(NewDayEvent event) {
        refreshSnapshot();
    }

    /**
     * Refreshes the name/date snapshot reported by {@code /status}. Must be called on the EDT.
     */
    void refreshSnapshot() {
        try {
            Supplier<Campaign> supplier = campaignSupplier;
            Campaign campaign = (supplier == null) ? null : supplier.get();
            if (campaign != null) {
                LocalDate date = campaign.getLocalDate();
                snapshot = new Snapshot(campaign.getName(), (date == null) ? null : date.toString());
            }
        } catch (Throwable throwable) {
            LOGGER.warn(throwable, "GM RPC could not refresh its status snapshot");
        }
    }

    /**
     * Determines whether MekHQ is in a state where RPC work must not run. Must be called on the EDT.
     */
    static Optional<String> busyReason(MekHQ app) {
        if (app.getMyServer() != null) {
            return Optional.of("a MegaMek game is being hosted");
        }
        CampaignGUI gui = app.getCampaigngui();
        JFrame frame = (gui == null) ? null : gui.getFrame();
        if ((frame == null) || !frame.isDisplayable()) {
            return Optional.of("no campaign window is open");
        }
        for (Window window : Window.getWindows()) {
            // Not modal: the old campaign window stays up while the new campaign loads, then is replaced
            if ((window instanceof DataLoadingDialog) && window.isShowing()) {
                return Optional.of("a campaign is loading");
            }
        }
        for (Window window : Window.getWindows()) {
            if ((window instanceof Dialog dialog) && dialog.isModal() && dialog.isShowing()) {
                String title = dialog.getTitle();
                return Optional.of("modal dialog open: "
                                         + (((title == null) || title.isBlank()) ? "(untitled)" : title));
            }
        }
        return Optional.empty();
    }

    // region HTTP handling
    private void handle(HttpExchange exchange) {
        try {
            try {
                route(exchange);
            } catch (BusyException ex) {
                Map<String, Object> body = errorBody(ex.getMessage());
                body.put("busy", ex.getReason());
                sendJson(exchange, ex.getStatus(), body);
            } catch (RpcException ex) {
                if (ex.getStatus() >= 500) {
                    LOGGER.error(ex, "GM RPC request failed: {}", ex.getMessage());
                }
                sendJson(exchange, ex.getStatus(), errorBody(ex.getMessage()));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                sendJson(exchange, 503, errorBody("Interrupted"));
            } catch (Throwable throwable) {
                LOGGER.error(throwable, "GM RPC request failed");
                sendJson(exchange, 500, errorBody(String.valueOf(throwable)));
            }
        } catch (Throwable throwable) {
            LOGGER.warn(throwable, "GM RPC could not send a response");
        } finally {
            exchange.close();
        }
    }

    private void route(HttpExchange exchange) throws Exception {
        checkHost(exchange);
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        switch (path) {
            case "/status" -> {
                requireMethod(exchange, "GET");
                handleStatus(exchange);
            }
            case "/campaign.xml" -> {
                requireMethod(exchange, "GET");
                handleCampaignXml(exchange);
            }
            case "/import/mission" -> {
                requireMethod(exchange, "POST");
                byte[] body = readXmlBody(exchange);
                FragmentImporter.ImportResult result = callOnEdt(
                      () -> new FragmentImporter(campaignSupplier.get()).importMission(body));
                sendJson(exchange, 200, result);
            }
            case "/import/scenario" -> {
                requireMethod(exchange, "POST");
                byte[] body = readXmlBody(exchange);
                int missionId = parseMissionParameter(exchange.getRequestURI().getRawQuery());
                FragmentImporter.ImportResult result = callOnEdt(
                      () -> new FragmentImporter(campaignSupplier.get()).importScenario(missionId, body));
                sendJson(exchange, 200, result);
            }
            default -> throw new RpcException(404, "Unknown path " + path + " (" + method + ")");
        }
    }

    private void handleStatus(HttpExchange exchange) throws IOException {
        Snapshot current = snapshot;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("alive", true);
        body.put("rpc", RPC_VERSION);
        body.put("campaign", current.campaign());
        body.put("date", current.date());
        sendJson(exchange, 200, body);
    }

    private void handleCampaignXml(HttpExchange exchange) throws Exception {
        byte[] xml = callOnEdt(() -> {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(1 << 20);
            PrintWriter writer = new PrintWriter(new OutputStreamWriter(buffer, StandardCharsets.UTF_8));
            campaignSupplier.get().writeToXML(writer, false);
            writer.flush();
            if (writer.checkError()) {
                throw new RpcException(500, "Campaign serialization failed");
            }
            return buffer.toByteArray();
        });
        send(exchange, 200, "application/xml; charset=UTF-8", xml);
    }

    /**
     * Runs {@code work} through the bridge, refusing (503) rather than queueing when every EDT slot is taken.
     */
    private <T> T callOnEdt(Callable<T> work) throws Exception {
        if (!edtSlots.tryAcquire()) {
            throw new RpcException(503, "Too many concurrent RPC requests waiting on MekHQ; retry later");
        }
        try {
            return bridge.call(work, edtTimeout);
        } finally {
            edtSlots.release();
        }
    }

    private void checkHost(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        int port = exchange.getLocalAddress().getPort();
        if ((host == null)
                  || !(host.equalsIgnoreCase("127.0.0.1:" + port) || host.equalsIgnoreCase("localhost:" + port))) {
            throw new RpcException(403, "Forbidden Host header: " + host);
        }
    }

    private static void requireMethod(HttpExchange exchange, String method) {
        if (!exchange.getRequestMethod().equalsIgnoreCase(method)) {
            exchange.getResponseHeaders().set("Allow", method);
            throw new RpcException(405, "Method " + exchange.getRequestMethod() + " not allowed; use " + method);
        }
    }

    private static byte[] readXmlBody(HttpExchange exchange) throws IOException {
        // Whatever is left unread is drained by send() before the response goes out
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            throw new RpcException(413, "Body larger than " + MAX_BODY_BYTES + " bytes");
        }
        String auth = exchange.getRequestHeaders().getFirst(AUTH_HEADER);
        if ((auth == null) || !auth.trim().equals("1")) {
            throw new RpcException(403, "Missing header " + AUTH_HEADER + ": 1");
        }
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        String mediaType = (contentType == null) ? "" : contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (!mediaType.equals("application/xml")) {
            throw new RpcException(415, "Content-Type must be application/xml, got " + contentType);
        }
        if (body.length == 0) {
            throw new RpcException(400, "Empty body");
        }
        return body;
    }

    static int parseMissionParameter(String rawQuery) {
        if (rawQuery != null) {
            for (String pair : rawQuery.split("&")) {
                if (pair.startsWith("mission=")) {
                    try {
                        return Integer.parseInt(pair.substring("mission=".length()).trim());
                    } catch (NumberFormatException ex) {
                        throw new RpcException(400, "Query parameter 'mission' must be an integer");
                    }
                }
            }
        }
        throw new RpcException(400, "Missing query parameter 'mission'");
    }

    private static Map<String, Object> errorBody(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        return body;
    }

    private static void sendJson(HttpExchange exchange, int status, Object body) throws IOException {
        send(exchange, status, "application/json; charset=UTF-8", JSON.writeValueAsBytes(body));
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] bytes)
          throws IOException {
        if (exchange.getResponseCode() != -1) {
            return; // headers already sent; nothing more we can do
        }
        drainRequestBody(exchange);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
    /**
     * Reads (bounded) whatever request body is still unread. Every response goes through here, so a request rejected
     * before its body was read (bad Host, wrong method, unknown path, 413, ...) still gets our response rather than a
     * connection reset; the JDK server itself drains only 64 KiB when the exchange closes.
     */
    private static void drainRequestBody(HttpExchange exchange) {
        try {
            InputStream in = exchange.getRequestBody();
            long drained = 0;
            byte[] scratch = new byte[64 * 1024];
            int read;
            while ((drained < MAX_DRAIN_BYTES) && ((read = in.read(scratch)) != -1)) {
                drained += read;
            }
        } catch (IOException ignored) {
            // Client went away or the stream is already closed: nothing left to drain
        }
    }
    // endregion HTTP handling
}
