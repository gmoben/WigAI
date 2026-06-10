package io.github.fabb.wigai.bitwig;

import com.bitwig.extension.api.Color;
import com.bitwig.extension.controller.api.*;
import io.github.fabb.wigai.common.Logger;
import io.github.fabb.wigai.common.data.ParameterInfo;
import io.github.fabb.wigai.common.error.BitwigApiException;
import io.github.fabb.wigai.common.error.ErrorCode;
import io.github.fabb.wigai.common.error.WigAIErrorHandler;
import io.github.fabb.wigai.common.validation.ParameterValidator;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Facade for Bitwig API interactions.
 * This class abstracts the Bitwig API and provides simplified methods for common operations.
 */
public class BitwigApiFacade {

    /**
     * Constants used throughout the BitwigApiFacade.
     */
    private static final class Constants {
        public static final String DEFAULT_PROJECT_NAME = "Unknown Project";
        public static final String DEFAULT_BEAT_POSITION = "1.1.1:0";
        public static final String DEFAULT_COLOR = "rgb(128,128,128)";
        public static final String DEFAULT_TIME_STRING = "0:00.000";
        public static final int MAX_TRACKS = 128;
        public static final int MAX_SCENES = 128;
        public static final int MAX_DEVICES_PER_TRACK = 128;
        public static final int TICKS_PER_SIXTEENTH = 240;
        public static final int BEATS_PER_MEASURE = 4;
        public static final int SIXTEENTHS_PER_BEAT = 4;
        public static final int DEVICE_PARAMETER_COUNT = 8;
        public static final int PROJECT_PARAMETER_COUNT = 8;

        // Device tree inspector bounds (nested layers / drum pads / FX slots read on demand).
        public static final int MAX_INSPECTOR_LAYERS = 8;
        public static final int MAX_INSPECTOR_PADS = 16;
        public static final int MAX_INSPECTOR_NESTED_DEVICES = 16;
        // Time to let Bitwig deliver values after moving the inspector cursor.
        public static final long INSPECTOR_SETTLE_MS = 300;
        // Recursion bounds for a single get_device_tree call.
        public static final int DEFAULT_INSPECTOR_DEPTH = 1;
        public static final int MAX_INSPECTOR_DEPTH = 8;
        public static final int MAX_INSPECTOR_NODES = 48;
        public static final long INSPECTOR_DEADLINE_MS = 25_000;
        // Direct children observed per track for parent/child linkage in snapshots.
        public static final int MAX_GROUP_CHILDREN = 16;

        private Constants() {} // Prevent instantiation
    }

    private final ControllerHost host;
    private final Transport transport;
    private final Application application;
    private final Logger logger;
    private final CursorDevice cursorDevice;
    private final RemoteControlsPage deviceParameterBank;
    private final TrackBank trackBank;
    private final SceneBankFacade sceneBankFacade;
    private final CursorTrack cursorTrack;
    private final RemoteControlsPage projectParameterBank;
    private final List<DeviceBank> trackDeviceBanks;

    // Whole-project snapshot support: a flat track bank keyed by stable channel UUIDs
    // (API >= 20), plus per-slot parent tracks for hierarchy linkage.
    private final Project project;
    private final Track rootTrackGroup;
    private final TrackBank flatTrackBank;
    private final List<Track> flatParentTracks;
    private final List<TrackBank> flatChildTrackBanks;

    // Device tree inspector: a non-following cursor used to read nested device contents
    // (layers / drum pads) for any device on demand, without disturbing the user's selection.
    // Set up defensively; left null if the host rejects any of the setup calls.
    private CursorTrack inspectorTrack;
    private CursorDevice inspectorDevice;
    private DeviceLayerBank inspectorLayerBank;
    private DrumPadBank inspectorDrumPadBank;
    private List<DeviceBank> inspectorLayerDeviceBanks;
    private List<DeviceBank> inspectorPadDeviceBanks;
    private DeviceSlot inspectorSlot;
    private DeviceBank inspectorSlotDeviceBank;
    private CursorRemoteControlsPage inspectorRemotes;

    /**
     * Creates a new BitwigApiFacade instance.
     *
     * @param host   The Bitwig ControllerHost
     * @param logger The logger for logging operations
     */
    public BitwigApiFacade(ControllerHost host, Logger logger) {
        this.host = host;
        this.transport = host.createTransport();
        this.application = host.createApplication();
        this.logger = logger;

        // Mark transport properties as interested for status queries
        transport.isPlaying().markInterested();
        transport.isArrangerRecordEnabled().markInterested();
        transport.isArrangerLoopEnabled().markInterested();
        transport.isMetronomeEnabled().markInterested();
        transport.tempo().markInterested();
        transport.tempo().value().markInterested();
        transport.timeSignature().markInterested();
        transport.getPosition().markInterested();
        transport.playPositionInSeconds().markInterested();

        // Mark application properties as interested for status queries
        application.projectName().markInterested();
        application.hasActiveEngine().markInterested();

        // Initialize device control - use CursorTrack.createCursorDevice() instead of deprecated host.createCursorDevice()
        this.cursorTrack = host.createCursorTrack(0, 0);
        this.cursorDevice = cursorTrack.createCursorDevice();
        this.deviceParameterBank = cursorDevice.createCursorRemoteControlsPage(Constants.DEVICE_PARAMETER_COUNT);

        // Initialize project parameter access via MasterTrack (project parameters)
        MasterTrack masterTrack = host.createMasterTrack(0);
        this.projectParameterBank = masterTrack.createCursorRemoteControlsPage(Constants.PROJECT_PARAMETER_COUNT);

        // Initialize track bank for clip launching (support up to 128 tracks and 128 scenes for full functionality)
        this.trackBank = host.createTrackBank(Constants.MAX_TRACKS, 0, Constants.MAX_SCENES);
        this.sceneBankFacade = new SceneBankFacade(host, logger, Constants.MAX_SCENES); // Support up to 128 scenes for full functionality

        // Initialize device banks for each track to enable device enumeration
        this.trackDeviceBanks = new ArrayList<>();
        for (int i = 0; i < trackBank.getSizeOfBank(); i++) {
            Track track = trackBank.getItemAt(i);
            DeviceBank deviceBank = track.createDeviceBank(Constants.MAX_DEVICES_PER_TRACK);
            trackDeviceBanks.add(deviceBank);
        }

        // Mark interest in device properties to enable value access
        cursorDevice.exists().markInterested();
        cursorDevice.name().markInterested();
        cursorDevice.isEnabled().markInterested();
        cursorDevice.deviceType().markInterested();

        // Mark interest in all device parameter properties to enable value access
        for (int i = 0; i < deviceParameterBank.getParameterCount(); i++) {
            RemoteControl parameter = deviceParameterBank.getParameter(i);
            parameter.exists().markInterested();
            parameter.name().markInterested();
            parameter.value().markInterested();
            parameter.displayedValue().markInterested();
        }

        // Mark interest in project parameters to enable value access
        for (int i = 0; i < projectParameterBank.getParameterCount(); i++) {
            RemoteControl parameter = projectParameterBank.getParameter(i);
            parameter.exists().markInterested();
            parameter.name().markInterested();
            parameter.value().markInterested();
            parameter.displayedValue().markInterested();
        }

        // Mark interest in cursor track properties for selected track details
        cursorTrack.exists().markInterested();
        cursorTrack.name().markInterested();
        cursorTrack.trackType().markInterested();
        cursorTrack.isGroup().markInterested();
        cursorTrack.mute().markInterested();
        cursorTrack.solo().markInterested();
        cursorTrack.arm().markInterested();
        cursorTrack.position().markInterested();
        cursorTrack.isMonitoring().markInterested();
        cursorTrack.monitorMode().markInterested();
        cursorTrack.volume().value().markInterested();
        cursorTrack.volume().displayedValue().markInterested();
        cursorTrack.pan().value().markInterested();
        cursorTrack.pan().displayedValue().markInterested();

        // Mark interest in track properties for clip launching and track listing
        for (int trackIndex = 0; trackIndex < trackBank.getSizeOfBank(); trackIndex++) {
            Track track = trackBank.getItemAt(trackIndex);
            track.name().markInterested();
            track.exists().markInterested();
            track.trackType().markInterested();
            track.isGroup().markInterested();
            track.isActivated().markInterested();
            track.color().markInterested();

            // Mark interest in device properties for this track
            DeviceBank deviceBank = trackDeviceBanks.get(trackIndex);
            for (int deviceIndex = 0; deviceIndex < deviceBank.getSizeOfBank(); deviceIndex++) {
                Device device = deviceBank.getItemAt(deviceIndex);
                device.exists().markInterested();
                device.name().markInterested();
                device.isEnabled().markInterested();
                device.deviceType().markInterested();
                device.isPlugin().markInterested();
                device.presetName().markInterested();
                device.presetCategory().markInterested();
                device.presetCreator().markInterested();
                device.isNested().markInterested();
                device.hasLayers().markInterested();
                device.hasDrumPads().markInterested();
                device.hasSlots().markInterested();
                device.slotNames().markInterested();
            }

            // Mark interest in commonly used channel controls
            track.mute().markInterested();
            track.solo().markInterested();
            track.arm().markInterested();
            track.volume().value().markInterested();
            track.volume().displayedValue().markInterested();
            track.pan().value().markInterested();
            track.pan().displayedValue().markInterested();
            track.isMonitoring().markInterested();
            track.monitorMode().markInterested();

            // Mark interest in send properties - only if send bank exists and has sends
            try {
                SendBank sendBank = track.sendBank();
                int sendBankSize = sendBank.getSizeOfBank();
                if (sendBankSize > 0) {
                    for (int sendIndex = 0; sendIndex < sendBankSize; sendIndex++) {
                        Send send = sendBank.getItemAt(sendIndex);
                        send.name().markInterested();
                        send.value().markInterested();
                        send.displayedValue().markInterested();
                        send.isEnabled().markInterested();
                    }
                }
            } catch (Exception e) {
                // Some tracks may not have send banks (e.g., master track)
            }

            ClipLauncherSlotBank trackSlots = track.clipLauncherSlotBank();
            for (int slotIndex = 0; slotIndex < trackSlots.getSizeOfBank(); slotIndex++) {
                ClipLauncherSlot slot = trackSlots.getItemAt(slotIndex);
                slot.hasContent().markInterested();
                slot.isPlaying().markInterested();
                slot.isRecording().markInterested();
                slot.isPlaybackQueued().markInterested();
                slot.isRecordingQueued().markInterested();
                slot.isStopQueued().markInterested();
                slot.color().markInterested();
                slot.name().markInterested();
            }
        }

        // --- Project snapshot: flat track bank keyed by stable channel UUIDs ---
        // A flat track list includes every track in the document (nested/grouped tracks,
        // effect tracks and the master track). channelId() (API >= 20) gives a stable id
        // per track; a per-slot parent track gives the parent's id for hierarchy linkage.
        this.project = host.getProject();
        this.rootTrackGroup = project.getRootTrackGroup();
        rootTrackGroup.name().markInterested();
        rootTrackGroup.channelId().markInterested();

        this.flatTrackBank = host.createTrackBank(Constants.MAX_TRACKS, 0, 0, true);
        flatTrackBank.itemCount().markInterested();
        this.flatParentTracks = new ArrayList<>();
        this.flatChildTrackBanks = new ArrayList<>();
        for (int i = 0; i < flatTrackBank.getSizeOfBank(); i++) {
            Track ft = flatTrackBank.getItemAt(i);
            ft.exists().markInterested();
            ft.channelId().markInterested();
            ft.name().markInterested();
            ft.trackType().markInterested();
            ft.isGroup().markInterested();
            ft.isActivated().markInterested();
            ft.position().markInterested();
            ft.color().markInterested();
            ft.mute().markInterested();
            ft.solo().markInterested();
            ft.arm().markInterested();
            ft.volume().value().markInterested();
            ft.volume().displayedValue().markInterested();
            ft.pan().value().markInterested();
            ft.pan().displayedValue().markInterested();

            Track parent = ft.createParentTrack(0, 0);
            parent.exists().markInterested();
            parent.channelId().markInterested();
            flatParentTracks.add(parent);

            // Direct children of this track (non-empty only for groups). This is the
            // authoritative parent/child linkage: a group's own parent track reports the
            // group itself, and collapsed groups hide their children from the flat bank.
            TrackBank children = ft.createTrackBank(Constants.MAX_GROUP_CHILDREN, 0, 0, false);
            for (int j = 0; j < children.getSizeOfBank(); j++) {
                Track child = children.getItemAt(j);
                child.exists().markInterested();
                child.channelId().markInterested();
                child.name().markInterested();
                child.isGroup().markInterested();
                child.trackType().markInterested();
            }
            flatChildTrackBanks.add(children);
        }

        // --- Device tree inspector: a dedicated, non-following cursor (shouldFollowSelection
        // = false) that can be pointed at any device on demand to read its nested layers and
        // drum pads, without changing the user's current selection. Set up defensively so a
        // host rejection here can't take down the rest of the extension. ---
        try {
            setupDeviceInspector(host);
        } catch (Throwable t) {
            writeInitError("device inspector setup", t);
            inspectorTrack = null;
            inspectorDevice = null;
            inspectorLayerBank = null;
            inspectorDrumPadBank = null;
            inspectorLayerDeviceBanks = null;
            inspectorPadDeviceBanks = null;
            inspectorSlot = null;
            inspectorSlotDeviceBank = null;
            inspectorRemotes = null;
        }
    }

