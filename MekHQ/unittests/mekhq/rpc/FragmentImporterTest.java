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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

import megamek.common.loaders.MekSummaryCache;
import mekhq.campaign.Campaign;
import mekhq.campaign.mission.Contract;
import mekhq.campaign.mission.Mission;
import mekhq.campaign.mission.Scenario;
import mekhq.campaign.mission.enums.MissionStatus;
import mekhq.campaign.mission.enums.ScenarioStatus;
import mekhq.campaign.universe.Systems;
import mekhq.campaign.universe.TestSystems;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import testUtilities.MHQTestUtilities;

class FragmentImporterTest {
    private static final String MISSION = "mekhq.campaign.mission.Mission";
    private static final String CONTRACT = "mekhq.campaign.mission.Contract";
    private static final String SCENARIO = "mekhq.campaign.mission.Scenario";

    private Systems previousSystems;
    private Campaign campaign;
    private FragmentImporter importer;

    @BeforeEach
    void setUp() {
        previousSystems = Systems.getInstance();
        campaign = MHQTestUtilities.getTestCampaign();
        // Mission.getSystem() resolves through the global registry; point it at the test systems (Galatea)
        Systems.setInstance(TestSystems.getInstance());
        importer = new FragmentImporter(campaign);
    }

    @AfterEach
    void tearDown() {
        Systems.setInstance(previousSystems);
    }

