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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import mekhq.campaign.Campaign;
import mekhq.campaign.personnel.skills.SkillType;
import mekhq.campaign.universe.Systems;
import mekhq.campaign.universe.TestSystems;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import testUtilities.MHQTestUtilities;

/**
 * Exercises the HTTP layer over a raw socket (so the {@code Host} header can be forged), with a direct executor
 * standing in for the EDT.
 */
class GmRpcServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MISSION_XML = "<mission type=\"mekhq.campaign.mission.Mission\"><name>Storyline</name>"
                                                    + "<scenarios><scenario type=\"mekhq.campaign.mission.Scenario\">"
                                                    + "<name>Ambush</name></scenario></scenarios></mission>";

    private record Response(int status, String headers, String body) {
        JsonNode json() throws IOException {
            return JSON.readTree(body);
        }
    }

    private Systems previousSystems;
    private Campaign campaign;
    private final AtomicReference<Optional<String>> busy = new AtomicReference<>(Optional.empty());
    private GmRpcServer server;
    private int port;

    @BeforeAll
    static void setUpAll() {
        SkillType.initializeTypes();
    }

    @BeforeEach
    void setUp() throws IOException {
        previousSystems = Systems.getInstance();
        campaign = MHQTestUtilities.getTestCampaign();
        Systems.setInstance(TestSystems.getInstance());
        server = new GmRpcServer();
        server.start(0, () -> campaign, new EdtBridge(Runnable::run, busy::get, server::refreshSnapshot));
        server.refreshSnapshot();
        port = server.getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop();
        Systems.setInstance(previousSystems);
    }

    private Response request(String method, String path, String host, String extraHeaders, String body)
          throws IOException {
        byte[] payload = (body == null) ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        StringBuilder head = new StringBuilder();
        head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        head.append("Host: ").append(host).append("\r\n");
        head.append("Connection: close\r\n");
        if (body != null) {
            head.append("Content-Length: ").append(payload.length).append("\r\n");
        }
        head.append(extraHeaders);
        head.append("\r\n");
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(payload);
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            in.transferTo(all);
            String raw = all.toString(StandardCharsets.UTF_8);
            int split = raw.indexOf("\r\n\r\n");
            String headers = raw.substring(0, split);
            int status = Integer.parseInt(headers.split(" ", 3)[1]);
            return new Response(status, headers, raw.substring(split + 4));
        }
    }

    private Response get(String path) throws IOException {
        return request("GET", path, "127.0.0.1:" + port, "", null);
    }

    private Response post(String path, String xml) throws IOException {
        return request("POST", path, "127.0.0.1:" + port,
              "X-MekHQ-RPC: 1\r\nContent-Type: application/xml; charset=UTF-8\r\n", xml);
    }

    @Test
    void status() throws IOException {
        Response response = get("/status");
        assertEquals(200, response.status());
        assertTrue(response.headers().contains("application/json"), response.headers());
        JsonNode json = response.json();
        assertTrue(json.get("alive").asBoolean());
        assertEquals(1, json.get("rpc").asInt());
        assertEquals(campaign.getName(), json.get("campaign").isNull() ? null : json.get("campaign").asText());
        assertEquals(campaign.getLocalDate().toString(), json.get("date").asText());
    }

    @Test
    void localhostHostAccepted() throws IOException {
        assertEquals(200, request("GET", "/status", "localhost:" + port, "", null).status());
    }

    @Test
    void foreignHostRejected() throws IOException {
        Response response = request("GET", "/status", "evil.example:" + port, "", null);
        assertEquals(403, response.status());
        assertNotNull(response.json().get("error"));
        assertEquals(403, request("GET", "/status", "127.0.0.1:1", "", null).status());
    }

    @Test
    void unknownPathAndWrongMethod() throws IOException {
        assertEquals(404, get("/nope").status());
        Response wrongMethod = get("/import/mission");
        assertEquals(405, wrongMethod.status());
        assertTrue(wrongMethod.headers().contains("Allow: POST"), wrongMethod.headers());
    }

    @Test
    void campaignXml() throws IOException {
        Response response = get("/campaign.xml");
        assertEquals(200, response.status(), response.body());
        assertTrue(response.headers().contains("application/xml"), response.headers());
        assertTrue(response.body().startsWith("<?xml"));
        assertTrue(response.body().contains("<campaign"));
    }

    @Test
    void postWithoutRpcHeaderRejected() throws IOException {
        Response response = request("POST", "/import/mission", "127.0.0.1:" + port,
              "Content-Type: application/xml\r\n", MISSION_XML);
        assertEquals(403, response.status());
        assertEquals(0, campaign.getMissions().size());
    }

    @Test
    void postWithWrongContentTypeRejected() throws IOException {
        Response response = request("POST", "/import/mission", "127.0.0.1:" + port,
              "X-MekHQ-RPC: 1\r\nContent-Type: text/plain\r\n", MISSION_XML);
        assertEquals(415, response.status());
        assertEquals(0, campaign.getMissions().size());
    }

    @Test
    void oversizedBodyRejected() throws IOException {
        String big = "<mission>" + "x".repeat(GmRpcServer.MAX_BODY_BYTES) + "</mission>";
        Response response = post("/import/mission", big);
        assertEquals(413, response.status());
    }

    @Test
    void importMissionThenScenario() throws IOException {
        Response response = post("/import/mission", MISSION_XML);
        assertEquals(200, response.status(), response.body());
        JsonNode json = response.json();
        int missionId = json.get("missionId").asInt();
        assertEquals("Storyline", campaign.getMission(missionId).getName());
        assertEquals(1, json.get("scenarioIds").size());
        assertTrue(json.get("botForces").isArray());

        Response scenario = post("/import/scenario?mission=" + missionId,
              "<scenario type=\"mekhq.campaign.mission.Scenario\"><name>Second</name></scenario>");
        assertEquals(200, scenario.status(), scenario.body());
        assertEquals(missionId, scenario.json().get("missionId").asInt());
        assertEquals(2, campaign.getMission(missionId).getScenarios().size());
    }

    @Test
    void importScenarioErrors() throws IOException {
        String xml = "<scenario type=\"mekhq.campaign.mission.Scenario\"><name>S</name></scenario>";
        assertEquals(400, post("/import/scenario", xml).status());
        assertEquals(400, post("/import/scenario?mission=abc", xml).status());
        assertEquals(404, post("/import/scenario?mission=99", xml).status());
    }

    @Test
    void validationErrorIs400() throws IOException {
        Response response = post("/import/mission", "<mission><name>No type</name></mission>");
        assertEquals(400, response.status());
        assertTrue(response.json().get("error").asText().contains("type"));
    }

    @Test
    void bindsToLoopbackOnly() {
        assertTrue(server.getAddress().getAddress().isLoopbackAddress(), String.valueOf(server.getAddress()));
    }

    @Test
    void emptyBodyRejected() throws IOException {
        Response response = post("/import/mission", "");
        assertEquals(400, response.status());
        assertEquals(0, campaign.getMissions().size());
    }

    @Test
    void largeBodyRejectedEarlyStillGetsResponse() throws IOException {
        String big = "x".repeat(1024 * 1024);
        Response badHost = request("POST", "/import/mission", "evil.example:" + port,
              "X-MekHQ-RPC: 1\r\nContent-Type: application/xml\r\n", big);
        assertEquals(403, badHost.status());
        assertNotNull(badHost.json().get("error"));
        assertEquals(405, post("/status", big).status());
        assertEquals(404, post("/nope", big).status());
        assertEquals(0, campaign.getMissions().size());
    }

    @Test
    void busyCampaignXmlIs409WithReason() throws IOException {
        busy.set(Optional.of("a campaign is loading"));
        Response response = get("/campaign.xml");
        assertEquals(409, response.status());
        assertEquals("a campaign is loading", response.json().get("busy").asText());
    }

    @Test
    void statusNeverWaitsOnEdt() throws Exception {
        // Swap in a server whose EDT never runs anything
        server.stop();
        List<Runnable> queued = new CopyOnWriteArrayList<>();
        server = new GmRpcServer();
        server.edtTimeout = Duration.ofSeconds(2);
        server.start(0, () -> campaign, new EdtBridge(queued::add, Optional::empty, null));
        server.refreshSnapshot();
        port = server.getPort();

        ExecutorService clients = Executors.newFixedThreadPool(GmRpcServer.EDT_SLOTS);
        try {
            List<Future<Response>> pending = new ArrayList<>();
            for (int i = 0; i < GmRpcServer.EDT_SLOTS; i++) {
                pending.add(clients.submit(() -> get("/campaign.xml")));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((queued.size() < GmRpcServer.EDT_SLOTS) && (System.nanoTime() < deadline)) {
                Thread.sleep(10);
            }
            assertEquals(GmRpcServer.EDT_SLOTS, queued.size());

            // Every EDT slot is taken: another EDT-bound request is refused at once, /status still answers
            long start = System.nanoTime();
            Response overflow = get("/campaign.xml");
            assertEquals(503, overflow.status());
            Response status = get("/status");
            assertEquals(200, status.status());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1000);
            for (Future<Response> future : pending) {
                assertFalse(future.isDone(), "EDT-bound request must still be waiting");
            }

            // The EDT never starts them: they time out with 503
            for (Future<Response> future : pending) {
                assertEquals(503, future.get(10, TimeUnit.SECONDS).status());
            }
        } finally {
            clients.shutdownNow();
        }
    }

    @Test
    void busyIs409WithReason() throws IOException {
        busy.set(Optional.of("modal dialog open: Campaign Options"));
        Response response = post("/import/mission", MISSION_XML);
        assertEquals(409, response.status());
        assertEquals("modal dialog open: Campaign Options", response.json().get("busy").asText());
        assertEquals(0, campaign.getMissions().size());
        // status never consults the EDT
        assertEquals(200, get("/status").status());
    }
}