    /**
     * Create the non-following inspector cursor and its nested layer/drum-pad banks.
     */
    private void setupDeviceInspector(ControllerHost host) {
        inspectorTrack = host.createCursorTrack("wigai-inspector", "WigAI Inspector", 0, 0, false);
        inspectorDevice = inspectorTrack.createCursorDevice(
            "wigai-inspector", "WigAI Inspector", 0, CursorDeviceFollowMode.FOLLOW_SELECTION);
        inspectorDevice.exists().markInterested();
        inspectorDevice.name().markInterested();
        inspectorDevice.deviceType().markInterested();
        inspectorDevice.hasLayers().markInterested();
        inspectorDevice.hasDrumPads().markInterested();
        inspectorDevice.hasSlots().markInterested();
        inspectorDevice.slotNames().markInterested();

        inspectorLayerBank = inspectorDevice.createLayerBank(Constants.MAX_INSPECTOR_LAYERS);
        inspectorLayerDeviceBanks = new ArrayList<>();
        for (int i = 0; i < inspectorLayerBank.getSizeOfBank(); i++) {
            DeviceLayer layer = inspectorLayerBank.getItemAt(i);
            layer.exists().markInterested();
            layer.name().markInterested();
            DeviceBank layerDevices = layer.createDeviceBank(Constants.MAX_INSPECTOR_NESTED_DEVICES);
            markNestedDeviceBankInterested(layerDevices);
            inspectorLayerDeviceBanks.add(layerDevices);
        }

        inspectorDrumPadBank = inspectorDevice.createDrumPadBank(Constants.MAX_INSPECTOR_PADS);
        inspectorDrumPadBank.scrollPosition().markInterested();
        inspectorPadDeviceBanks = new ArrayList<>();
        for (int i = 0; i < inspectorDrumPadBank.getSizeOfBank(); i++) {
            DrumPad pad = inspectorDrumPadBank.getItemAt(i);
            pad.exists().markInterested();
            pad.name().markInterested();
            DeviceBank padDevices = pad.createDeviceBank(Constants.MAX_INSPECTOR_NESTED_DEVICES);
            markNestedDeviceBankInterested(padDevices);
            inspectorPadDeviceBanks.add(padDevices);
        }

        // FX slot contents: the cursor device's slot cursor is a device chain that can be
        // pointed at any named slot of the current device, exposing that slot's devices.
        inspectorSlot = inspectorDevice.getCursorSlot();
        inspectorSlotDeviceBank = inspectorSlot.createDeviceBank(Constants.MAX_INSPECTOR_NESTED_DEVICES);
        markNestedDeviceBankInterested(inspectorSlotDeviceBank);

        // Remote controls of whatever device the inspector points at, so parameters can
        // be read for any device without selecting it in the user interface.
        inspectorRemotes = inspectorDevice.createCursorRemoteControlsPage(Constants.DEVICE_PARAMETER_COUNT);
        inspectorRemotes.pageNames().markInterested();
        inspectorRemotes.selectedPageIndex().markInterested();
        for (int i = 0; i < inspectorRemotes.getParameterCount(); i++) {
            RemoteControl parameter = inspectorRemotes.getParameter(i);
            parameter.exists().markInterested();
            parameter.name().markInterested();
            parameter.value().markInterested();
            parameter.displayedValue().markInterested();
        }
    }

    /**
     * Append an initialization error (with stack trace) to a temp file for diagnosis, and
     * echo a one-line summary to the Bitwig controller console.
     */
    private void writeInitError(String what, Throwable t) {
        try {
            java.io.StringWriter sw = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(sw));
            String msg = "[" + java.time.Instant.now() + "] WigAI init error (" + what + "): "
                + t + "\n" + sw + "\n";
            java.nio.file.Files.writeString(
                java.nio.file.Path.of(System.getProperty("java.io.tmpdir", "/tmp"), "wigai-error.log"),
                msg,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // diagnostics are best-effort
        }
        try {
            logger.error("WigAI init error (" + what + "): " + t);
        } catch (Exception ignored) {
        }
    }

    /**
     * Mark interest in the device properties needed to summarise a nested device chain.
     */
    private void markNestedDeviceBankInterested(DeviceBank deviceBank) {
        for (int i = 0; i < deviceBank.getSizeOfBank(); i++) {
            Device d = deviceBank.getItemAt(i);
            d.exists().markInterested();
            d.name().markInterested();
            d.deviceType().markInterested();
            d.isEnabled().markInterested();
            d.isPlugin().markInterested();
            d.hasLayers().markInterested();
            d.hasDrumPads().markInterested();
            d.hasSlots().markInterested();
        }
    }

    // ========================================
    // Helper Methods
    // ========================================

    /**
     * Finds a track by name using case-sensitive matching.
     *
     * @param trackName The name of the track to find
     * @return Optional containing the track if found, empty otherwise
     */
    private Optional<Track> findTrackByName(String trackName) {
        if (trackName == null || trackName.trim().isEmpty()) {
            return Optional.empty();
        }

        for (int i = 0; i < trackBank.getSizeOfBank(); i++) {
            Track track = trackBank.getItemAt(i);
            if (track.exists().get() && trackName.equals(track.name().get())) {
                return Optional.of(track);
            }
        }
        return Optional.empty();
    }

    /**
     * Finds a track by index.
     *
     * @param index The index of the track to find
     * @return Optional containing the track if found and exists, empty otherwise
     */
    private Optional<Track> findTrackByIndex(int index) {
        if (index < 0 || index >= trackBank.getSizeOfBank()) {
            return Optional.empty();
        }

        Track track = trackBank.getItemAt(index);
        return track.exists().get() ? Optional.of(track) : Optional.empty();
    }

    /**
     * Gets the index of a track by name.
     *
     * @param trackName The name of the track
     * @return The track index, or -1 if not found
     */
    private int getTrackIndexByName(String trackName) {
        if (trackName == null || trackName.trim().isEmpty()) {
            return -1;
        }

        for (int i = 0; i < trackBank.getSizeOfBank(); i++) {
            Track track = trackBank.getItemAt(i);
            if (track.exists().get() && trackName.equals(track.name().get())) {
                return i;
            }
        }
        return -1;
    }

    // ========================================
    // Public API Methods
    // ========================================

    /**
     * Returns the number of tracks in the track bank.
     *
     * @return the size of the track bank
     */
    public int getTrackBankSize() {
        return trackBank.getSizeOfBank();
    }

    /**
     * Returns the name of the track at the given index.
     *
     * @param index the track index
     * @return the track name
     * @throws BitwigApiException if the index is invalid or track doesn't exist
     */
    public String getTrackNameByIndex(int index) throws BitwigApiException {
        final String operation = "getTrackNameByIndex";

        return WigAIErrorHandler.executeWithErrorHandling(operation, () -> {
            // Validate track index
            if (index < 0 || index >= trackBank.getSizeOfBank()) {
                throw new BitwigApiException(
                    ErrorCode.INVALID_RANGE,
                    operation,
                    "Track index must be between 0 and " + (trackBank.getSizeOfBank() - 1) + ", got: " + index,
                    Map.of("index", index, "max_index", trackBank.getSizeOfBank() - 1)
                );
            }

            Track track = trackBank.getItemAt(index);
            if (!track.exists().get()) {
                throw new BitwigApiException(
                    ErrorCode.TRACK_NOT_FOUND,
                    operation,
                    "Track at index " + index + " does not exist",
                    Map.of("index", index)
                );
            }

            return track.name().get();
        });
    }

    /**
     * Starts the transport playback.
     */
    public void startTransport() {
        logger.info("BitwigApiFacade: Starting transport playback");
        transport.play();
    }

    /**
     * Stops the transport playback.
     */
    public void stopTransport() {
        logger.info("BitwigApiFacade: Stopping transport playback");
        transport.stop();
    }

    /**
     * Get the ControllerHost instance.
     *
     * @return The ControllerHost
     */
    public ControllerHost getHost() {
        return host;
    }

    /**
     * Checks if a device is currently selected.
     *
     * @return true if a device is selected, false otherwise
     */
    public boolean isDeviceSelected() {
        logger.info("BitwigApiFacade: Checking if device is selected");
        return cursorDevice.exists().get();
    }

    /**
     * Gets the name of the currently selected device.
     *
     * @return The device name
     * @throws BitwigApiException if no device is selected
     */
    public String getSelectedDeviceName() throws BitwigApiException {
        final String operation = "getSelectedDeviceName";
        logger.info("BitwigApiFacade: Getting selected device name");

        return WigAIErrorHandler.executeWithErrorHandling(operation, () -> {
            if (!isDeviceSelected()) {
                throw new BitwigApiException(
                    ErrorCode.DEVICE_NOT_SELECTED,
                    operation,
                    "No device is currently selected"
                );
            }
            return cursorDevice.name().get();
        });
    }

    /**
     * Gets the parameters of the currently selected device.
     *
     * @return A list of ParameterInfo objects representing all addressable parameters
     */
    public List<ParameterInfo> getSelectedDeviceParameters() {
        logger.info("BitwigApiFacade: Getting selected device parameters");
        List<ParameterInfo> parameters = new ArrayList<>();

        if (!isDeviceSelected()) {
            logger.info("BitwigApiFacade: No device selected, returning empty parameters list");
            return parameters;
        }

        for (int i = 0; i < deviceParameterBank.getParameterCount(); i++) {
            RemoteControl parameter = deviceParameterBank.getParameter(i);
            boolean exists = parameter.exists().get();

            if (exists) {
                String name = parameter.name().get();
                double value = parameter.value().get();
                String displayValue = parameter.displayedValue().get();

                // Handle null or empty names
                if (name != null && name.trim().isEmpty()) {
                    name = null;
                }

                parameters.add(new ParameterInfo(i, name, value, displayValue));
            }
        }

        logger.info("BitwigApiFacade: Retrieved " + parameters.size() + " parameters");
        return parameters;
    }

