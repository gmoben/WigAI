package io.github.fabb.wigai.mcp.tool;

import io.github.fabb.wigai.bitwig.BitwigApiFacade;
import io.github.fabb.wigai.common.logging.StructuredLogger;
import io.github.fabb.wigai.mcp.McpErrorHandler;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;

import java.util.Map;
import java.util.function.BiFunction;

/**
 * MCP tool returning the nested device tree (layers and drum pads) of a device on any track.
 * Reads on demand via a non-following inspector cursor, so it never changes the user's
 * selection. Each contained device reports its own nesting flags, so deeper levels can be
 * explored with further calls.
 */
public class GetDeviceTreeTool {

    /**
     * Create a "get_device_tree" tool specification.
     *
     * @param bitwigApiFacade The BitwigApiFacade for device introspection
     * @param logger          The structured logger for logging operations
     * @return A SyncToolSpecification for the "get_device_tree" tool
     */
    public static McpServerFeatures.SyncToolSpecification specification(
            BitwigApiFacade bitwigApiFacade, StructuredLogger logger) {

        var schema = """
            {
              "type": "object",
              "properties": {
                "track_index": {
                  "type": "integer",
                  "minimum": 0,
                  "description": "0-based index of the track containing the device"
                },
                "track_name": {
                  "type": "string",
                  "description": "Name of the track containing the device (case-sensitive). Use instead of track_index."
                },
                "device_index": {
                  "type": "integer",
                  "minimum": 0,
                  "description": "0-based index of the device in the track's top-level device chain"
                }
              },
              "required": ["device_index"],
              "additionalProperties": false
            }""";

        var tool = McpSchema.Tool.builder()
            .name("get_device_tree")
            .description("Get the nested device tree (layers and drum pads, each with the devices they contain) "
                + "for a device on any track, identified by track_index (or track_name) and device_index. "
                + "Reads without changing the current selection. Contained devices include has_layers/has_drum_pads/"
                + "has_slots flags so deeper levels can be explored with further get_device_tree calls.")
            .inputSchema(schema)
            .build();

        BiFunction<McpSyncServerExchange, CallToolRequest, McpSchema.CallToolResult> handler =
            (exchange, req) -> McpErrorHandler.executeWithValidation(
                "get_device_tree",
                req.arguments(),
                logger,
                GetDeviceTreeTool::validateParameters,
                (params) -> bitwigApiFacade.getDeviceTree(params.trackIndex(), params.trackName(), params.deviceIndex())
            );

        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler(handler)
            .build();
    }

    private static ValidatedParams validateParameters(Map<String, Object> arguments, String operation) {
        Integer trackIndex = null;
        String trackName = null;

        if (arguments.containsKey("track_index") && arguments.get("track_index") != null) {
            Object v = arguments.get("track_index");
            if (!(v instanceof Number)) {
                throw new IllegalArgumentException("Parameter 'track_index' must be an integer");
            }
            trackIndex = ((Number) v).intValue();
            if (trackIndex < 0) {
                throw new IllegalArgumentException("Parameter 'track_index' must be >= 0");
            }
        }

        if (arguments.containsKey("track_name") && arguments.get("track_name") != null) {
            Object v = arguments.get("track_name");
            if (!(v instanceof String)) {
                throw new IllegalArgumentException("Parameter 'track_name' must be a string");
            }
            String s = ((String) v).trim();
            if (!s.isEmpty()) {
                trackName = s;
            }
        }

        if (trackIndex == null && trackName == null) {
            throw new IllegalArgumentException("Either 'track_index' or 'track_name' must be provided");
        }

        Object deviceIndexObj = arguments.get("device_index");
        if (!(deviceIndexObj instanceof Number)) {
            throw new IllegalArgumentException("Parameter 'device_index' is required and must be an integer");
        }
        int deviceIndex = ((Number) deviceIndexObj).intValue();
        if (deviceIndex < 0) {
            throw new IllegalArgumentException("Parameter 'device_index' must be >= 0");
        }

        return new ValidatedParams(trackIndex, trackName, deviceIndex);
    }

    private record ValidatedParams(Integer trackIndex, String trackName, int deviceIndex) {}
}
