package io.github.fabb.wigai.mcp.tool;

import io.github.fabb.wigai.bitwig.BitwigApiFacade;
import io.github.fabb.wigai.common.logging.StructuredLogger;
import io.github.fabb.wigai.mcp.McpErrorHandler;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;

import java.util.function.BiFunction;

/**
 * MCP tool returning a whole-project snapshot of the track tree with stable channel
 * UUIDs. Uses a flat track list, so all nested/grouped tracks (and the master track)
 * are included in a single call.
 */
public class GetProjectSnapshotTool {

    /**
     * Create a "get_project_snapshot" tool specification.
     *
     * @param bitwigApiFacade The BitwigApiFacade for project introspection
     * @param logger          The structured logger for logging operations
     * @return A SyncToolSpecification for the "get_project_snapshot" tool
     */
    public static McpServerFeatures.SyncToolSpecification specification(
            BitwigApiFacade bitwigApiFacade, StructuredLogger logger) {

        var schema = """
            {
              "type": "object",
              "properties": {},
              "additionalProperties": false
            }""";

        var tool = McpSchema.Tool.builder()
            .name("get_project_snapshot")
            .description("Get a whole-project snapshot of the track tree with stable channel UUIDs. "
                + "Returns a flat list of all tracks (including nested/grouped tracks and the master track), "
                + "each with a stable 'id', its 'parent_id', position, name, type, group flag, activation, "
                + "color, mute/solo/arm and volume/pan. Use 'root_group_id' together with each track's "
                + "'parent_id' to reconstruct the full hierarchy.")
            .inputSchema(schema)
            .build();

        BiFunction<McpSyncServerExchange, CallToolRequest, McpSchema.CallToolResult> handler =
            (exchange, req) -> McpErrorHandler.executeWithErrorHandling(
                "get_project_snapshot",
                logger,
                bitwigApiFacade::getProjectSnapshot
            );

        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler(handler)
            .build();
    }
}