    /**
     * Sets the value of a specific parameter for the currently selected device.
     *
     * @param parameterIndex The index of the parameter to set (0 to parameterCount-1)
     * @param value          The value to set (0.0-1.0)
     * @throws BitwigApiException if parameterIndex is out of range, value is out of range, no device is selected, or Bitwig API error occurs
     */
    public void setSelectedDeviceParameter(int parameterIndex, double value) throws BitwigApiException {
        final String operation = "setSelectedDeviceParameter";
        logger.info("BitwigApiFacade: Setting parameter " + parameterIndex + " to " + value);

        WigAIErrorHandler.executeWithErrorHandling(operation, () -> {
            // Check if device is selected
            if (!isDeviceSelected()) {
                throw new BitwigApiException(
                    ErrorCode.DEVICE_NOT_SELECTED,
                    operation,
                    "No device is currently selected"
                );
            }

            // Validate parameter index against actual parameter count
            int parameterCount = deviceParameterBank.getParameterCount();
            ParameterValidator.validateParameterIndex(parameterIndex, parameterCount, operation);

            // Validate value range
            ParameterValidator.validateParameterValue(value, operation);

            // Set the parameter value
            RemoteControl parameter = deviceParameterBank.getParameter(parameterIndex);
            parameter.value().set(value);

            logger.info("BitwigApiFacade: Successfully set parameter " + parameterIndex + " to " + value);
        });
    }

    /**
     * Finds a track by name using case-sensitive matching.
     *
     * @param trackName The name of the track to find
     * @return The track index if found
     * @throws BitwigApiException if the track is not found
     */
    public int findTrackIndexByName(String trackName) throws BitwigApiException {
        final String operation = "findTrackIndexByName";
        logger.info("BitwigApiFacade: Searching for track '" + trackName + "'");

        return WigAIErrorHandler.executeWithErrorHandling(operation, () -> {
            ParameterValidator.validateNotEmpty(trackName, "trackName", operation);

            int index = getTrackIndexByName(trackName);
            if (index == -1) {
                throw new BitwigApiException(
                    ErrorCode.TRACK_NOT_FOUND,
                    operation,
                    "Track '" + trackName + "' not found",
                    Map.of("trackName", trackName)
                );
            }

            logger.info("BitwigApiFacade: Found track '" + trackName + "' at index " + index);
            return index;
        });
    }

    /**
     * Checks if a track exists by name using case-sensitive matching.
     *
     * @param trackName The name of the track to check
     * @return true if the track exists, false otherwise
     */
    public boolean trackExists(String trackName) {
        try {
            findTrackIndexByName(trackName);
            return true;
        } catch (BitwigApiException e) {
            return false;
        }
    }

    /**
     * Gets the number of clip slots available for a track.
     *
     * @param trackName The name of the track
     * @return The number of clip slots, or 0 if track not found
     */
    public int getTrackClipCount(String trackName) {
        logger.info("BitwigApiFacade: Getting clip count for track '" + trackName + "'");

        Optional<Track> trackOpt = findTrackByName(trackName);
        if (trackOpt.isPresent()) {
            // Return the number of available clip launcher slots
            return trackOpt.get().clipLauncherSlotBank().getSizeOfBank();
        }

        logger.warn("BitwigApiFacade: Track '" + trackName + "' not found for clip count check");
        return 0;
    }

    /**
     * Launches a clip at the specified track and clip index.
     *
     * @param trackName The name of the track containing the clip
     * @param clipIndex The zero-based index of the clip slot to launch
     * @throws BitwigApiException if track is not found, clip index is invalid, or launch fails
     */
    public void launchClip(String trackName, int clipIndex) throws BitwigApiException {
        final String operation = "launchClip";
        logger.info("BitwigApiFacade: Launching clip at " + trackName + "[" + clipIndex + "]");

        WigAIErrorHandler.executeWithErrorHandling(operation, () -> {
            // Validate parameters
            ParameterValidator.validateNotEmpty(trackName, "trackName", operation);
            ParameterValidator.validateClipIndex(clipIndex, operation);

            // Find the track using helper method
            Optional<Track> trackOpt = findTrackByName(trackName);
            if (trackOpt.isEmpty()) {
                throw new BitwigApiException(
                    ErrorCode.TRACK_NOT_FOUND,
                    operation,
                    "Track '" + trackName + "' not found",
                    Map.of("trackName", trackName)
                );
            }

            Track targetTrack = trackOpt.get();

            // Validate clip index within track bounds
            ClipLauncherSlotBank slotBank = targetTrack.clipLauncherSlotBank();
            if (clipIndex >= slotBank.getSizeOfBank()) {
                throw new BitwigApiException(
                    ErrorCode.INVALID_RANGE,
                    operation,
                    "Clip index " + clipIndex + " out of bounds for track '" + trackName + "' (max: " + (slotBank.getSizeOfBank() - 1) + ")",
                    Map.of("trackName", trackName, "clipIndex", clipIndex, "maxIndex", slotBank.getSizeOfBank() - 1)
                );
            }

            // Launch the clip
            ClipLauncherSlot slot = slotBank.getItemAt(clipIndex);
            slot.launch();

            logger.info("BitwigApiFacade: Successfully launched clip at " + trackName + "[" + clipIndex + "]");
        });
    }

    /**
     * Finds the first scene index with the given name (case-sensitive).
     * Returns -1 if not found.
     */
    public int findSceneByName(String sceneName) {
        return sceneBankFacade.findSceneByName(sceneName);
    }

    /**
     * Gets the name of the scene at the given index, or null if not present.
     */
    public String getSceneName(int index) {
        return sceneBankFacade.getSceneName(index);
    }

    /**
     * Gets the number of scenes in the scene bank.
     */
    public int getSceneCount() {
        return sceneBankFacade.getSceneCount();
    }

    /**
     * Gets all scenes in the project with their details.
     *
     * @return A list of scene information maps containing index, name, and color
     */
    public List<Map<String, Object>> getAllScenesInfo() {
        logger.info("BitwigApiFacade: Getting all scenes info");
        return sceneBankFacade.getAllScenesInfo();
    }

    /**
     * Gets detailed clip slot information for a specific track and scene index.
     *
     * @param trackIndex The 0-based track index
     * @param trackName The name of the track
     * @param sceneIndex The 0-based scene index
     * @return Map containing detailed clip slot information
     */
    public Map<String, Object> getClipSlotDetails(int trackIndex, String trackName, int sceneIndex) {
        logger.info("BitwigApiFacade: Getting clip slot details for track " + trackIndex + " (" + trackName + ") at scene " + sceneIndex);

        Map<String, Object> slotInfo = new LinkedHashMap<>();

        try {
            // Get the track
            Track track = trackBank.getItemAt(trackIndex);
            if (!track.exists().get()) {
                return null; // Track doesn't exist
            }

            // Basic track information
            slotInfo.put("track_index", trackIndex);
            slotInfo.put("track_name", trackName);

            // Get the clip launcher slot at the scene index
            ClipLauncherSlotBank slotBank = track.clipLauncherSlotBank();
            if (sceneIndex >= slotBank.getSizeOfBank()) {
                // Scene index is beyond the available slots for this track
                return null;
            }

            ClipLauncherSlot slot = slotBank.getItemAt(sceneIndex);

            // Check if slot has content (marked as interested in constructor)
            boolean hasContent = slot.hasContent().get();
            slotInfo.put("has_content", hasContent);

            // Clip name (only if has content, marked as interested in constructor)
            String clipName = null;
            if (hasContent) {
                String name = slot.name().get();
                clipName = (name != null && name.trim().isEmpty()) ? null : name;
            }
            slotInfo.put("clip_name", clipName);

            // Clip color (only if has content, marked as interested in constructor)
            String clipColor = null;
            if (hasContent) {
                Color color = slot.color().get();
                if (color != null) {
                    clipColor = String.format("#%02X%02X%02X",
                        (int) (color.getRed() * 255),
                        (int) (color.getGreen() * 255),
                        (int) (color.getBlue() * 255));
                }
            }
            slotInfo.put("clip_color", clipColor);

            // Playback state flags (all properties marked as interested in constructor)
            slotInfo.put("is_playing", slot.isPlaying().get());
            slotInfo.put("is_recording", slot.isRecording().get());
            slotInfo.put("is_playback_queued", slot.isPlaybackQueued().get());
            slotInfo.put("is_recording_queued", slot.isRecordingQueued().get());
            slotInfo.put("is_stop_queued", slot.isStopQueued().get());

        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Error getting clip slot details: " + e.getMessage());
            // Return basic structure with safe defaults
            slotInfo.put("track_index", trackIndex);
            slotInfo.put("track_name", trackName);
            slotInfo.put("has_content", false);
            slotInfo.put("clip_name", null);
            slotInfo.put("clip_color", null);
            slotInfo.put("is_playing", false);
            slotInfo.put("is_recording", false);
            slotInfo.put("is_playback_queued", false);
            slotInfo.put("is_recording_queued", false);
            slotInfo.put("is_stop_queued", false);
        }

        return slotInfo;
    }

    /**
     * Gets the current project name.
     *
     * @return The project name or "Unknown Project" if not available
     */
    public String getProjectName() {
        logger.info("BitwigApiFacade: Getting project name");
        String projectName = application.projectName().get();
        return projectName != null && !projectName.trim().isEmpty() ? projectName : Constants.DEFAULT_PROJECT_NAME;
    }

    /**
     * Checks if the audio engine is currently active.
     *
     * @return true if the audio engine is active, false otherwise
     */
    public boolean isAudioEngineActive() {
        logger.info("BitwigApiFacade: Checking audio engine status");
        return application.hasActiveEngine().get();
    }

    /**
     * Formats seconds into a time string in the format MM:SS.mmm or HH:MM:SS.mmm
     * @param seconds The time in seconds
     * @return Formatted time string with milliseconds
     */
    private String formatTimeString(double seconds) {
        try {
            int totalSeconds = (int) Math.floor(seconds);
            int hours = totalSeconds / 3600;
            int minutes = (totalSeconds % 3600) / 60;
            int secs = totalSeconds % 60;

            // Calculate milliseconds from the fractional part
            int milliseconds = (int) Math.round((seconds - Math.floor(seconds)) * 1000);

            // Handle edge case where rounding gives us 1000ms
            if (milliseconds >= 1000) {
                milliseconds = 0;
                secs += 1;
                if (secs >= 60) {
                    secs = 0;
                    minutes += 1;
                    if (minutes >= 60) {
                        minutes = 0;
                        hours += 1;
                    }
                }
            }

            if (hours > 0) {
                return String.format("%d:%02d:%02d.%03d", hours, minutes, secs, milliseconds);
            } else {
                return String.format("%d:%02d.%03d", minutes, secs, milliseconds);
            }
        } catch (Exception e) {
            return Constants.DEFAULT_TIME_STRING;
        }
    }

    /**
     * Gets the current transport status information.
     *
     * @return A map containing transport status data
     */
    public java.util.Map<String, Object> getTransportStatus() {
        logger.info("BitwigApiFacade: Getting transport status");
        java.util.Map<String, Object> transportMap = new java.util.LinkedHashMap<>();

        try {
            transportMap.put("playing", transport.isPlaying().get());
            transportMap.put("recording", transport.isArrangerRecordEnabled().get());
            transportMap.put("loop_active", transport.isArrangerLoopEnabled().get());
            transportMap.put("metronome_active", transport.isMetronomeEnabled().get());
            transportMap.put("current_tempo", transport.tempo().getRaw());
            transportMap.put("time_signature", transport.timeSignature().get());

            // Format position as Bitwig-style beat string
            double positionInBeats = transport.getPosition().get();
            String beatStr = formatBitwigBeatPosition(positionInBeats);
            transportMap.put("current_beat_str", beatStr);

            // Get time string using playPositionInSeconds
            double positionInSeconds = transport.playPositionInSeconds().get();
            String timeStr = formatTimeString(positionInSeconds);
            transportMap.put("current_time_str", timeStr);
        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Unable to get complete transport status: " + e.getMessage());
            // Provide default values if API calls fail
            transportMap.put("playing", false);
            transportMap.put("recording", false);
            transportMap.put("loop_active", false);
            transportMap.put("metronome_active", false);
            transportMap.put("current_tempo", 120.0);
            transportMap.put("time_signature", "4/4");
            transportMap.put("current_beat_str", Constants.DEFAULT_BEAT_POSITION);
            transportMap.put("current_time_str", Constants.DEFAULT_TIME_STRING);
        }

        return transportMap;
    }

