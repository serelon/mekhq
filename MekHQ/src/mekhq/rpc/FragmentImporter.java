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

import java.io.ByteArrayInputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import megamek.common.units.Entity;
import megamek.logging.MMLogger;
import mekhq.MHQConstants;
import mekhq.campaign.Campaign;
import mekhq.campaign.mission.BotForce;
import mekhq.campaign.mission.Contract;
import mekhq.campaign.mission.Mission;
import mekhq.campaign.mission.Scenario;
import mekhq.campaign.mission.enums.ScenarioStatus;
import mekhq.campaign.universe.PlanetarySystem;
import mekhq.utilities.MHQXMLUtility;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Imports hand-authored mission and scenario XML fragments (in the campaign save format) into a live campaign.
 *
 * <p>Unlike {@link Campaign#importMission(Mission)}, ids in the fragment are always ignored and fresh ids are
 * assigned, so an import can never overwrite an existing mission or scenario. Every check is done before the campaign
 * is touched: a rejected fragment leaves the campaign unchanged.</p>
 *
 * <p>Only plain {@link Mission}, {@link Contract} and {@link Scenario} types are accepted; AtB contracts and AtB
 * scenarios are rejected. Must be called on the thread that owns the campaign (the EDT in a running MekHQ).</p>
 */
public class FragmentImporter {
    private static final MMLogger LOGGER = MMLogger.create(FragmentImporter.class);

    static final Set<String> MISSION_TYPES = Set.of(Mission.class.getName(), Contract.class.getName());
    static final Set<String> SCENARIO_TYPES = Set.of(Scenario.class.getName());

    private final Campaign campaign;

    /**
     * Summary of one imported bot force.
     *
     * @param scenarioId the id assigned to the scenario holding the force
     * @param name       the force name
     * @param entities   short names of the units that were resolved
     */
    public record BotForceSummary(int scenarioId, String name, List<String> entities) {
    }

    /**
     * Result of an import.
     *
     * @param missionId   the id of the new (or target) mission
     * @param scenarioIds the ids assigned to the imported scenarios, in fragment order
     * @param botForces   the bot forces that were imported
     */
    public record ImportResult(int missionId, List<Integer> scenarioIds, List<BotForceSummary> botForces) {
    }

    public FragmentImporter(Campaign campaign) {
        this.campaign = campaign;
    }

    /**
     * Imports a {@code <mission>} fragment, including any scenarios nested under {@code <scenarios>}.
     *
     * @param xml the UTF-8 XML bytes
     *
     * @return the ids assigned
     *
     * @throws RpcException 400 if the fragment is malformed or fails validation
     */
    public ImportResult importMission(byte[] xml) {
        Element root = parseRoot(xml, "mission");
        requireType(root, MISSION_TYPES, "mission");
        List<Element> scenarioElements = new ArrayList<>();
        for (Element scenarios : childElements(root, "scenarios")) {
            for (Element child : childElements(scenarios, null)) {
                if (child.getNodeName().equalsIgnoreCase("scenario")) {
                    requireType(child, SCENARIO_TYPES, "scenario");
                    scenarioElements.add(child);
                }
            }
        }

        Mission mission = Mission.generateInstanceFromXML(root, campaign, MHQConstants.VERSION);
        if (mission == null) {
            throw new RpcException(400, "Mission fragment could not be parsed (see MekHQ log)");
        }
        List<Scenario> scenarios = new ArrayList<>(mission.getScenarios());
        if (scenarios.size() != scenarioElements.size()) {
            throw new RpcException(400,
                  "Only " + scenarios.size() + " of " + scenarioElements.size()
                        + " scenarios could be parsed (see MekHQ log)");
        }

        // Validate
        if (isBlank(mission.getName())) {
            throw new RpcException(400, "Mission has no <name>");
        }
        LocalDate today = campaign.getLocalDate();
        if (mission.getSystem() == null) {
            PlanetarySystem current = campaign.getCurrentSystem();
            if (current != null) {
                mission.setSystemId(current.getId());
            }
        }
        if (mission instanceof Contract contract) {
            LocalDate start = contract.getStartDate();
            LocalDate end = contract.getEndingDate();
            if ((start == null) || (end == null)) {
                // Keep a given start date; derive the end from <nMonths>
                contract.setStartAndEndDate((start == null) ? today : start);
            } else if (end.isBefore(start)) {
                throw new RpcException(400, "Contract <endDate> " + end + " is before <startDate> " + start);
            }
        }
        if (!scenarios.isEmpty() && mission.getStatus().isCompleted()) {
            throw new RpcException(400, "Mission status " + mission.getStatus().name()
                                              + " is closed; a mission with scenarios must be ACTIVE");
        }
        for (int i = 0; i < scenarios.size(); i++) {
            validateScenario(scenarios.get(i), scenarioElements.get(i));
        }

        // Mutate
        mission.clearScenarios();
        campaign.addMission(mission);
        List<Integer> scenarioIds = new ArrayList<>();
        List<BotForceSummary> botForces = new ArrayList<>();
        for (Scenario scenario : scenarios) {
            attach(scenario, mission, scenarioIds, botForces);
        }
        if (mission instanceof Contract) {
            campaign.setHasActiveContract();
        }
        LOGGER.info("GM RPC imported mission {} ({}) with {} scenario(s)",
              mission.getId(), mission.getName(), scenarioIds.size());
        return new ImportResult(mission.getId(), scenarioIds, botForces);
    }

    /**
     * Imports a single {@code <scenario>} fragment into an existing mission.
     *
     * @param missionId the target mission
     * @param xml       the UTF-8 XML bytes
     *
     * @return the ids assigned
     *
     * @throws RpcException 404 if the mission does not exist; 409 if it is closed; 400 if the fragment is malformed or
     *                      fails validation
     */
    public ImportResult importScenario(int missionId, byte[] xml) {
        Mission mission = campaign.getMission(missionId);
        if (mission == null) {
            throw new RpcException(404, "No mission with id " + missionId);
        }
        if (mission.getStatus().isCompleted()) {
            throw new RpcException(409, "Mission " + missionId + " is closed (" + mission.getStatus().name()
                                              + "); scenarios can only be added to an active mission");
        }
        Element root = parseRoot(xml, "scenario");
        requireType(root, SCENARIO_TYPES, "scenario");

        Scenario scenario = Scenario.generateInstanceFromXML(root, campaign, MHQConstants.VERSION);
        if (scenario == null) {
            throw new RpcException(400, "Scenario fragment could not be parsed (see MekHQ log)");
        }
        validateScenario(scenario, root);

        List<Integer> scenarioIds = new ArrayList<>();
        List<BotForceSummary> botForces = new ArrayList<>();
        attach(scenario, mission, scenarioIds, botForces);
        LOGGER.info("GM RPC imported scenario {} ({}) into mission {}",
              scenario.getId(), scenario.getName(), missionId);
        return new ImportResult(missionId, scenarioIds, botForces);
    }

    private void validateScenario(Scenario scenario, Element element) {
        if (isBlank(scenario.getName())) {
            throw new RpcException(400, "Scenario has no <name>");
        }
        String label = "Scenario '" + scenario.getName() + "'";

        List<Element> forceElements = childElements(element, "botForce");
        List<BotForce> forces = scenario.getBotForces();
        if (forces.size() != forceElements.size()) {
            throw new RpcException(400,
                  label + ": only " + forces.size() + " of " + forceElements.size()
                        + " bot forces could be parsed (see MekHQ log)");
        }
        for (int i = 0; i < forces.size(); i++) {
            BotForce force = forces.get(i);
            int expected = 0;
            for (Element entities : childElements(forceElements.get(i), "entities")) {
                expected += childElements(entities, "entity").size();
            }
            int resolved = force.getFixedEntityList().size();
            if ((expected == 0) || (resolved < expected)) {
                throw new RpcException(400,
                      label + ": bot force '" + force.getName() + "' resolved " + resolved + " of " + expected
                            + " units (unknown unit name, or no <entities>)");
            }
        }

        if (scenario.getDate() == null) {
            scenario.setDate(campaign.getLocalDate());
        }
        scenario.setStatus(ScenarioStatus.CURRENT);
        scenario.setLinkedScenarioID(0);
        scenario.resetLoot();
        scenario.clearSalvageFormations();
        scenario.clearSalvageTechs();
    }

    private void attach(Scenario scenario, Mission mission, List<Integer> scenarioIds,
          List<BotForceSummary> botForces) {
        scenario.setId(Scenario.S_DEFAULT_ID);
        campaign.addScenario(scenario, mission, false);
        scenarioIds.add(scenario.getId());
        for (BotForce force : scenario.getBotForces()) {
            List<String> names = new ArrayList<>();
            for (Entity entity : force.getFixedEntityList()) {
                names.add(entity.getShortName());
            }
            botForces.add(new BotForceSummary(scenario.getId(), force.getName(), names));
        }
    }

    private static Element parseRoot(byte[] xml, String expectedRoot) {
        Document document;
        try {
            document = MHQXMLUtility.parseDocument(new ByteArrayInputStream(xml));
        } catch (Exception ex) {
            throw new RpcException(400, "Malformed XML: " + ex.getMessage(), ex);
        }
        Element root = document.getDocumentElement();
        root.normalize();
        if (!root.getNodeName().equalsIgnoreCase(expectedRoot)) {
            throw new RpcException(400,
                  "Expected root element <" + expectedRoot + ">, got <" + root.getNodeName() + ">");
        }
        return root;
    }

    private static void requireType(Element element, Set<String> allowed, String what) {
        String type = element.getAttribute("type");
        if (type.isEmpty()) {
            throw new RpcException(400, "<" + what + "> is missing its type attribute; allowed: " + allowed);
        }
        if (!allowed.contains(type)) {
            throw new RpcException(400, "<" + what + " type=\"" + type + "\"> is not allowed; allowed: " + allowed);
        }
    }

    /**
     * @return the element children of {@code parent}, optionally only those whose name matches {@code name}
     *       (case-insensitive, like the save-file parsers)
     */
    private static List<Element> childElements(Element parent, String name) {
        List<Element> result = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if ((node.getNodeType() == Node.ELEMENT_NODE)
                      && ((name == null) || node.getNodeName().equalsIgnoreCase(name))) {
                result.add((Element) node);
            }
        }
        return result;
    }

    private static boolean isBlank(String value) {
        return (value == null) || value.isBlank();
    }
}