    private static byte[] bytes(String xml) {
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    private static String scenario(String type, String extra) {
        String typeAttribute = (type == null) ? "" : " type=\"" + type + "\"";
        return "<scenario" + typeAttribute + "><id>1</id><name>Ambush at the Ford</name>"
                     + "<desc>Raiders hit the convoy.</desc><linkedScenarioID>7</linkedScenarioID>"
                     + extra + "</scenario>";
    }

    private static String mission(String type, String body) {
        String typeAttribute = (type == null) ? "" : " type=\"" + type + "\"";
        return "<mission" + typeAttribute + "><id>1</id><name>Storyline</name><systemId>Galatea</systemId>"
                     + body + "</mission>";
    }

    private static String botForce(String name, String entities) {
        return "<botForce><name>" + name + "</name><team>2</team><entities>" + entities + "</entities></botForce>";
    }

    private static final String UNKNOWN_UNIT = "<entity chassis=\"Nonexistent\" model=\"XX-0\" type=\"Biped\"/>";

    private Mission addExistingMission() {
        Mission existing = new Mission("Existing");
        existing.setSystemId("Galatea");
        campaign.addMission(existing);
        Scenario existingScenario = new Scenario("Existing scenario");
        existingScenario.setDate(campaign.getLocalDate());
        campaign.addScenario(existingScenario, existing, true);
        return existing;
    }

    private void assertUnchanged(int missions, int scenarios) {
        assertEquals(missions, campaign.getMissions().size());
        assertEquals(scenarios, campaign.getScenarios().size());
    }

    @Test
    void nestedScenarioGetsFreshIdsAndMissionId() {
        Mission existing = addExistingMission();
        Scenario existingScenario = existing.getScenarios().getFirst();
        assertEquals(1, existing.getId());
        assertEquals(1, existingScenario.getId());

        FragmentImporter.ImportResult result = importer.importMission(bytes(
              mission(MISSION, "<scenarios>" + scenario(SCENARIO, "") + "</scenarios>")));

        // Fragment ids (1 / 1) collide with the existing ones and must be ignored
        assertNotEquals(existing.getId(), result.missionId());
        assertSame(existing, campaign.getMission(1));
        assertSame(existingScenario, campaign.getScenario(1));
        assertEquals("Existing", campaign.getMission(1).getName());
        assertEquals(2, campaign.getMissions().size());

        Mission imported = campaign.getMission(result.missionId());
        assertNotNull(imported);
        assertEquals("Storyline", imported.getName());
        assertEquals(1, result.scenarioIds().size());
        int scenarioId = result.scenarioIds().getFirst();
        assertNotEquals(existingScenario.getId(), scenarioId);
        Scenario scenario = campaign.getScenario(scenarioId);
        assertNotNull(scenario);
        assertEquals(List.of(scenario), imported.getScenarios());
        assertEquals(imported.getId(), scenario.getMissionId());
        assertEquals(ScenarioStatus.CURRENT, scenario.getStatus());
        assertEquals(campaign.getLocalDate(), scenario.getDate());
        assertEquals(0, scenario.getLinkedScenario());
        assertTrue(result.botForces().isEmpty());
    }

    @Test
    void missionWithoutScenarios() {
        FragmentImporter.ImportResult result = importer.importMission(bytes(mission(MISSION, "")));
        assertTrue(result.scenarioIds().isEmpty());
        assertEquals("Galatea", campaign.getMission(result.missionId()).getSystem().getId());
    }

    @Test
    void explicitScenarioDateIsKept() {
        FragmentImporter.ImportResult result = importer.importMission(bytes(
              mission(MISSION, "<scenarios>" + scenario(SCENARIO, "<date>3067-02-03</date>") + "</scenarios>")));
        assertEquals(LocalDate.of(3067, 2, 3), campaign.getScenario(result.scenarioIds().getFirst()).getDate());
    }

    @Test
    void missingRootTypeRejected() {
        addExistingMission();
        RpcException ex = assertThrows(RpcException.class,
              () -> importer.importMission(bytes(mission(null, ""))));
        assertEquals(400, ex.getStatus());
        assertUnchanged(1, 1);
    }

    @Test
    void forbiddenRootTypeRejected() {
        addExistingMission();
        for (String type : List.of("java.lang.Object", "mekhq.campaign.mission.AtBContract", SCENARIO)) {
            RpcException ex = assertThrows(RpcException.class,
                  () -> importer.importMission(bytes(mission(type, ""))), type);
            assertEquals(400, ex.getStatus());
        }
        assertUnchanged(1, 1);
    }

    @Test
    void nestedScenarioWithoutOrForbiddenTypeRejected() {
        addExistingMission();
        for (String type : new String[] { null, "mekhq.campaign.mission.AtBDynamicScenario",
                                          "mekhq.campaign.mission.AtBScenario", "java.lang.Object" }) {
            RpcException ex = assertThrows(RpcException.class, () -> importer.importMission(bytes(
                  mission(MISSION, "<scenarios>" + scenario(type, "") + "</scenarios>"))), String.valueOf(type));
            assertEquals(400, ex.getStatus());
        }
        assertUnchanged(1, 1);
    }

    @Test
    void wrongRootElementRejected() {
        RpcException ex = assertThrows(RpcException.class,
              () -> importer.importMission(bytes(scenario(SCENARIO, ""))));
        assertEquals(400, ex.getStatus());
        assertUnchanged(0, 0);
    }

    @Test
    void malformedXmlRejected() {
        RpcException ex = assertThrows(RpcException.class,
              () -> importer.importMission(bytes("<mission type=\"" + MISSION + "\"><name>")));
        assertEquals(400, ex.getStatus());
        assertUnchanged(0, 0);
    }

    @Test
    void blankNameRejected() {
        RpcException ex = assertThrows(RpcException.class, () -> importer.importMission(bytes(
              "<mission type=\"" + MISSION + "\"><systemId>Galatea</systemId></mission>")));
        assertEquals(400, ex.getStatus());
        assertUnchanged(0, 0);
    }

    @Test
    void contractWithoutDatesGetsDates() {
        FragmentImporter.ImportResult result = importer.importMission(bytes(
              mission(CONTRACT, "<employer>Federated Suns</employer><nMonths>3</nMonths>")));
        Contract contract = (Contract) campaign.getMission(result.missionId());
        LocalDate today = campaign.getLocalDate();
        assertEquals(today, contract.getStartDate());
        assertEquals(today.plusMonths(3), contract.getEndingDate());
        // Must not throw on the null-date path any more
        campaign.setHasActiveContract();
        assertTrue(contract.isActiveOn(today));
    }

    @Test
    void contractWithDatesKeepsThem() {
        FragmentImporter.ImportResult result = importer.importMission(bytes(
              mission(CONTRACT, "<nMonths>3</nMonths><startDate>3067-03-01</startDate>"
                                      + "<endDate>3067-06-01</endDate>")));
        Contract contract = (Contract) campaign.getMission(result.missionId());
        assertEquals(LocalDate.of(3067, 3, 1), contract.getStartDate());
        assertEquals(LocalDate.of(3067, 6, 1), contract.getEndingDate());
    }

    @Test
    void contractWithStartDateOnlyKeepsIt() {
        FragmentImporter.ImportResult result = importer.importMission(bytes(
              mission(CONTRACT, "<nMonths>3</nMonths><startDate>3067-09-01</startDate>")));
        Contract contract = (Contract) campaign.getMission(result.missionId());
        assertEquals(LocalDate.of(3067, 9, 1), contract.getStartDate());
        assertEquals(LocalDate.of(3067, 12, 1), contract.getEndingDate());
    }

    @Test
    void contractEndingBeforeItStartsRejected() {
        RpcException ex = assertThrows(RpcException.class, () -> importer.importMission(bytes(
              mission(CONTRACT, "<nMonths>3</nMonths><startDate>3067-06-01</startDate>"
                                      + "<endDate>3067-03-01</endDate>"))));
        assertEquals(400, ex.getStatus());
        assertUnchanged(0, 0);
    }

    @Test
    void closedMissionWithScenariosRejected() {
        RpcException ex = assertThrows(RpcException.class, () -> importer.importMission(bytes(
              mission(MISSION, "<status>SUCCESS</status><scenarios>" + scenario(SCENARIO, "")
                                     + "</scenarios>"))));
        assertEquals(400, ex.getStatus());
        assertUnchanged(0, 0);
    }

    @Test
    void closedMissionWithoutScenariosAccepted() {
        FragmentImporter.ImportResult result = importer.importMission(bytes(
              mission(MISSION, "<status>SUCCESS</status>")));
        assertTrue(campaign.getMission(result.missionId()).getStatus().isCompleted());
    }

    @Test
    void importScenarioIntoClosedMissionIs409() {
        Mission existing = addExistingMission();
        existing.setStatus(MissionStatus.FAILED);
        RpcException ex = assertThrows(RpcException.class,
              () -> importer.importScenario(existing.getId(), bytes(scenario(SCENARIO, ""))));
        assertEquals(409, ex.getStatus());
        assertUnchanged(1, 1);
    }

    @Test
    void unknownSystemDefaultsToCurrentSystem() {
        FragmentImporter.ImportResult result = importer.importMission(bytes(
              "<mission type=\"" + MISSION + "\"><name>Lost</name><systemId>Nowhere Special</systemId></mission>"));
        Mission mission = campaign.getMission(result.missionId());
        assertNotNull(mission.getSystem());
        assertEquals(campaign.getCurrentSystem().getId(), mission.getSystemId());
    }

    @Test
    void unresolvableBotForceUnitRejected() {
        addExistingMission();
        RpcException ex = assertThrows(RpcException.class, () -> importer.importMission(bytes(
              mission(MISSION, "<scenarios>" + scenario(SCENARIO, botForce("Raiders", UNKNOWN_UNIT))
                                     + "</scenarios>"))));
        assertEquals(400, ex.getStatus());
        assertTrue(ex.getMessage().contains("Raiders"), ex.getMessage());
        assertUnchanged(1, 1);
    }

    @Test
    void emptyBotForceRejected() {
        RpcException ex = assertThrows(RpcException.class, () -> importer.importMission(bytes(
              mission(MISSION, "<scenarios>" + scenario(SCENARIO, botForce("Ghosts", ""))
                                     + "</scenarios>"))));
        assertEquals(400, ex.getStatus());
        assertTrue(ex.getMessage().contains("Ghosts"), ex.getMessage());
        assertUnchanged(0, 0);
    }

    @Test
    void importScenarioIntoExistingMission() {
        Mission existing = addExistingMission();
        FragmentImporter.ImportResult result = importer.importScenario(existing.getId(),
              bytes(scenario(SCENARIO, "")));
        assertEquals(existing.getId(), result.missionId());
        int scenarioId = result.scenarioIds().getFirst();
        assertNotEquals(1, scenarioId);
        Scenario scenario = campaign.getScenario(scenarioId);
        assertEquals(existing.getId(), scenario.getMissionId());
        assertEquals(2, existing.getScenarios().size());
        assertEquals("Existing scenario", campaign.getScenario(1).getName());
    }

    @Test
    void importScenarioIntoUnknownMissionIs404() {
        RpcException ex = assertThrows(RpcException.class,
              () -> importer.importScenario(99, bytes(scenario(SCENARIO, ""))));
        assertEquals(404, ex.getStatus());
        assertUnchanged(0, 0);
    }

    @Test
    void importScenarioRejectsForbiddenType() {
        Mission existing = addExistingMission();
        RpcException ex = assertThrows(RpcException.class, () -> importer.importScenario(existing.getId(),
              bytes(scenario("mekhq.campaign.mission.AtBDynamicScenario", ""))));
        assertEquals(400, ex.getStatus());
        assertUnchanged(1, 1);
    }

    @Test
    void stockUnitRoundTrip() {
        MekSummaryCache cache = MekSummaryCache.getInstance();
        assumeTrue(cache.getMek("Locust LCT-1V") != null, "unit data not available in this environment");

        FragmentImporter.ImportResult result = importer.importMission(bytes(mission(MISSION,
              "<scenarios>" + scenario(SCENARIO, botForce("Raiders",
                    "<entity chassis=\"Locust\" model=\"LCT-1V\" type=\"Biped\"/>")) + "</scenarios>")));
        assertEquals(1, result.botForces().size());
        assertEquals("Raiders", result.botForces().getFirst().name());
        assertEquals(1, result.botForces().getFirst().entities().size());
    }
}