    /**
     * Formats a position in beats to Bitwig-style format: measures.beats.sixteenths:ticks
     * Example: 1.1.1:0 = measure 1, beat 1, sixteenth 1, tick 0
     */
    private String formatBitwigBeatPosition(double positionInBeats) {
        try {
            // Assume 4/4 time signature for calculation
            int beatsPerMeasure = Constants.BEATS_PER_MEASURE;
            int sixteenthsPerBeat = Constants.SIXTEENTHS_PER_BEAT;
            int ticksPerSixteenth = Constants.TICKS_PER_SIXTEENTH; // Common MIDI resolution

            // Convert beats to total ticks
            int totalTicks = (int) Math.round(positionInBeats * sixteenthsPerBeat * ticksPerSixteenth);

            // Calculate measures (1-based)
            int measures = (totalTicks / (beatsPerMeasure * sixteenthsPerBeat * ticksPerSixteenth)) + 1;
            int remainingTicks = totalTicks % (beatsPerMeasure * sixteenthsPerBeat * ticksPerSixteenth);

            // Calculate beats within measure (1-based)
            int beats = (remainingTicks / (sixteenthsPerBeat * ticksPerSixteenth)) + 1;
            remainingTicks = remainingTicks % (sixteenthsPerBeat * ticksPerSixteenth);

            // Calculate sixteenths within beat (1-based)
            int sixteenths = (remainingTicks / ticksPerSixteenth) + 1;
            int ticks = remainingTicks % ticksPerSixteenth;

            return String.format("%d.%d.%d:%d", measures, beats, sixteenths, ticks);
        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Error formatting beat position: " + e.getMessage());
            return Constants.DEFAULT_BEAT_POSITION;
        }
    }

    /**
     * Gets the project parameters from the project's remote controls page.
     * Only returns parameters where exists() is true.
     *
     * @return A list of ParameterInfo objects representing the existing project parameters
     */
    public List<ParameterInfo> getProjectParameters() {
        logger.info("BitwigApiFacade: Getting project parameters");
        List<ParameterInfo> parameters = new ArrayList<>();

        for (int i = 0; i < projectParameterBank.getParameterCount(); i++) {
            RemoteControl parameter = projectParameterBank.getParameter(i);
            boolean exists = parameter.exists().get();

            if (exists) {
                String name = parameter.name().get();
                double value = parameter.value().get();
                String displayValue = parameter.displayedValue().get();

                // Handle null or empty names
                if (name != null && name.trim().isEmpty()) {
                    name = null;
                }

                parameters.add(new ParameterInfo(i, name, value, displayValue));
            }
        }

        logger.info("BitwigApiFacade: Retrieved " + parameters.size() + " existing project parameters");
        return parameters;
    }

    /**
     * Gets information about the currently selected track.
     *
     * @return A map containing selected track information, or null if no track is selected
     */
    public Map<String, Object> getSelectedTrackInfo() {
        logger.info("BitwigApiFacade: Getting selected track information");

        if (!cursorTrack.exists().get()) {
            logger.info("BitwigApiFacade: No track selected");
            return null;
        }

        Map<String, Object> trackInfo = new LinkedHashMap<>();

        try {
            // Get track index by finding it in the track bank using helper method
            String trackName = cursorTrack.name().get();
            int trackIndex = getTrackIndexByName(trackName);

            trackInfo.put("index", trackIndex);
            trackInfo.put("name", trackName);
            trackInfo.put("type", cursorTrack.trackType().get().toLowerCase());
            trackInfo.put("is_group", cursorTrack.isGroup().get());
            trackInfo.put("muted", cursorTrack.mute().get());
            trackInfo.put("soloed", cursorTrack.solo().get());
            trackInfo.put("armed", cursorTrack.arm().get());

            logger.info("BitwigApiFacade: Retrieved selected track info: " + trackName);
        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Error getting selected track info: " + e.getMessage());
            return null;
        }

        return trackInfo;
    }

    /**
     * Gets information about the currently selected device including track context, device info, and parameters.
     *
     * @return A map containing selected device information, or null if no device is selected
     */
    public Map<String, Object> getSelectedDeviceInfo() {
        logger.info("BitwigApiFacade: Getting selected device information");

        if (!cursorDevice.exists().get()) {
            logger.info("BitwigApiFacade: No device selected");
            return null;
        }

        Map<String, Object> deviceInfo = new LinkedHashMap<>();

        try {
            // Get track information where the device is located
            String trackName = cursorTrack.name().get();
            int trackIndex = getTrackIndexByName(trackName);

            deviceInfo.put("track_name", trackName);
            deviceInfo.put("track_index", trackIndex);

            // Get device position/index in the device chain
            // Note: Bitwig API doesn't directly expose device index in chain, so we use 0 as default
            // This could be enhanced in the future with more complex logic to determine actual position
            deviceInfo.put("index", 0);

            // Get device name and bypass status
            deviceInfo.put("name", cursorDevice.name().get());
            deviceInfo.put("bypassed", !cursorDevice.isEnabled().get());

            // Get device parameters
            List<Map<String, Object>> parametersArray = new ArrayList<>();
            for (ParameterInfo p : getSelectedDeviceParameters()) {
                    Map<String, Object> paramMap = new LinkedHashMap<>();
                    paramMap.put("index", p.index());
                    paramMap.put("name", p.name());
                    paramMap.put("value", p.value());
                    paramMap.put("display_value", p.display_value());
                    parametersArray.add(paramMap);
                            }
            deviceInfo.put("parameters", parametersArray);

            logger.info("BitwigApiFacade: Retrieved selected device info: " + cursorDevice.name().get());
        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Error getting selected device info: " + e.getMessage());
            return null;
        }

        return deviceInfo;
    }

    /**
     * Gets a list of all tracks in the project with summary information.
     *
     * @param typeFilter Optional filter by track type (e.g., "audio", "instrument", "group", "effect", "master")
     * @return A list of track information maps
     */
    public List<Map<String, Object>> getAllTracksInfo(String typeFilter) {
        logger.info("BitwigApiFacade: Getting all tracks info" + (typeFilter != null ? " filtered by type: " + typeFilter : ""));
        List<Map<String, Object>> tracksInfo = new ArrayList<>();

        try {
            // Get selected track name for comparison
            String selectedTrackName = null;
            if (cursorTrack.exists().get()) {
                selectedTrackName = cursorTrack.name().get();
            }

            // Create parent track mapping to determine parent group indices
            Map<String, Integer> parentGroupMapping = buildParentGroupMapping();

            for (int i = 0; i < trackBank.getSizeOfBank(); i++) {
                Track track = trackBank.getItemAt(i);
                if (!track.exists().get()) {
                    continue; // Skip non-existent tracks
                }

                Map<String, Object> trackInfo = new LinkedHashMap<>();

                // Basic track properties
                trackInfo.put("index", i);
                String trackName = track.name().get();
                trackInfo.put("name", trackName);

                String trackType = track.trackType().get().toLowerCase();
                trackInfo.put("type", trackType);

                // Apply type filter if specified
                if (typeFilter != null && !typeFilter.toLowerCase().equals(trackType)) {
                    continue;
                }

                trackInfo.put("is_group", track.isGroup().get());

                // Get parent group index from mapping
                trackInfo.put("parent_group_index", parentGroupMapping.get(trackName));

                // Get track activation status
                trackInfo.put("activated", track.isActivated().get());

                // Get track color and convert to RGB format
                trackInfo.put("color", formatTrackColor(track.color().get()));

                // Check if this track is selected
                boolean isSelected = selectedTrackName != null && selectedTrackName.equals(trackName);
                trackInfo.put("is_selected", isSelected);

                // Get devices on this track using the pre-existing device bank
                List<Map<String, Object>> devices = getTrackDevices(i);
                trackInfo.put("devices", devices);

                tracksInfo.add(trackInfo);
            }

            logger.info("BitwigApiFacade: Retrieved " + tracksInfo.size() + " tracks");
        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Error getting tracks info: " + e.getMessage());
        }

        return tracksInfo;
    }

    /**
     * Build a whole-project snapshot of the track tree using stable channel UUIDs.
     *
     * Use a flat track bank so every track in the document is included (nested/grouped
     * tracks, effect tracks and the master track). Each track reports its stable {@code id}
     * ({@link Channel#channelId()}) and its {@code parent_id}, letting a client reconstruct
     * the full hierarchy. {@code root_group_id} identifies the project root.
     *
     * @return a map with project info and a flat list of tracks (each carrying stable ids)
     */
    public Map<String, Object> getProjectSnapshot() {
        logger.info("BitwigApiFacade: Building project snapshot");
        Map<String, Object> snapshot = new LinkedHashMap<>();

        snapshot.put("project_name", getProjectName());

        String rootId = null;
        try {
            rootId = emptyToNull(rootTrackGroup.channelId().get());
        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Unable to read root group id: " + e.getMessage());
        }
        snapshot.put("root_group_id", rootId);

        int totalTracks = 0;
        try {
            totalTracks = flatTrackBank.itemCount().get();
        } catch (Exception ignored) {
            // itemCount may be unavailable in rare cases; fall back to counted tracks below
        }
        snapshot.put("track_count", totalTracks);
        snapshot.put("bank_capacity", flatTrackBank.getSizeOfBank());

        // Authoritative parent/child linkage from each track's child bank. The per-track
        // parent track is unusable for groups (it reports the group itself), and collapsed
        // groups hide their children from the flat bank entirely.
        Map<String, String> childToParent = new LinkedHashMap<>();
        Map<String, List<String>> childrenById = new LinkedHashMap<>();
        Map<String, Map<String, Object>> knownChildInfo = new LinkedHashMap<>();
        for (int i = 0; i < flatTrackBank.getSizeOfBank(); i++) {
            Track track = flatTrackBank.getItemAt(i);
            if (!track.exists().get() || !track.isGroup().get()) {
                continue;
            }
            String groupId = emptyToNull(track.channelId().get());
            if (groupId == null) {
                continue;
            }
            TrackBank children = flatChildTrackBanks.get(i);
            for (int j = 0; j < children.getSizeOfBank(); j++) {
                Track child = children.getItemAt(j);
                if (!child.exists().get()) {
                    continue;
                }
                String childId = emptyToNull(child.channelId().get());
                if (childId == null || childId.equals(groupId)) {
                    continue;
                }
                childToParent.put(childId, groupId);
                childrenById.computeIfAbsent(groupId, k -> new ArrayList<>()).add(childId);
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("name", child.name().get());
                info.put("type", child.trackType().get().toLowerCase());
                info.put("is_group", child.isGroup().get());
                knownChildInfo.put(childId, info);
            }
        }

        List<Map<String, Object>> tracks = new ArrayList<>();
        List<String> seenIds = new ArrayList<>();
        for (int i = 0; i < flatTrackBank.getSizeOfBank(); i++) {
            Track track = flatTrackBank.getItemAt(i);
            if (!track.exists().get()) {
                continue;
            }

            Map<String, Object> t = new LinkedHashMap<>();
            String id = emptyToNull(track.channelId().get());
            t.put("id", id);
            if (id != null) {
                seenIds.add(id);
            }

            // Parent id: prefer the child-bank linkage; fall back to the per-track parent
            // track (valid for non-group tracks). For top-level tracks this is the root
            // group id.
            String parentId = id != null ? childToParent.get(id) : null;
            if (parentId == null) {
                try {
                    Track parent = flatParentTracks.get(i);
                    if (parent.exists().get()) {
                        parentId = emptyToNull(parent.channelId().get());
                    }
                } catch (Exception ignored) {
                    // parent linkage is best-effort
                }
            }
            // The master/root track reports the root group's id as its own channelId; drop the
            // self-referencing parent so clients can rebuild the tree without cycles.
            if (parentId != null && parentId.equals(id)) {
                parentId = null;
            }
            // Groups whose real parent is unknown sit directly under the project root.
            if (parentId == null && id != null && !id.equals(rootId) && rootId != null) {
                parentId = rootId;
            }
            t.put("parent_id", parentId);
            t.put("is_top_level", parentId == null || parentId.equals(rootId));
            if (id != null && childrenById.containsKey(id)) {
                t.put("children_ids", childrenById.get(id));
            }

            t.put("bank_index", i);
            t.put("position", track.position().get());
            t.put("name", track.name().get());
            t.put("type", track.trackType().get().toLowerCase());
            t.put("is_group", track.isGroup().get());
            t.put("activated", track.isActivated().get());
            t.put("color", formatTrackColor(track.color().get()));
            t.put("muted", track.mute().get());
            t.put("soloed", track.solo().get());
            t.put("armed", track.arm().get());
            t.put("volume", track.volume().value().get());
            t.put("volume_str", safeDisplay(track.volume().displayedValue().get()));
            t.put("pan", track.pan().value().get());
            t.put("pan_str", safeDisplay(track.pan().displayedValue().get()));

            tracks.add(t);
        }

        // Tracks known from child banks but absent from the flat bank live inside
        // collapsed groups; report them with the limited info the child bank exposes.
        for (Map.Entry<String, Map<String, Object>> entry : knownChildInfo.entrySet()) {
            String id = entry.getKey();
            if (seenIds.contains(id)) {
                continue;
            }
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", id);
            t.put("parent_id", childToParent.get(id));
            t.put("is_top_level", false);
            t.put("name", entry.getValue().get("name"));
            t.put("type", entry.getValue().get("type"));
            t.put("is_group", entry.getValue().get("is_group"));
            t.put("hidden_in_collapsed_group", true);
            if (childrenById.containsKey(id)) {
                t.put("children_ids", childrenById.get(id));
            }
            tracks.add(t);
        }
        snapshot.put("tracks", tracks);

        logger.info("BitwigApiFacade: Project snapshot built with " + tracks.size()
            + " tracks (total reported: " + totalTracks + ")");
        return snapshot;
    }

