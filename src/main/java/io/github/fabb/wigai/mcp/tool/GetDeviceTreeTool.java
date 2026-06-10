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
 * MCP tool returning the nested device tree (layers, drum pads and FX slots) of a device on
 * any track. Reads on demand via a non-following inspector cursor, so it never changes the
 * user's selection. Containers found inside are expanded recursively up to max_depth levels;
 * beyond that, each contained device still reports its nesting flags so deeper levels can be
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
                },
                "max_depth": {
                  "type": "integer",
                  "minimum": 1,
                  "maximum": 8,
                  "description": "How many container levels to expand (default 1 = direct contents only). Each level adds cursor settle time, so prefer small values."
                }
              },
              "required": ["device_index"],
              "additionalProperties": false
            }""";

        var tool = McpSchema.Tool.builder()
            .name("get_device_tree")
            .description("Get the nested device tree (layers, drum pads and FX slots, each with the devices they "
                + "contain) for a device on any track, identified by track_index (or track_name) and device_index. "
                + "Containers found inside are expanded recursively up to max_depth levels (default 1). Reads "
                + "without changing the current selection. Contained devices include has_layers/has_drum_pads/"
                + "has_slots flags so unexpanded levels can be explored with further calls. The response reports "
                + "nodes_visited and truncated:true if the node or time budget cut the traversal short.")
            .inputSchema(schema)
            .build();

        BiFunction<McpSyncServerExchange, CallToolRequest, McpSchema.CallToolResult> handler =
            (exchange, req) -> McpErrorHandler.executeWithValidation(
                "get_device_tree",
                req.arguments(),
                logger,
                GetDeviceTreeTool::validateParameters,
                (params) -> bitwigApiFacade.getDeviceTree(params.trackIndex(), params.trackName(), params.deviceIndex(), params.maxDepth())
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

        Integer maxDepth = null;
        if (arguments.containsKey("max_depth") && arguments.get("max_depth") != null) {
            Object v = arguments.get("max_depth");
            if (!(v instanceof Number)) {
                throw new IllegalArgumentException("Parameter 'max_depth' must be an integer");
            }
            maxDepth = ((Number) v).intValue();
            if (maxDepth < 1 || maxDepth > 8) {
                throw new IllegalArgumentException("Parameter 'max_depth' must be in range [1, 8]");
            }
        }

        return new ValidatedParams(trackIndex, trackName, deviceIndex, maxDepth);
    }

    private record ValidatedParams(Integer trackIndex, String trackName, int deviceIndex, Integer maxDepth) {}
}
