package io.github.fabb.wigai.mcp.tool;

import io.github.fabb.wigai.common.logging.StructuredLogger;
import io.github.fabb.wigai.features.ProjectMediaScanner;
import io.github.fabb.wigai.mcp.McpErrorHandler;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;

import java.util.function.BiFunction;

/**
 * MCP tool listing the current project's media files (samples, multisamples, wavetables)
 * by reading the project's media folders from disk. The Bitwig controller API does not
 * expose sample file information, but Bitwig materializes the media of templates and
 * unsaved projects under its configuration directory, and saved projects keep media next
 * to the .bwproject file. WAV headers and .multisample metadata are parsed for format,
 * duration and zone information.
 */
public class ListProjectSamplesTool {

    /**
     * Create a "list_project_samples" tool specification.
     *
     * @param logger The structured logger for logging operations
     * @return A SyncToolSpecification for the "list_project_samples" tool
     */
    public static McpServerFeatures.SyncToolSpecification specification(StructuredLogger logger) {

        var schema = """
            {
              "type": "object",
              "properties": {
                "project_dir": {
                  "type": "string",
                  "description": "Project directory containing samples/, multi-samples/ or wavetables/ (for saved projects, the folder holding the .bwproject file). When omitted, the newest Bitwig temp-project with media is used, which corresponds to the currently open template or unsaved project."
                }
              },
              "additionalProperties": false
            }""";

        var tool = McpSchema.Tool.builder()
            .name("list_project_samples")
            .description("List the media files of the current project from disk: samples (WAV format, "
                + "sample rate, bit depth, duration), multisamples (metadata and zone counts) and "
                + "wavetables. Each WAV also includes a temporal analysis: a 64-point level envelope "
                + "(envelope_db), a zero-crossing-rate trajectory (zcr_hz, a rough brightness proxy), "
                + "a repeating-pattern period detected from the envelope (loop_period_seconds with "
                + "loop_confidence), and an estimated decay time for one-shots (estimated_t60_seconds). "
                + "Reads the project's media folders directly since the Bitwig API does not expose "
                + "sample file information; see the project_dir parameter for saved projects.")
            .inputSchema(schema)
            .build();

        BiFunction<McpSyncServerExchange, CallToolRequest, McpSchema.CallToolResult> handler =
            (exchange, req) -> McpErrorHandler.executeWithValidation(
                "list_project_samples",
                req.arguments(),
                logger,
                (arguments, operation) -> {
                    Object v = arguments.get("project_dir");
                    if (v != null && !(v instanceof String)) {
                        throw new IllegalArgumentException("Parameter 'project_dir' must be a string");
                    }
                    return v == null ? null : (String) v;
                },
                (projectDir) -> {
                    try {
                        return ProjectMediaScanner.scan(projectDir);
                    } catch (java.io.IOException e) {
                        throw new RuntimeException(e.getMessage(), e);
                    }
                }
            );

        return McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler(handler)
            .build();
    }
}