    /**
     * Return null for null/blank strings, otherwise the original string.
     */
    private static String emptyToNull(String s) {
        return (s == null || s.trim().isEmpty()) ? null : s;
    }

    /**
     * Read the non-empty FX slot chain names of a device, or an empty list if none.
     */
    private List<String> readSlotNames(Device device) {
        List<String> names = new ArrayList<>();
        try {
            String[] slots = device.slotNames().get();
            if (slots != null) {
                for (String s : slots) {
                    if (s != null && !s.trim().isEmpty()) {
                        names.add(s);
                    }
                }
            }
        } catch (Exception ignored) {
            // slot names are best-effort
        }
        return names;
    }

    /**
     * Read the nested device tree (layers, drum pads and FX slots) of a device on any track.
     *
     * Point a dedicated, non-following inspector cursor at the target device and read the
     * devices contained in each of its layers, drum pads and FX slot chains. Containers
     * found inside are visited in turn (breadth-first, by re-navigating the inspector
     * along the container path) until maxDepth container levels have been expanded. The
     * user's selection is not affected.
     *
     * Each visited level costs at least one cursor settle delay, so deep trees take longer
     * to read; traversal stops early (reported via "truncated": true) if the node or time
     * budget is exhausted.
     *
     * @param trackIndex  0-based track index (optional if trackName is given)
     * @param trackName   exact, case-sensitive track name (optional if trackIndex is given)
     * @param deviceIndex 0-based index of the device in the track's top-level chain
     * @param maxDepth    container levels to expand (1 = direct contents only); null for default
     * @return a map describing the device and its nested layers/drum pads/slots
     */
    public Map<String, Object> getDeviceTree(Integer trackIndex, String trackName, int deviceIndex,
            Integer maxDepth) throws BitwigApiException {
        final String operation = "get_device_tree";

        if (inspectorDevice == null) {
            throw new BitwigApiException(ErrorCode.BITWIG_API_ERROR, operation,
                "Device tree inspector is unavailable (failed to initialize)");
        }

        // Resolve the target track index.
        int resolvedIndex;
        if (trackIndex != null) {
            if (trackIndex < 0 || trackIndex >= trackBank.getSizeOfBank()) {
                throw new BitwigApiException(ErrorCode.INVALID_RANGE, operation,
                    "Track index " + trackIndex + " is out of range [0, " + (trackBank.getSizeOfBank() - 1) + "]");
            }
            if (!trackBank.getItemAt(trackIndex).exists().get()) {
                throw new BitwigApiException(ErrorCode.TRACK_NOT_FOUND, operation,
                    "Track at index " + trackIndex + " does not exist");
            }
            resolvedIndex = trackIndex;
        } else if (trackName != null && !trackName.trim().isEmpty()) {
            resolvedIndex = getTrackIndexByName(trackName);
            if (resolvedIndex == -1) {
                throw new BitwigApiException(ErrorCode.TRACK_NOT_FOUND, operation,
                    "No track found with name '" + trackName + "'", Map.of("trackName", trackName));
            }
        } else {
            throw new BitwigApiException(ErrorCode.INVALID_PARAMETER, operation,
                "Either track_index or track_name must be provided");
        }

        DeviceBank deviceBank = trackDeviceBanks.get(resolvedIndex);
        if (deviceIndex < 0 || deviceIndex >= deviceBank.getSizeOfBank()) {
            throw new BitwigApiException(ErrorCode.INVALID_RANGE, operation,
                "Device index " + deviceIndex + " is out of range [0, " + (deviceBank.getSizeOfBank() - 1) + "]");
        }
        Device target = deviceBank.getItemAt(deviceIndex);
        if (!target.exists().get()) {
            throw new BitwigApiException(ErrorCode.DEVICE_NOT_SELECTED, operation,
                "No device at index " + deviceIndex + " on the requested track");
        }
        final Track targetTrack = trackBank.getItemAt(resolvedIndex);

        int depth = maxDepth != null ? maxDepth : Constants.DEFAULT_INSPECTOR_DEPTH;
        if (depth < 1 || depth > Constants.MAX_INSPECTOR_DEPTH) {
            throw new BitwigApiException(ErrorCode.INVALID_RANGE, operation,
                "max_depth must be in range [1, " + Constants.MAX_INSPECTOR_DEPTH + "]");
        }

        // Traverse on the control thread via scheduled tasks; marshal the result back
        // through a future. The traversal enforces its own node and time budget.
        DeviceTreeWalk walk = new DeviceTreeWalk(targetTrack, target, resolvedIndex, deviceIndex, depth);
        host.scheduleTask(walk::start, 0);

        try {
            return walk.future.get(Constants.INSPECTOR_DEADLINE_MS + 5_000, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            throw new BitwigApiException(ErrorCode.BITWIG_API_ERROR, operation,
                "Failed to read device tree: " + e.getMessage());
        }
    }

    // Path step kinds for re-navigating the inspector cursor into nested device chains.
    private static final int STEP_LAYER = 0;
    private static final int STEP_PAD = 1;
    private static final int STEP_SLOT = 2;

    /**
     * One hop of an inspector path: enter the given container of the current device
     * (layer index, drum pad key, or FX slot name), then advance to the chain device
     * at {@code deviceIndex}.
     */
    private record InspectorStep(int kind, int index, String name, int deviceIndex) {}

    /**
     * Breadth-first traversal of a device's nested containers using the single inspector
     * cursor, so shallow levels complete before deeper ones if the budget runs out. All
     * work runs on the control thread in scheduled tasks; each visited node costs one
     * cursor settle delay plus one per FX slot read.
     */
    private final class DeviceTreeWalk {
        final CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();

        private final Track track;
        private final Device rootDevice;
        private final int maxDepth;
        private final long deadline;
        private final Map<String, Object> result;
        private final Map<String, Object> rootInfo;
        private final ArrayDeque<PendingNode> queue = new ArrayDeque<>();
        private int nodesVisited = 0;
        private boolean truncated = false;

        /** A container device awaiting a visit, addressed by its path from the root device. */
        private record PendingNode(List<InspectorStep> path, int depth, Map<String, Object> info) {}

        DeviceTreeWalk(Track track, Device rootDevice, int trackIndex, int deviceIndex, int maxDepth) {
            this.track = track;
            this.rootDevice = rootDevice;
            this.maxDepth = maxDepth;
            this.deadline = System.currentTimeMillis() + Constants.INSPECTOR_DEADLINE_MS;
            this.rootInfo = new LinkedHashMap<>();
            this.result = new LinkedHashMap<>();
            result.put("track_index", trackIndex);
            result.put("device_index", deviceIndex);
            result.put("max_depth", maxDepth);
            result.put("device", rootInfo);
        }

        void start() {
            queue.add(new PendingNode(List.of(), 1, rootInfo));
            visitNext();
        }

        private void visitNext() {
            if (queue.isEmpty()) {
                complete();
                return;
            }
            if (nodesVisited >= Constants.MAX_INSPECTOR_NODES || System.currentTimeMillis() > deadline) {
                truncated = true;
                complete();
                return;
            }
            PendingNode node = queue.poll();
            try {
                navigateTo(node.path());
                host.scheduleTask(() -> {
                    try {
                        readNode(node);
                    } catch (Throwable t) {
                        future.completeExceptionally(t);
                    }
                }, Constants.INSPECTOR_SETTLE_MS);
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        }

        /**
         * Re-position the inspector cursor from the root device along the given path.
         * The host executes these commands in order, so they can be issued back to back;
         * only reading values requires a settle delay afterwards.
         */
        private void navigateTo(List<InspectorStep> path) {
            inspectorTrack.selectChannel(track);
            inspectorDevice.selectDevice(rootDevice);
            for (InspectorStep step : path) {
                switch (step.kind()) {
                    case STEP_LAYER -> inspectorDevice.selectFirstInLayer(step.index());
                    case STEP_PAD -> inspectorDevice.selectFirstInKeyPad(step.index());
                    case STEP_SLOT -> inspectorDevice.selectFirstInSlot(step.name());
                    default -> throw new IllegalStateException("Unknown step kind: " + step.kind());
                }
                for (int i = 0; i < step.deviceIndex(); i++) {
                    inspectorDevice.selectNext();
                }
            }
        }

        /**
         * Read the device the inspector currently points at: identity, flags, layer and
         * drum pad contents. FX slot contents follow asynchronously (one cursor-slot hop
         * per slot), after which the node is finished.
         */
        private void readNode(PendingNode node) {
            nodesVisited++;
            Map<String, Object> info = node.info();

            // Sanity-check the navigation: a nested node already carries the name observed
            // in its parent's chain. If the cursor reports a different device, the hop did
            // not land; report it instead of attaching the wrong subtree.
            String cursorName = inspectorDevice.name().get();
            String expectedName = (String) info.get("name");
            if (expectedName != null && !expectedName.equals(cursorName)) {
                info.put("expand_error", "Inspector could not navigate into this device");
                visitNext();
                return;
            }

            info.put("name", cursorName);
            info.put("type", mapDeviceType(inspectorDevice.deviceType().get()));
            boolean hasDrumPads = inspectorDevice.hasDrumPads().get();
            info.put("has_layers", inspectorDevice.hasLayers().get());
            info.put("has_drum_pads", hasDrumPads);
            info.put("has_slots", inspectorDevice.hasSlots().get());

            // A drum machine exposes its pads through the layer bank as well; report the
            // pad view only, so each chain appears (and is expanded) exactly once.
            List<Map<String, Object>> layers = new ArrayList<>();
            if (!hasDrumPads) {
                for (int i = 0; i < inspectorLayerBank.getSizeOfBank(); i++) {
                    DeviceLayer layer = inspectorLayerBank.getItemAt(i);
                    if (!layer.exists().get()) {
                        continue;
                    }
                    Map<String, Object> layerInfo = new LinkedHashMap<>();
                    layerInfo.put("index", i);
                    layerInfo.put("name", emptyToNull(layer.name().get()));
                    layerInfo.put("devices", readNestedDevices(inspectorLayerDeviceBanks.get(i)));
                    layers.add(layerInfo);
                }
            }
            info.put("layers", layers);

            List<Map<String, Object>> drumPads = new ArrayList<>();
            int padScrollPosition = inspectorDrumPadBank.scrollPosition().get();
            for (int i = 0; i < inspectorDrumPadBank.getSizeOfBank(); i++) {
                DrumPad pad = inspectorDrumPadBank.getItemAt(i);
                if (!pad.exists().get()) {
                    continue;
                }
                Map<String, Object> padInfo = new LinkedHashMap<>();
                padInfo.put("index", i);
                padInfo.put("key", padScrollPosition + i);
                padInfo.put("name", emptyToNull(pad.name().get()));
                padInfo.put("devices", readNestedDevices(inspectorPadDeviceBanks.get(i)));
                drumPads.add(padInfo);
            }
            info.put("drum_pads", drumPads);

            info.put("slots", new ArrayList<Map<String, Object>>());
            readSlotContents(node, readSlotNames(inspectorDevice), 0);
        }

        /**
         * Read the device chain behind each named FX slot of the current device by pointing
         * the inspector's slot cursor at one slot at a time, with a settle delay per hop.
         */
        @SuppressWarnings("unchecked")
        private void readSlotContents(PendingNode node, List<String> slotNames, int slotPos) {
            if (slotPos >= slotNames.size() || !(inspectorSlot instanceof CursorDeviceSlot slotCursor)) {
                finishNode(node);
                return;
            }
            String slotName = slotNames.get(slotPos);
            try {
                slotCursor.selectSlot(slotName);
                host.scheduleTask(() -> {
                    try {
                        Map<String, Object> slotInfo = new LinkedHashMap<>();
                        slotInfo.put("name", slotName);
                        slotInfo.put("devices", readNestedDevices(inspectorSlotDeviceBank));
                        ((List<Map<String, Object>>) node.info().get("slots")).add(slotInfo);
                        readSlotContents(node, slotNames, slotPos + 1);
                    } catch (Throwable t) {
                        future.completeExceptionally(t);
                    }
                }, Constants.INSPECTOR_SETTLE_MS);
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        }

        /**
         * Queue any container devices found inside the just-read node for their own visit
         * (unless the depth budget is spent), then move on to the next pending node.
         */
        @SuppressWarnings("unchecked")
        private void finishNode(PendingNode node) {
            if (node.depth() < maxDepth) {
                Map<String, Object> info = node.info();
                for (Map<String, Object> layer : (List<Map<String, Object>>) info.get("layers")) {
                    enqueueContainers(node, layer, STEP_LAYER, (Integer) layer.get("index"), null);
                }
                for (Map<String, Object> pad : (List<Map<String, Object>>) info.get("drum_pads")) {
                    enqueueContainers(node, pad, STEP_PAD, (Integer) pad.get("key"), null);
                }
                for (Map<String, Object> slot : (List<Map<String, Object>>) info.get("slots")) {
                    enqueueContainers(node, slot, STEP_SLOT, 0, (String) slot.get("name"));
                }
            }
            visitNext();
        }

        /**
         * Queue the container devices of one chain (a layer, drum pad or slot entry).
         */
        @SuppressWarnings("unchecked")
        private void enqueueContainers(PendingNode parent, Map<String, Object> chain,
                int stepKind, int stepIndex, String stepName) {
            for (Map<String, Object> device : (List<Map<String, Object>>) chain.get("devices")) {
                boolean isContainer = Boolean.TRUE.equals(device.get("has_layers"))
                    || Boolean.TRUE.equals(device.get("has_drum_pads"))
                    || Boolean.TRUE.equals(device.get("has_slots"));
                if (!isContainer) {
                    continue;
                }
                List<InspectorStep> path = new ArrayList<>(parent.path());
                path.add(new InspectorStep(stepKind, stepIndex, stepName, (Integer) device.get("index")));
                queue.addLast(new PendingNode(path, parent.depth() + 1, device));
            }
        }

        private void complete() {
            result.put("nodes_visited", nodesVisited);
            result.put("truncated", truncated);
            future.complete(result);
        }
    }

    /**
     * Summarise the existing devices in a nested device chain. Each entry reports its own
     * nesting flags so a client can recurse into it with another get_device_tree call.
     */
    private List<Map<String, Object>> readNestedDevices(DeviceBank deviceBank) {
        List<Map<String, Object>> devices = new ArrayList<>();
        for (int i = 0; i < deviceBank.getSizeOfBank(); i++) {
            Device d = deviceBank.getItemAt(i);
            if (!d.exists().get()) {
                continue;
            }
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("index", i);
            info.put("name", d.name().get());
            info.put("type", mapDeviceType(d.deviceType().get()));
            info.put("bypassed", !d.isEnabled().get());
            info.put("is_plugin", d.isPlugin().get());
            info.put("has_layers", d.hasLayers().get());
            info.put("has_drum_pads", d.hasDrumPads().get());
            info.put("has_slots", d.hasSlots().get());
            devices.add(info);
        }
        return devices;
    }

    /**
     * Gets device information for a specific track by index.
     *
     * @param trackIndex The index of the track to get devices from
     * @return A list of device information maps
     */
    private List<Map<String, Object>> getTrackDevices(int trackIndex) {
        List<Map<String, Object>> devices = new ArrayList<>();

        try {
            // Use the pre-existing device bank for this track that was created in the constructor
            // and already has its properties marked as interested
            if (trackIndex < 0 || trackIndex >= trackDeviceBanks.size()) {
                logger.warn("BitwigApiFacade: Invalid track index for devices: " + trackIndex);
                return devices;
            }

            DeviceBank deviceBank = trackDeviceBanks.get(trackIndex);
            Track track = trackBank.getItemAt(trackIndex);

            // Create device info for each existing device
            for (int i = 0; i < deviceBank.getSizeOfBank(); i++) {
                Device device = deviceBank.getItemAt(i);

                // Check if device exists - this should work since markInterested() was called in constructor
                if (!device.exists().get()) {
                    continue;
                }

                Map<String, Object> deviceInfo = new LinkedHashMap<>();
                deviceInfo.put("index", i);

                // Get device name
                String deviceName = device.name().get();
                deviceInfo.put("name", deviceName);

                // Get device type
                String deviceType = device.deviceType().get();
                deviceInfo.put("type", deviceType);

                // Get device enabled status (bypassed = !enabled)
                boolean isEnabled = device.isEnabled().get();
                deviceInfo.put("bypassed", !isEnabled);

                devices.add(deviceInfo);
            }

            logger.info("BitwigApiFacade: Found " + devices.size() + " devices on track: " + track.name().get());

        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Error getting devices for track index " + trackIndex + ": " + e.getMessage());
        }

        return devices;
    }

    /**
     * Builds a mapping of track names to their parent group track indices.
     * This creates parent track objects for each track to determine hierarchy.
     *
     * @return A map where keys are track names and values are parent group indices (null if no parent)
     */
    private Map<String, Integer> buildParentGroupMapping() {
        Map<String, Integer> parentMapping = new LinkedHashMap<>();

        try {
            for (int i = 0; i < trackBank.getSizeOfBank(); i++) {
                Track track = trackBank.getItemAt(i);
                if (!track.exists().get()) {
                    continue;
                }

                String trackName = track.name().get();
                Integer parentGroupIndex = null;

                try {
                    // Create parent track object to check for parent group
                    Track parentTrack = track.createParentTrack(0, 0);
                    if (parentTrack != null && parentTrack.exists().get()) {
                        String parentName = parentTrack.name().get();

                        // Find the index of the parent track in our track bank
                        for (int j = 0; j < trackBank.getSizeOfBank(); j++) {
                            Track candidateParent = trackBank.getItemAt(j);
                            if (candidateParent.exists().get() &&
                                candidateParent.isGroup().get() &&
                                parentName.equals(candidateParent.name().get())) {
                                parentGroupIndex = j;
                                break;
                            }
                        }
                    }
                } catch (Exception e) {
                    logger.warn("BitwigApiFacade: Error determining parent for track " + trackName + ": " + e.getMessage());
                }

                parentMapping.put(trackName, parentGroupIndex);
            }
        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Error building parent group mapping: " + e.getMessage());
        }

        return parentMapping;
    }

    /**
     * Gets detailed information about a track by absolute project index.
     */
    public Map<String, Object> getTrackDetailsByIndex(int index) throws BitwigApiException {
        final String operation = "get_track_details";
        return WigAIErrorHandler.executeWithErrorHandling(operation, () -> {
            if (index < 0 || index >= trackBank.getSizeOfBank()) {
                throw new BitwigApiException(
                    ErrorCode.INVALID_RANGE,
                    operation,
                    "Track index must be between 0 and " + (trackBank.getSizeOfBank() - 1) + ", got: " + index,
                    Map.of("index", index, "max_index", trackBank.getSizeOfBank() - 1)
                );
            }
            Track track = trackBank.getItemAt(index);
            if (!track.exists().get()) {
                throw new BitwigApiException(ErrorCode.TRACK_NOT_FOUND, operation, "Track at index " + index + " does not exist", Map.of("index", index));
            }
            return buildDetailedTrackInfo(track, index);
        });
    }

    /**
     * Gets detailed information about a track by exact name (case-sensitive).
     */
    public Map<String, Object> getTrackDetailsByName(String trackName) throws BitwigApiException {
        final String operation = "get_track_details";
        return WigAIErrorHandler.executeWithErrorHandling(operation, () -> {
            ParameterValidator.validateNotEmpty(trackName, "track_name", operation);
            int index = findTrackIndexByName(trackName);
            return getTrackDetailsByIndex(index);
        });
    }

    /**
     * Gets detailed information about the currently selected track, or null if none.
     */
    public Map<String, Object> getSelectedTrackDetails() {
        try {
            if (!cursorTrack.exists().get()) {
                return null;
            }
            String name = cursorTrack.name().get();
            // Find index in current bank for consistency
            int index = -1;
            for (int i = 0; i < trackBank.getSizeOfBank(); i++) {
                Track t = trackBank.getItemAt(i);
                if (t.exists().get() && name.equals(t.name().get())) {
                    index = i;
                    break;
                }
            }
            // If not found in bank, attempt to build from cursor directly
            if (index >= 0) {
                return buildDetailedTrackInfo(trackBank.getItemAt(index), index);
            } else {
                // Build minimal from cursor and enrich where possible
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("index", -1);
                info.put("name", name);
                info.put("type", cursorTrack.trackType().get().toLowerCase());
                info.put("is_group", cursorTrack.isGroup().get());
                info.put("parent_group_index", null);
                info.put("activated", true);
                info.put("color", Constants.DEFAULT_COLOR);
                info.put("is_selected", true);
                info.put("devices", List.of());
                info.put("volume", cursorTrack.volume().value().get());
                info.put("volume_str", safeDisplay(cursorTrack.volume().displayedValue().get()));
                info.put("pan", cursorTrack.pan().value().get());
                info.put("pan_str", safeDisplay(cursorTrack.pan().displayedValue().get()));
                info.put("muted", cursorTrack.mute().get());
                info.put("soloed", cursorTrack.solo().get());
                info.put("armed", cursorTrack.arm().get());
                info.put("monitor_enabled", cursorTrack.isMonitoring().get());
                String mode = cursorTrack.monitorMode().get();
                boolean cursorAuto = mode != null && mode.toLowerCase().contains("auto");
                info.put("auto_monitor_enabled", cursorAuto);
                info.put("sends", List.of());
                info.put("clips", List.of());
                return info;
            }
        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Error getting selected track details: " + e.getMessage());
            return null;
        }
    }

    private String safeDisplay(String value) {
        return value != null ? value : "";
    }

    /**
     * Builds a detailed track info map including base fields, device summaries, channel params,
     * sends and clip launcher slots.
     */
    private Map<String, Object> buildDetailedTrackInfo(Track track, int index) {
        Map<String, Object> trackInfo = new LinkedHashMap<>();
        try {
            // Basic fields similar to getAllTracksInfo
            trackInfo.put("index", index);
            String trackName = track.name().get();
            trackInfo.put("name", trackName);
            String trackType = track.trackType().get().toLowerCase();
            trackInfo.put("type", trackType);
            trackInfo.put("is_group", track.isGroup().get());
            Map<String, Integer> parentMap = buildParentGroupMapping();
            trackInfo.put("parent_group_index", parentMap.get(trackName));
            trackInfo.put("activated", track.isActivated().get());
            trackInfo.put("color", formatTrackColor(track.color().get()));
            // Selected state
            boolean isSelected = cursorTrack.exists().get() && trackName.equals(cursorTrack.name().get());
            trackInfo.put("is_selected", isSelected);
            // Devices
            trackInfo.put("devices", getTrackDevices(index));

            // Channel parameters
            trackInfo.put("volume", track.volume().value().get());
            trackInfo.put("volume_str", safeDisplay(track.volume().displayedValue().get()));
            trackInfo.put("pan", track.pan().value().get());
            trackInfo.put("pan_str", safeDisplay(track.pan().displayedValue().get()));
            trackInfo.put("muted", track.mute().get());
            trackInfo.put("soloed", track.solo().get());
            trackInfo.put("armed", track.arm().get());
            // Monitoring (properties marked as interested in constructor)
            boolean monitoring = track.isMonitoring().get();
            String mode = track.monitorMode().get();
            boolean autoMon = mode != null && mode.toLowerCase().contains("auto");
            trackInfo.put("monitor_enabled", monitoring);
            trackInfo.put("auto_monitor_enabled", autoMon);

            // Sends
            List<Map<String, Object>> sends = new ArrayList<>();
            try {
                SendBank sendBank = track.sendBank();
                int sendCount = sendBank.getSizeOfBank();
                for (int i = 0; i < sendCount; i++) {
                    Send send = sendBank.getItemAt(i);
                    Map<String, Object> sendMap = new LinkedHashMap<>();
                    sendMap.put("name", send.name().get());
                    sendMap.put("volume", send.value().get());
                    sendMap.put("volume_str", safeDisplay(send.displayedValue().get()));
                    sendMap.put("activated", send.isEnabled().get());
                    sends.add(sendMap);
                }
            } catch (Exception e) {
                logger.warn("BitwigApiFacade: Error reading sends for track " + trackName + ": " + e.getMessage());
            }
            trackInfo.put("sends", sends);

            // Clips
            List<Map<String, Object>> clips = new ArrayList<>();
            try {
                ClipLauncherSlotBank slotBank = track.clipLauncherSlotBank();
                int slots = slotBank.getSizeOfBank();
                for (int s = 0; s < slots; s++) {
                    ClipLauncherSlot slot = slotBank.getItemAt(s);
                    Map<String, Object> slotMap = new LinkedHashMap<>();
                    slotMap.put("slot_index", s);
                    // Scene name from scene bank facade
                    String sceneName = getSceneName(s);
                    slotMap.put("scene_name", sceneName);
                    boolean hasContent = false;
                    try { hasContent = slot.hasContent().get(); } catch (Exception ignored) {}
                    slotMap.put("has_content", hasContent);

                    // Clip name from slot name value if available
                    String clipName = null;
                    try {
                        clipName = slot.name().get();
                        if (clipName != null && clipName.trim().isEmpty()) clipName = null;
                    } catch (Exception ignored) {}
                    slotMap.put("clip_name", clipName);
                    try {
                        Color c = slot.color().get();
                        slotMap.put("clip_color", c != null ? formatTrackColor(c) : null);
                    } catch (Exception e) {
                        slotMap.put("clip_color", null);
                    }
                    // Removed unsupported length / is_looping fields

                    // Playback state flags
                    try { slotMap.put("is_playing", slot.isPlaying().get()); } catch (Exception e) { slotMap.put("is_playing", null); }
                    try { slotMap.put("is_recording", slot.isRecording().get()); } catch (Exception e) { slotMap.put("is_recording", null); }
                    try { slotMap.put("is_playback_queued", slot.isPlaybackQueued().get()); } catch (Exception e) { slotMap.put("is_playback_queued", null); }

                    clips.add(slotMap);
                }
            } catch (Exception e) {
                logger.warn("BitwigApiFacade: Error reading clip slots for track " + trackName + ": " + e.getMessage());
            }
            trackInfo.put("clips", clips);
        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Error building detailed track info: " + e.getMessage());
        }
        return trackInfo;
    }

    /**
     * Formats a ColorValue object into an RGB string format.
     */
    private String formatTrackColor(Color colorValue) {
        try {
            return String.format("rgb(%d,%d,%d)",
                (int) (colorValue.getRed() * 255),
                (int) (colorValue.getGreen() * 255),
                (int) (colorValue.getBlue() * 255));

        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Error formatting track color: " + e.getMessage());
            return Constants.DEFAULT_COLOR; // Default gray fallback
        }
    }

    /**
     * Gets detailed device information for a specific track identified by index, name, or selected track.
     *
     * @param trackIndex The 0-based track index (optional)
     * @param trackName The exact track name (optional)
     * @param getSelected Whether to get devices for the selected track (optional)
     * @return List of device summary objects with detailed information
     * @throws BitwigApiException if the track is not found or API access fails
     */
    public List<Map<String, Object>> getDevicesOnTrack(Integer trackIndex, String trackName, Boolean getSelected)
            throws BitwigApiException {
        final String operation = "getDevicesOnTrack";

        try {
            Track targetTrack = null;
            int resolvedTrackIndex = -1;

            // Resolve target track based on parameters
            if (trackIndex != null) {
                // Track by index
                if (trackIndex < 0 || trackIndex >= trackBank.getSizeOfBank()) {
                    throw new BitwigApiException(ErrorCode.INVALID_RANGE, operation,
                        "Track index " + trackIndex + " is out of range [0, " + (trackBank.getSizeOfBank() - 1) + "]");
                }

                targetTrack = trackBank.getItemAt(trackIndex);
                if (!targetTrack.exists().get()) {
                    throw new BitwigApiException(ErrorCode.TRACK_NOT_FOUND, operation,
                        "Track at index " + trackIndex + " does not exist");
                }
                resolvedTrackIndex = trackIndex;

            } else if (trackName != null) {
                // Track by name - find exact match
                for (int i = 0; i < trackBank.getSizeOfBank(); i++) {
                    Track track = trackBank.getItemAt(i);
                    if (track.exists().get() && trackName.equals(track.name().get())) {
                        targetTrack = track;
                        resolvedTrackIndex = i;
                        break;
                    }
                }

                if (targetTrack == null) {
                    throw new BitwigApiException(ErrorCode.TRACK_NOT_FOUND, operation,
                        "No track found with name '" + trackName + "'");
                }

            } else if (Boolean.TRUE.equals(getSelected)) {
                // Use selected track (cursor track)
                if (!cursorTrack.exists().get()) {
                    throw new BitwigApiException(ErrorCode.TRACK_NOT_FOUND, operation,
                        "No track is currently selected");
                }

                // Find the index of the cursor track in the track bank
                String selectedTrackName = cursorTrack.name().get();
                for (int i = 0; i < trackBank.getSizeOfBank(); i++) {
                    Track track = trackBank.getItemAt(i);
                    if (track.exists().get() && selectedTrackName.equals(track.name().get())) {
                        targetTrack = track;
                        resolvedTrackIndex = i;
                        break;
                    }
                }

                if (targetTrack == null) {
                    throw new BitwigApiException(ErrorCode.TRACK_NOT_FOUND, operation,
                        "Selected track not found in track bank");
                }
            }

            if (targetTrack == null) {
                throw new BitwigApiException(ErrorCode.INVALID_PARAMETER, operation,
                    "No valid track identifier provided");
            }

            // Get devices for the resolved track
            return getDetailedTrackDevices(resolvedTrackIndex, targetTrack);

        } catch (BitwigApiException e) {
            throw e;
        } catch (Exception e) {
            logger.error("BitwigApiFacade: Unexpected error in " + operation + ": " + e.getMessage());
            throw new BitwigApiException(ErrorCode.BITWIG_API_ERROR, operation,
                "Failed to get devices for track: " + e.getMessage());
        }
    }

    /**
     * Gets detailed device information for a specific track with enhanced device details.
     *
     * @param trackIndex The resolved track index
     * @param track The target track object
     * @return List of detailed device information maps
     */
    private List<Map<String, Object>> getDetailedTrackDevices(int trackIndex, Track track) {
        List<Map<String, Object>> devices = new ArrayList<>();

        try {
            // Use the pre-existing device bank for this track
            if (trackIndex < 0 || trackIndex >= trackDeviceBanks.size()) {
                logger.warn("BitwigApiFacade: Invalid track index for devices: " + trackIndex);
                return devices;
            }

            DeviceBank deviceBank = trackDeviceBanks.get(trackIndex);

            // Get cursor device info for selection comparison (only if we have a selected track and device)
            String selectedDeviceName = null;
            boolean isSelectedTrack = cursorTrack.exists().get() && track.name().get().equals(cursorTrack.name().get());
            if (isSelectedTrack && cursorDevice.exists().get()) {
                selectedDeviceName = cursorDevice.name().get();
            }

            // Iterate through device bank with proper enumeration
            for (int i = 0; i < deviceBank.getSizeOfBank(); i++) {
                Device device = deviceBank.getItemAt(i);

                // Check if device exists
                if (!device.exists().get()) {
                    continue;
                }

                Map<String, Object> deviceInfo = new LinkedHashMap<>();
                deviceInfo.put("index", i);

                // Get device name
                String deviceName = device.name().get();
                deviceInfo.put("name", deviceName);

                // Get and map device type
                String rawDeviceType = device.deviceType().get();
                String mappedType = mapDeviceType(rawDeviceType);
                deviceInfo.put("type", mappedType);

                // Get device bypassed status (bypassed = !enabled)
                boolean isEnabled = device.isEnabled().get();
                deviceInfo.put("bypassed", !isEnabled);

                // Plugin/preset metadata
                deviceInfo.put("is_plugin", device.isPlugin().get());
                deviceInfo.put("preset_name", emptyToNull(device.presetName().get()));
                deviceInfo.put("preset_category", emptyToNull(device.presetCategory().get()));
                deviceInfo.put("preset_creator", emptyToNull(device.presetCreator().get()));

                // Nested-structure flags (whether this device contains child chains)
                deviceInfo.put("is_nested", device.isNested().get());
                deviceInfo.put("has_layers", device.hasLayers().get());
                deviceInfo.put("has_drum_pads", device.hasDrumPads().get());
                deviceInfo.put("has_slots", device.hasSlots().get());
                deviceInfo.put("slot_names", readSlotNames(device));

                // Determine if this device is selected
                boolean isDeviceSelected = false;
                if (isSelectedTrack && selectedDeviceName != null) {
                    // Use name matching for device selection comparison
                    isDeviceSelected = deviceName.equals(selectedDeviceName);
                }
                deviceInfo.put("is_selected", isDeviceSelected);

                // Optional UI state fields - only include if available
                // Per story requirements, omit these fields if not available from API
                // deviceInfo.put("is_expanded", null);  // Omitted - not available from Controller API
                // deviceInfo.put("is_window_open", null);  // Omitted - not available from Controller API

                devices.add(deviceInfo);
            }

            logger.info("BitwigApiFacade: Found " + devices.size() + " devices on track: " + track.name().get());

        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Error getting detailed devices for track index " + trackIndex + ": " + e.getMessage());
        }

        return devices;
    }

    /**
     * Maps Bitwig device types to standardized type names.
     *
     * @param rawDeviceType The raw device type from Bitwig API
     * @return Mapped device type: "Instrument", "AudioFX", "NoteFX", or "Unknown"
     */
    private String mapDeviceType(String rawDeviceType) {
        if (rawDeviceType == null) {
            return "Unknown";
        }

        String lowerType = rawDeviceType.toLowerCase();

        if (lowerType.contains("instrument")) {
            return "Instrument";
        } else if (lowerType.contains("note") || lowerType.contains("midi")) {
            return "NoteFX";
        } else if (lowerType.contains("audio") || lowerType.contains("effect") || lowerType.contains("fx")) {
            return "AudioFX";
        } else {
            return "Unknown";
        }
    }

    /**
     * Gets detailed device information including remote controls and pages.
     *
     * @param trackIndex The track index (nullable)
     * @param trackName The track name (nullable)
     * @param deviceIndex The device index (nullable)
     * @param deviceName The device name (nullable)
     * @param getForSelectedDevice Whether to get selected device (nullable)
     * @return DeviceDetailsResult containing complete device information
     * @throws BitwigApiException if device/track not found or parameters invalid
     */
    public io.github.fabb.wigai.features.DeviceController.DeviceDetailsResult getDeviceDetails(
            Integer trackIndex, String trackName, Integer deviceIndex, String deviceName, Boolean getForSelectedDevice)
            throws BitwigApiException {
        final String operation = "getDeviceDetails";

        try {
            // Determine operation mode
            boolean isSelectedDeviceMode = Boolean.TRUE.equals(getForSelectedDevice) ||
                (trackIndex == null && trackName == null && deviceIndex == null && deviceName == null);

            if (isSelectedDeviceMode) {
                return getSelectedDeviceDetails();
            } else {
                return getTargetDeviceDetails(trackIndex, trackName, deviceIndex, deviceName);
            }

        } catch (BitwigApiException e) {
            throw e;
        } catch (Exception e) {
            logger.error("BitwigApiFacade: Unexpected error in " + operation + ": " + e.getMessage());
            throw new BitwigApiException(ErrorCode.BITWIG_API_ERROR, operation,
                "Failed to get device details: " + e.getMessage());
        }
    }

    /**
     * Gets details for the currently selected device.
     */
    private io.github.fabb.wigai.features.DeviceController.DeviceDetailsResult getSelectedDeviceDetails()
            throws BitwigApiException {
        final String operation = "getSelectedDeviceDetails";

        // Check if device is selected
        if (!cursorDevice.exists().get()) {
            throw new BitwigApiException(ErrorCode.DEVICE_NOT_SELECTED, operation,
                "No device is currently selected");
        }

        // Check if cursor track exists
        if (!cursorTrack.exists().get()) {
            throw new BitwigApiException(ErrorCode.TRACK_NOT_FOUND, operation,
                "No track is currently selected");
        }

        // Get track index directly from cursor track position
        int resolvedTrackIndex = cursorTrack.position().get();
        String selectedTrackName = cursorTrack.name().get();

        // Verify the position is within our track bank range
        if (resolvedTrackIndex < 0 || resolvedTrackIndex >= trackBank.getSizeOfBank()) {
            throw new BitwigApiException(ErrorCode.TRACK_NOT_FOUND, operation,
                "Selected track position " + resolvedTrackIndex + " is outside track bank range [0, " + (trackBank.getSizeOfBank() - 1) + "]");
        }

        // Get device basic properties
        String deviceName = cursorDevice.name().get();
        String rawDeviceType = cursorDevice.deviceType().get();
        String mappedType = mapDeviceType(rawDeviceType);
        boolean isEnabled = cursorDevice.isEnabled().get();
        boolean isBypassed = !isEnabled;

        // Find device index by comparing with devices in the track
        int deviceIndex = findDeviceIndexInTrack(resolvedTrackIndex, deviceName);

        // Get remote controls for the currently selected page
        List<ParameterInfo> remoteControls = getDeviceRemoteControlsFromCursor();

        return new io.github.fabb.wigai.features.DeviceController.DeviceDetailsResult(
            resolvedTrackIndex,
            selectedTrackName,
            deviceIndex,
            deviceName,
            mappedType,
            isBypassed,
            true, // is_selected = true since this is the selected device
            remoteControls
        );
    }

    /**
     * Gets details for a device specified by track and device identifiers.
     */
    private io.github.fabb.wigai.features.DeviceController.DeviceDetailsResult getTargetDeviceDetails(
            Integer trackIndex, String trackName, Integer deviceIndex, String deviceName)
            throws BitwigApiException {
        final String operation = "getTargetDeviceDetails";

        // Resolve target track
        Track targetTrack;
        int resolvedTrackIndex;

        if (trackIndex != null) {
            if (trackIndex < 0 || trackIndex >= trackBank.getSizeOfBank()) {
                throw new BitwigApiException(ErrorCode.INVALID_RANGE, operation,
                    "Track index " + trackIndex + " is out of range [0, " + (trackBank.getSizeOfBank() - 1) + "]");
            }
            Optional<Track> trackOpt = findTrackByIndex(trackIndex);
            if (trackOpt.isEmpty()) {
                throw new BitwigApiException(ErrorCode.TRACK_NOT_FOUND, operation,
                    "Track at index " + trackIndex + " does not exist");
            }
            targetTrack = trackOpt.get();
            resolvedTrackIndex = trackIndex;
        } else if (trackName != null) {
            Optional<Track> trackOpt = findTrackByName(trackName);
            if (trackOpt.isEmpty()) {
                throw new BitwigApiException(ErrorCode.TRACK_NOT_FOUND, operation,
                    "No track found with name '" + trackName + "'");
            }
            targetTrack = trackOpt.get();
            resolvedTrackIndex = getTrackIndexByName(trackName);
        } else {
            throw new BitwigApiException(ErrorCode.INVALID_PARAMETER, operation,
                "Either trackIndex or trackName must be provided");
        }

        // Resolve target device
        DeviceBank deviceBank = trackDeviceBanks.get(resolvedTrackIndex);
        Device targetDevice = null;
        int resolvedDeviceIndex = -1;

        if (deviceIndex != null) {
            if (deviceIndex < 0 || deviceIndex >= deviceBank.getSizeOfBank()) {
                throw new BitwigApiException(ErrorCode.INVALID_RANGE, operation,
                    "Device index " + deviceIndex + " is out of range [0, " + (deviceBank.getSizeOfBank() - 1) + "]");
            }
            targetDevice = deviceBank.getItemAt(deviceIndex);
            if (!targetDevice.exists().get()) {
                throw new BitwigApiException(ErrorCode.DEVICE_NOT_FOUND, operation,
                    "Device at index " + deviceIndex + " does not exist on track");
            }
            resolvedDeviceIndex = deviceIndex;
        } else if (deviceName != null) {
            for (int i = 0; i < deviceBank.getSizeOfBank(); i++) {
                Device device = deviceBank.getItemAt(i);
                if (device.exists().get() && deviceName.equals(device.name().get())) {
                    targetDevice = device;
                    resolvedDeviceIndex = i;
                    break;
                }
            }
            if (targetDevice == null) {
                throw new BitwigApiException(ErrorCode.DEVICE_NOT_FOUND, operation,
                    "No device found with name '" + deviceName + "' on track");
            }
        } else {
            throw new BitwigApiException(ErrorCode.INVALID_PARAMETER, operation,
                "Either deviceIndex or deviceName must be provided");
        }

        // Get device basic properties
        String actualDeviceName = targetDevice.name().get();
        String rawDeviceType = targetDevice.deviceType().get();
        String mappedType = mapDeviceType(rawDeviceType);
        boolean isEnabled = targetDevice.isEnabled().get();
        boolean isBypassed = !isEnabled;

        // Determine if this device is selected by comparing with cursor device
        boolean isSelected = isDeviceSelectedComparison(resolvedTrackIndex, targetTrack.name().get(),
                                                       resolvedDeviceIndex, actualDeviceName);

        // Read remote controls by pointing the non-following inspector at the device,
        // so parameters are available without changing the user's selection.
        List<ParameterInfo> remoteControls = readRemoteControlsViaInspector(targetTrack, targetDevice);

        return new io.github.fabb.wigai.features.DeviceController.DeviceDetailsResult(
            resolvedTrackIndex,
            targetTrack.name().get(),
            resolvedDeviceIndex,
            actualDeviceName,
            mappedType,
            isBypassed,
            isSelected,
            remoteControls
        );
    }

    /**
     * Gets remote controls from the cursor device (selected device).
     *
     * This directly returns the existing device parameters since they represent
     * the same data (remote controls for the currently selected page).
     */
    private List<ParameterInfo> getDeviceRemoteControlsFromCursor() {
        // Direct access to selected device parameters - no conversion needed
        return getSelectedDeviceParameters();
    }

    /**
     * Read the remote controls (current page) of any device by pointing the non-following
     * inspector cursor at it, without changing the user's selection. Returns an empty list
     * if the inspector is unavailable or the read times out.
     */
    private List<ParameterInfo> readRemoteControlsViaInspector(Track track, Device device) {
        if (inspectorRemotes == null || inspectorTrack == null || inspectorDevice == null) {
            return new ArrayList<>();
        }

        CompletableFuture<List<ParameterInfo>> future = new CompletableFuture<>();
        host.scheduleTask(() -> {
            try {
                inspectorTrack.selectChannel(track);
                inspectorDevice.selectDevice(device);
                host.scheduleTask(() -> {
                    try {
                        List<ParameterInfo> parameters = new ArrayList<>();
                        for (int i = 0; i < inspectorRemotes.getParameterCount(); i++) {
                            RemoteControl parameter = inspectorRemotes.getParameter(i);
                            if (!parameter.exists().get()) {
                                continue;
                            }
                            String name = parameter.name().get();
                            if (name != null && name.trim().isEmpty()) {
                                name = null;
                            }
                            parameters.add(new ParameterInfo(
                                i, name, parameter.value().get(), parameter.displayedValue().get()));
                        }
                        future.complete(parameters);
                    } catch (Throwable t) {
                        future.completeExceptionally(t);
                    }
                }, Constants.INSPECTOR_SETTLE_MS);
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        }, 0);

        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            logger.warn("BitwigApiFacade: Remote control read via inspector failed: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * Finds the index of a device in a track by comparing names.
     */
    private int findDeviceIndexInTrack(int trackIndex, String deviceName) {
        if (trackIndex < 0 || trackIndex >= trackDeviceBanks.size()) {
            return -1;
        }

        DeviceBank deviceBank = trackDeviceBanks.get(trackIndex);
        for (int i = 0; i < deviceBank.getSizeOfBank(); i++) {
            Device device = deviceBank.getItemAt(i);
            if (device.exists().get() && deviceName.equals(device.name().get())) {
                return i;
            }
        }
        return -1; // Not found
    }

    /**
     * Determines if a device is selected by comparing with cursor device.
     */
    private boolean isDeviceSelectedComparison(int trackIndex, String trackName, int deviceIndex, String deviceName) {
        // Check if cursor device exists
        if (!cursorDevice.exists().get() || !cursorTrack.exists().get()) {
            return false;
        }

        // Compare track
        String selectedTrackName = cursorTrack.name().get();
        if (!trackName.equals(selectedTrackName)) {
            return false;
        }

        // Compare device name
        String selectedDeviceName = cursorDevice.name().get();
        return deviceName.equals(selectedDeviceName);
    }
}
