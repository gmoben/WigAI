package io.github.fabb.wigai.mcp.tool;

import io.github.fabb.wigai.bitwig.BitwigApiFacade;
import io.github.fabb.wigai.common.logging.StructuredLogger;
import io.github.fabb.wigai.features.ClipSceneController;
import io.github.fabb.wigai.mcp.McpErrorHandler;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * MCP tool exporting a whole-project overview in one call: track tree with stable ids,
 * scenes, the clip matrix (occupied slots only), and every track's device chain. Built
 * from bank-backed values only, so the response is fast and has no cursor side effects.
 * Device internals (nested chains, parameters) are intentionally left to the drill-down
 * tools get_device_tree and get_device_details.
 */
public class DumpProjectTool {

    /**
     * Create a "dump_project" tool specification.
     *
     * @param bitwigApiFacade     The BitwigApiFacade for project introspection
     * @param clipSceneController The controller used to read the clip matrix
     * @param logger              The structured logger for logging operations
     * @return A SyncToolSpecification for the "dump_project" tool
     */
    public static McpServerFeatures.SyncToolSpecification specification(
            BitwigApiFacade bitwigApiFacade, ClipSceneController clipSceneController, StructuredLogger logger) {

        var schema = """
            {
              "type": "object",
              "properties": {
                "include_empty_clip_slots": {
                  "type": "boolean",
                  "description": "Include clip slots without content in the clip matrix (default false)"
                }
              },
              "additionalProperties": false
            }""";

        var tool = McpSchema.Tool.builder()
            .name("dump_project")
            .description("Export a whole-project overview in one call: project info, the full track tree "
                + "with stable ids (including tracks hidden inside collapsed groups), all scenes, the clip "
                + "matrix (occupied slots per scene), and the top-level device chain of every track. Use "
                + "get_device_tree and get_device_details to drill into device internals and parameters.")
            .inputSchema(schema)
            .build();

        BiFunction<McpSyncServerExchange, CallToolRequest, McpSchema.CallToolResult> handler =
            (exchange, req) -> McpErrorHandler.executeWithValidation(
                "dump_project",
                req.arguments(),
                logger,
                (arguments, operation) -> {
                    Object v = arguments.get("include_empty_clip_slots");
                    boolean include = Boolean.TRUE.equals(v);
                    return include;
                },
                (includeEmptySlots) -> dumpProject(bitwigApiFacade, clipSceneController, includeEmptySlots)
            );

        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler(handler)
            .build();
    }

    /**
     * Assemble the project dump from the snapshot, scene list, clip matrix and per-track
     * device chains.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> dumpProject(
            BitwigApiFacade facade, ClipSceneController clipSceneController, boolean includeEmptySlots) {

        Map<String, Object> dump = new LinkedHashMap<>();

        Map<String, Object> snapshot = facade.getProjectSnapshot();
        dump.put("project_name", snapshot.get("project_name"));
        dump.put("root_group_id", snapshot.get("root_group_id"));
        dump.put("track_count", snapshot.get("track_count"));
        dump.put("tracks", snapshot.get("tracks"));

        List<Map<String, Object>> scenes = facade.getAllScenesInfo();
        dump.put("scenes", scenes);

        // Clip matrix: per scene, the slots with content (all slots when requested).
        Map<String, Object> clipMatrix = new LinkedHashMap<>();
        for (Map<String, Object> scene : scenes) {
            Object indexObj = scene.get("index");
            if (!(indexObj instanceof Number)) {
                continue;
            }
            String sceneKey = String.valueOf(scene.getOrDefault("name", indexObj));
            try {
                Object clips = clipSceneController.getClipsInScene(((Number) indexObj).intValue(), null);
                if (clips instanceof List) {
                    List<Map<String, Object>> slots = (List<Map<String, Object>>) clips;
                    if (!includeEmptySlots) {
                        slots = slots.stream()
                            .filter(c -> Boolean.TRUE.equals(c.get("has_content")))
                            .toList();
                    }
                    clipMatrix.put(sceneKey, slots);
                }
            } catch (Exception e) {
                clipMatrix.put(sceneKey, Map.of("error", String.valueOf(e.getMessage())));
            }
        }
        dump.put("clip_matrix", clipMatrix);

        // Top-level device chain per track (bank order; same shape as list_devices_on_track).
        List<Map<String, Object>> trackDevices = new ArrayList<>();
        int trackCount = facade.getTrackBankSize();
        for (int i = 0; i < trackCount; i++) {
            String trackName;
            try {
                trackName = facade.getTrackNameByIndex(i);
            } catch (Exception e) {
                continue; // beyond the last existing track
            }
            if (trackName == null || trackName.trim().isEmpty()) {
                continue; // empty bank slot
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("track_index", i);
            entry.put("track_name", trackName);
            try {
                entry.put("devices", facade.getDevicesOnTrack(i, null, false));
            } catch (Exception e) {
                entry.put("devices", List.of());
                entry.put("error", String.valueOf(e.getMessage()));
            }
            trackDevices.add(entry);
        }
        dump.put("track_devices", trackDevices);

        return dump;
    }
}
