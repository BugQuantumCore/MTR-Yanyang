package org.mtr;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.LiteralCommandNode;
import lombok.Getter;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import org.apache.commons.io.FileUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import org.mtr.config.Config;
import org.mtr.core.Main;
import org.mtr.core.data.Lift;
import org.mtr.core.data.Position;
import org.mtr.core.data.Siding;
import org.mtr.core.data.Vehicle;
import org.mtr.core.operation.DepotOperationByName;
import org.mtr.core.operation.SetTime;
import org.mtr.core.serializer.SerializedDataBase;
import org.mtr.core.servlet.OperationProcessor;
import org.mtr.core.servlet.QueueObject;
import org.mtr.core.servlet.Webserver;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Utilities;
import org.mtr.core.tool.Vector;
import org.mtr.data.ArrivalsCacheServer;
import org.mtr.data.RailActionModule;
import org.mtr.data.ServerAiPassengerManager;
import org.mtr.data.ServerRailPaths;
import org.mtr.generated.lang.TranslationProvider;
import org.mtr.libraries.com.google.gson.JsonElement;
import org.mtr.libraries.com.google.gson.JsonParser;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectAVLTreeMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectArrayMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mixin.PlayerTeleportationStateAccessor;
import org.mtr.packet.*;
import org.mtr.registry.*;
import org.mtr.servlet.MinecraftOperationProcessor;
import org.mtr.servlet.RequestHelper;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.net.HttpURLConnection;
import java.net.URLConnection;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Main entry point and server-side mod coordinator.
 * Initialises all mod systems, manages packet registration and handling, synchronises world state
 * with the backend transport simulator, and handles player/dimension lifecycle events.
 */
public final class MTR {

        @Nullable
        private static Main main;
        /**
         * Returns the port of the webserver started by Transport Simulation Core, not the clientside webserver.
         * <br>{@code 0} means the integrated server is not running
         * <br>{@code -1} means the webserver is disabled
         */
        @Getter
        private static int serverPort;
        @Nullable
        private static Runnable sendWorldTimeUpdate;
        private static boolean canSendWorldTimeUpdate = true;
        /** Consecutive watchdog checks with no SET_TIME response; a single slow TSC tick must not halt the server. */
        private static int worldTimeMissedResponses;
        private static final int MAX_WORLD_TIME_MISSED_RESPONSES = 3;
        private static boolean isDedicatedServer = true;
        private static int serverTick;
        private static long lastSavedMillis;
        @Nullable
        private static Consumer<Webserver> webserverSetup;

        public static final String MOD_ID = "mtr";
        public static final CustomPacketPayload.Type<CustomPacketS2C> PACKET_IDENTIFIER_S2C = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MOD_ID, "packet_s2c"));
        public static final CustomPacketPayload.Type<CustomPacketC2S> PACKET_IDENTIFIER_C2S = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MOD_ID, "packet_c2s"));
        public static final Logger LOGGER = LogManager.getLogger("MinecraftTransitRailway");
        public static final int SECONDS_PER_MC_HOUR = 50;
        public static final int AUTOSAVE_INTERVAL = 30000;
        public static final RequestHelper REQUEST_HELPER = new RequestHelper();

        private static final int MILLIS_PER_MC_DAY = SECONDS_PER_MC_HOUR * Utilities.MILLIS_PER_SECOND * Utilities.HOURS_PER_DAY;
        /** Connect / read bound for the auxiliary HTTP helper, so a stalled host can never park a thread forever. */
        private static final int HTTP_TIMEOUT_MILLIS = 10_000;
        private static final Object2ObjectArrayMap<ServerLevel, RailActionModule> RAIL_ACTION_MODULES = new Object2ObjectArrayMap<>();
        private static final ObjectArrayList<String> WORLD_ID_LIST = new ObjectArrayList<>();
        private static final Object2ObjectAVLTreeMap<UUID, Runnable> RIDING_PLAYERS = new Object2ObjectAVLTreeMap<>();

        public static void init() {
                LOGGER.info("Starting Minecraft with arguments:\n{}", String.join("\n", ManagementFactory.getRuntimeMXBean().getInputArguments()));
                AsciiArt.print();
                Blocks.init();
                Items.init();
                BlockEntityTypes.init();
                PassengerEntityTypes.init();
                ItemGroups.init();
                SoundEvents.init();
                DataComponentTypes.init();

                RegistryServer.init();

                // Register packets
                RegistryServer.setupPackets();
                RegistryServer.registerPacket(PacketAddBalance.class, PacketAddBalance::new);
                RegistryServer.registerPacket(PacketApplyRailAction.class, PacketApplyRailAction::new);
                RegistryServer.registerPacket(PacketBenchmark.class, PacketBenchmark::new);
                RegistryServer.registerPacket(PacketBlockRails.class, PacketBlockRails::new);
                RegistryServer.registerPacket(PacketBroadcastRailActions.class, PacketBroadcastRailActions::new);
                RegistryServer.registerPacket(PacketCheckRouteIdHasDisabledAnnouncements.class, PacketCheckRouteIdHasDisabledAnnouncements::new);
                RegistryServer.registerPacket(PacketDeleteData.class, PacketDeleteData::new);
                RegistryServer.registerPacket(PacketDeleteRailAction.class, PacketDeleteRailAction::new);
                RegistryServer.registerPacket(PacketDepotClear.class, PacketDepotClear::new);
                RegistryServer.registerPacket(PacketDepotInstantDeploy.class, PacketDepotInstantDeploy::new);
                RegistryServer.registerPacket(PacketDepotGenerate.class, PacketDepotGenerate::new);
                RegistryServer.registerPacket(PacketDriveTrain.class, PacketDriveTrain::new);
                RegistryServer.registerPacket(PacketFetchArrivals.class, PacketFetchArrivals::new);
                RegistryServer.registerPacket(PacketFetchConflicts.class, PacketFetchConflicts::new);
                RegistryServer.registerPacket(PacketForwardClientRequest.class, PacketForwardClientRequest::new);
                RegistryServer.registerPacket(PacketUpdateKeyDispenserConfig.class, PacketUpdateKeyDispenserConfig::new);
                RegistryServer.registerPacket(PacketGetUniqueWorldId.class, PacketGetUniqueWorldId::new);
                RegistryServer.registerPacket(PacketOpenBlockEntityScreen.class, PacketOpenBlockEntityScreen::new);
                RegistryServer.registerPacket(PacketOpenDashboardScreen.class, PacketOpenDashboardScreen::new);
                RegistryServer.registerPacket(PacketOpenLiftCustomizationScreen.class, PacketOpenLiftCustomizationScreen::new);
                RegistryServer.registerPacket(PacketOpenTicketMachineScreen.class, PacketOpenTicketMachineScreen::new);
                RegistryServer.registerPacket(PacketPressLiftButton.class, PacketPressLiftButton::new);
                RegistryServer.registerPacket(PacketRequestData.class, PacketRequestData::new);
                RegistryServer.registerPacket(PacketSetRouteIdHasDisabledAnnouncements.class, PacketSetRouteIdHasDisabledAnnouncements::new);
                RegistryServer.registerPacket(PacketTurnOnBlockEntity.class, PacketTurnOnBlockEntity::new);
                RegistryServer.registerPacket(PacketUpdateData.class, PacketUpdateData::new);
                RegistryServer.registerPacket(PacketUpdateDynamicData.class, PacketUpdateDynamicData::new);
                RegistryServer.registerPacket(PacketUpdateEyeCandyConfig.class, PacketUpdateEyeCandyConfig::new);
                RegistryServer.registerPacket(PacketUpdateLastRailStyles.class, PacketUpdateLastRailStyles::new);
                RegistryServer.registerPacket(PacketUpdateLiftTrackFloorConfig.class, PacketUpdateLiftTrackFloorConfig::new);
                RegistryServer.registerPacket(PacketUpdatePIDSConfig.class, PacketUpdatePIDSConfig::new);
                RegistryServer.registerPacket(PacketUpdateRailwaySignConfig.class, PacketUpdateRailwaySignConfig::new);
                RegistryServer.registerPacket(PacketUpdateSignalConfig.class, PacketUpdateSignalConfig::new);
                RegistryServer.registerPacket(PacketUpdateTrainAnnouncerConfig.class, PacketUpdateTrainAnnouncerConfig::new);
                RegistryServer.registerPacket(PacketUpdateTrainScheduleSensorConfig.class, PacketUpdateTrainScheduleSensorConfig::new);
                RegistryServer.registerPacket(PacketUpdateTrainSensorConfig.class, PacketUpdateTrainSensorConfig::new);
                RegistryServer.registerPacket(PacketUpdateVehicleRidingEntities.class, PacketUpdateVehicleRidingEntities::new);

                // Register commands
                RegistryServer.registerCommands(dispatcher ->
                        {
                                final LiteralCommandNode<CommandSourceStack> command = dispatcher.register(Commands.literal("mtr")
                                        // Generate depot(s) by name
                                        .then(depotOperationFromCommand(Commands.literal("generatePath"), DepotOperation.GENERATE))
                                        // Clear depot(s) by name
                                        .then(depotOperationFromCommand(Commands.literal("clearTrains"), DepotOperation.CLEAR))
                                        // Instant deploy depot(s) by name
                                        .then(depotOperationFromCommand(Commands.literal("instantDeploy"), DepotOperation.INSTANT_DEPLOY))
                                        // Start a client-side frame-time benchmark on the requesting player's client
                                        .then(Commands.literal("benchmark")
                                                .then(Commands.literal("start").then(Commands.argument("seconds", IntegerArgumentType.integer(10, 600)).executes(context -> startBenchmark(context, false))))
                                                .then(Commands.literal("orbit").then(Commands.argument("seconds", IntegerArgumentType.integer(10, 600)).executes(context -> startBenchmark(context, true))))
                                                .then(Commands.literal("stop").executes(context -> {
                                                    final ServerPlayer serverPlayer = context.getSource().getPlayerOrException();
                                                    RegistryServer.sendPacketToClient(serverPlayer, new PacketBenchmark(false, 0, false));
                                                    context.getSource().sendSuccess(() -> Component.literal("Benchmark stop requested"), true);
                                                    return 1;
                                                })))
                                        // Send the live timetable conflict snapshot to the requesting player's client
                                        .then(Commands.literal("conflicts").executes(context -> {
                                                    final ServerPlayer serverPlayer = context.getSource().getPlayerOrException();
                                                    RegistryServer.sendPacketToClient(serverPlayer, new PacketFetchConflicts(org.mtr.data.SimulationConflicts.getSnapshot()));
                                                    return 1;
                                                }))
                                        // Force copy a world backup from one folder another
                                        .then(Commands.literal("restoreWorld").requires(serverCommandSource -> serverCommandSource.hasPermission(4)).then(Commands.argument("worldDirectory", StringArgumentType.string()).then(Commands.argument("backupDirectory", StringArgumentType.string()).executes(contextHandler -> {
                                                final Path runPath = contextHandler.getSource().getServer().getServerDirectory();
                                                final Path worldDirectory = runPath.resolve(StringArgumentType.getString(contextHandler, "worldDirectory"));
                                                final Path backupDirectory = runPath.resolve(StringArgumentType.getString(contextHandler, "backupDirectory"));
                                                final boolean worldDirectoryExists = Files.isDirectory(worldDirectory);
                                                final boolean backupDirectoryExists = Files.isDirectory(backupDirectory);
                                                if (worldDirectoryExists && backupDirectoryExists) {
                                                        try {
                                                                if (main != null) {
                                                                        main.stop();
                                                                }
                                                                contextHandler.getSource().sendSuccess(() -> Component.literal(String.format("Restoring world backup from %s to %s...", backupDirectory, worldDirectory)), true);
                                                                FileUtils.deleteDirectory(worldDirectory.toFile());
                                                                contextHandler.getSource().sendSuccess(() -> Component.literal("Deleting world complete"), true);
                                                                FileUtils.copyDirectory(backupDirectory.toFile(), worldDirectory.toFile());
                                                                contextHandler.getSource().sendSuccess(() -> Component.literal("Restoring world backup complete"), true);
                                                                System.exit(0);
                                                                return 1;
                                                        } catch (Exception e) {
                                                                contextHandler.getSource().sendFailure(Component.literal("Restoring world backup failed"));
                                                                LOGGER.error("", e);
                                                                return -1;
                                                        }
                                                } else {
                                                        if (backupDirectoryExists) {
                                                                contextHandler.getSource().sendFailure(Component.literal("World directory not found"));
                                                        } else if (worldDirectoryExists) {
                                                                contextHandler.getSource().sendFailure(Component.literal("Backup directory not found"));
                                                        } else {
                                                                contextHandler.getSource().sendFailure(Component.literal("Directories not found"));
                                                        }
                                                        return -1;
                                                }
                                        })))));
                                dispatcher.register(Commands.literal("minecraftTransitRailway").redirect(command));
                        }
                );

                // Register events
                EventRegistryServer.registerServerStarted(minecraftServer -> {
                        // Start up the backend
                        RAIL_ACTION_MODULES.clear();
                        WORLD_ID_LIST.clear();
                        minecraftServer.getAllLevels().forEach(serverWorld -> {
                                RAIL_ACTION_MODULES.put(serverWorld, new RailActionModule(serverWorld));
                                WORLD_ID_LIST.add(getWorldId(serverWorld));
                        });

                        Config.init(minecraftServer.getServerDirectory());
                        ServerRailPaths.start(Config.getServer().getUseThreadedSimulation());
                        final int defaultPort = Config.getServer().getWebserverPort();
                        serverPort = defaultPort <= 0 ? -1 : findFreePort(defaultPort);
                        main = new Main(minecraftServer.getWorldPath(LevelResource.ROOT).resolve("mtr"), serverPort, Config.getServer().getUseThreadedSimulation(), Config.getServer().getUseThreadedFileLoading(), webserverSetup, WORLD_ID_LIST.toArray(new String[0]));

                        serverTick = 0;
                        lastSavedMillis = System.currentTimeMillis();
                        canSendWorldTimeUpdate = true;
                        worldTimeMissedResponses = 0;
                        sendWorldTimeUpdate = () -> {
                                if (canSendWorldTimeUpdate) {
                                        canSendWorldTimeUpdate = false;
                                        sendMessageC2S(
                                                OperationProcessor.SET_TIME,
                                                minecraftServer,
                                                null,
                                                new SetTime(
                                                        (minecraftServer.overworld().getDayTime() + 6000) * SECONDS_PER_MC_HOUR,
                                                        MILLIS_PER_MC_DAY,
                                                        minecraftServer.getGameRules().getBoolean(GameRules.RULE_DAYLIGHT)
                                                ),
                                                response -> {
                                                        canSendWorldTimeUpdate = true;
                                                        worldTimeMissedResponses = 0;
                                                },
                                                SerializedDataBase.class
                                        );
                                } else {
                                        worldTimeMissedResponses++;
                                        if (worldTimeMissedResponses >= MAX_WORLD_TIME_MISSED_RESPONSES) {
                                                MTR.LOGGER.error("Transport Simulation Core has not responded for {} consecutive checks; stopping Minecraft server!", worldTimeMissedResponses);
                                                minecraftServer.halt(false);
                                                canSendWorldTimeUpdate = true; // In singleplayer, this gives the player opportunity to re-enter world.
                                                worldTimeMissedResponses = 0;
                                        } else {
                                                // A long world save / GC pause can delay one SET_TIME reply. Only halt
                                                // after several consecutive misses instead of on the first 25-second gap.
                                                MTR.LOGGER.warn("Transport Simulation Core has not answered the SET_TIME check yet ({}/{}); will retry", worldTimeMissedResponses, MAX_WORLD_TIME_MISSED_RESPONSES);
                                                canSendWorldTimeUpdate = true;
                                        }
                                }
                        };

                        LOGGER.info("Starting server as a {} server", isDedicatedServer ? "dedicated" : "non-dedicated");
                        if (isDedicatedServer && Config.getServer().forceShutDownStrayThreads()) {
                                StrayThreadManager.register(minecraftServer);
                        }

                        Main.CLIENT_NAME_RESOLVER = uuid -> {
                                final ServerPlayer serverPlayerEntity = minecraftServer.getPlayerList().getPlayer(uuid);
                                return serverPlayerEntity == null ? "" : serverPlayerEntity.getName().getString();
                        };
                });

                EventRegistryServer.registerServerStopping(minecraftServer -> {
                        ArrivalsCacheServer.clearAll();
                        ServerAiPassengerManager.clearAll();
                        org.mtr.data.SimulationConflicts.clear();
                        ServerRailPaths.stop();
                        if (main != null) {
                                main.stop();
                                main = null;
                        }
                        sendWorldTimeUpdate = null;
                        canSendWorldTimeUpdate = true;
                        worldTimeMissedResponses = 0;
                        RAIL_ACTION_MODULES.clear();
                        WORLD_ID_LIST.clear();
                        Main.CLIENT_NAME_RESOLVER = null;
                        serverPort = 0;
                        RIDING_PLAYERS.clear();
                });

                EventRegistryServer.registerStartServerTick(() -> {
                        if (sendWorldTimeUpdate != null && serverTick % (SECONDS_PER_MC_HOUR * 10) == 0) {
                                sendWorldTimeUpdate.run();
                        }

                        ArrivalsCacheServer.tickAll();
                        org.mtr.data.SimulationConflicts.tick();
                        serverTick++;

                        if (main != null) {
                                if (!Config.getServer().getUseThreadedSimulation()) {
                                        ServerRailPaths.beginTick();
                                        try {
                                                main.manualTick();
                                        } finally {
                                                ServerRailPaths.endTick();
                                        }
                                }

                                final long currentMillis = System.currentTimeMillis();
                                if (currentMillis - lastSavedMillis > AUTOSAVE_INTERVAL) {
                                        main.save();
                                        lastSavedMillis = currentMillis;
                                }
                        }

                        RIDING_PLAYERS.values().forEach(Runnable::run);
                });

                EventRegistryServer.registerEndWorldTick(serverWorld -> {
                        final RailActionModule railActionModule = RAIL_ACTION_MODULES.get(serverWorld);
                        if (railActionModule != null) {
                                railActionModule.tick();
                        }
                        try {
                                ServerAiPassengerManager.tick(serverWorld, getSimulatorForWorld(serverWorld));
                        } catch (Throwable t) {
                                LOGGER.warn("AI passenger server entity update failed for {}", getWorldId(serverWorld), t);
                        }

                        if (main != null) {
                                final String dimension = getWorldId(serverWorld);
                                main.processMessagesS2C(WORLD_ID_LIST.indexOf(dimension), queueObject -> MinecraftOperationProcessor.process(queueObject, serverWorld, dimension));
                        }
                });

                EventRegistryServer.registerPlayerJoin((minecraftServer, serverPlayerEntity) -> updatePlayer(serverPlayerEntity, false));
                EventRegistryServer.registerPlayerDisconnect((minecraftServer, serverPlayerEntity) -> {
                        RIDING_PLAYERS.remove(serverPlayerEntity.getUUID());
                        PacketBufferReceiver.clear(serverPlayerEntity);
                });
        }

        @Nullable
        private static Simulator getSimulatorForWorld(ServerLevel serverWorld) {
                final Main mainInstance = main;
                if (mainInstance == null) {
                        return null;
                }
                final String dimension = getWorldId(serverWorld);
                for (final Simulator simulator : mainInstance.getSimulators()) {
                        if (dimension.equals(simulator.dimension)) {
                                return simulator;
                        }
                }
                return null;
        }

        public static void getRailActionModule(ServerLevel serverWorld, Consumer<RailActionModule> consumer) {
                final RailActionModule railActionModule = RAIL_ACTION_MODULES.get(serverWorld);
                if (railActionModule != null) {
                        consumer.accept(railActionModule);
                }
        }

        public static <T extends SerializedDataBase> void sendMessageC2S(String key, @Nullable MinecraftServer minecraftServer, @Nullable Level world, SerializedDataBase data, @Nullable Consumer<T> consumer, @Nullable Class<T> responseDataClass) {
                if (main != null) {
                        main.sendMessageC2S(world == null ? null : WORLD_ID_LIST.indexOf(getWorldId(world)), new QueueObject(key, data, consumer == null || minecraftServer == null ? null : responseData -> minecraftServer.execute(() -> consumer.accept(responseData)), responseDataClass));
                }
        }

        public static BlockPos positionToBlockPos(Position position) {
                return new BlockPos((int) position.getX(), (int) position.getY(), (int) position.getZ());
        }

        public static Position blockPosToPosition(BlockPos blockPos) {
                return new Position(blockPos.getX(), blockPos.getY(), blockPos.getZ());
        }

        public static boolean isChunkLoaded(Level world, BlockPos blockPos) {
                // Section coordinates, not truncating division: blockPos.getX() / 16 rounds
                // toward zero, so every position in the chunk west/north of the origin (-16 to -1)
                // resolved to chunk 0 and the method answered for the wrong chunk.
                return world.getChunkSource().getChunkNow(blockPos.getX() >> 4, blockPos.getZ() >> 4) != null && world.hasChunksAt(blockPos, blockPos);
        }

        /**
         * Server-side edit permission: integrated-server (singleplayer/LAN host) players keep
         * the existing open editing model; on a dedicated server only creative players or
         * operators (permission level 2) may change stations, rails, signals or depots.
         */
        public static boolean canEdit(@Nullable ServerPlayer serverPlayerEntity) {
                if (serverPlayerEntity == null) {
                        return false;
                }
                if (!serverPlayerEntity.serverLevel().getServer().isDedicatedServer()) {
                        return true;
                }
                return serverPlayerEntity.isCreative() || serverPlayerEntity.hasPermissions(2);
        }

        public static boolean isPlayerRiding(ServerPlayer serverPlayerEntity) {
                return RIDING_PLAYERS.containsKey(serverPlayerEntity.getUUID());
        }

        /**
         * Server-side validation for an initial boarding request. The client packet carries
         * coordinates relative to the claimed vehicle, so they cannot be compared with the
         * player's world position; instead look up the vehicle (or lift) in the simulator and
         * require the player to actually be at it. Without this check a modified client could
         * toggle its server-side riding state (noPhysics/noGravity) from anywhere, but the old
         * relative-vs-world comparison rejected every legitimate driver-key boarding packet,
         * so the simulator never received the driver input and the train could not be driven
         * manually.
         */
        public static boolean isPlayerNearVehicle(ServerPlayer serverPlayerEntity, long sidingId, long vehicleId, double maxDistance) {
                final Main mainInstance = getMain();
                if (mainInstance == null) {
                        return false;
                }
                final String dimension = getWorldId(serverPlayerEntity.serverLevel());
                for (final Simulator simulator : mainInstance.getSimulators()) {
                        if (!dimension.equals(simulator.dimension)) {
                                continue;
                        }
                        if (!Config.getServer().getUseThreadedSimulation()) {
                                // Non-threaded simulation ticks on the server thread, so the data maps
                                // are safe to read while handling the packet.
                                return isNearVehicleOrLift(simulator, serverPlayerEntity, sidingId, vehicleId, maxDistance);
                        }
                        // Threaded simulation: hop onto the simulator thread and wait for the
                        // answer. A 1 s bound tolerates a busy tick / path generation; the client
                        // also resends its riding state once per second while riding, so a
                        // transient timeout retries instead of losing the boarding state.
                        final boolean[] result = {false};
                        final CountDownLatch latch = new CountDownLatch(1);
                        simulator.run(() -> {
                                try {
                                        result[0] = isNearVehicleOrLift(simulator, serverPlayerEntity, sidingId, vehicleId, maxDistance);
                                } finally {
                                        latch.countDown();
                                }
                        });
                        try {
                                return latch.await(1000, TimeUnit.MILLISECONDS) && result[0];
                        } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return false;
                        }
                }
                return false;
        }

        private static boolean isNearVehicleOrLift(Simulator simulator, ServerPlayer serverPlayerEntity, long sidingId, long vehicleId, double maxDistance) {
                Siding siding = simulator.sidingIdMap.get(sidingId);
                Vehicle vehicle = siding == null ? null : siding.getVehicleById(vehicleId);
                if (vehicle == null) {
                        for (final Siding candidateSiding : simulator.sidings) {
                                final Vehicle candidateVehicle = candidateSiding.getVehicleById(vehicleId);
                                if (candidateVehicle != null) {
                                        vehicle = candidateVehicle;
                                        break;
                                }
                        }
                }
                if (vehicle != null) {
                        final Vehicle.PositionAndTiltAngle head = vehicle.getHeadPositionAndTiltAngle();
                        if (head == null) {
                                return false;
                        }
                        final Vector position = head.position();
                        final double dx = serverPlayerEntity.getX() - position.x();
                        final double dy = serverPlayerEntity.getY() - position.y();
                        final double dz = serverPlayerEntity.getZ() - position.z();
                        final double nearDistance = maxDistance * maxDistance;
                        if (dx * dx + dy * dy + dz * dz <= nearDistance) {
                                return true;
                        }
                        // Boarding anywhere along a long train is legitimate: the player may be at
                        // the rear car while the head is totalVehicleLength away along the path.
                        final double allowed = maxDistance + Math.max(0, vehicle.vehicleExtraData.getTotalVehicleLength());
                        return dx * dx + dy * dy + dz * dz <= allowed * allowed;
                }
                // Lift riding uses the same packet with sidingId 0; accept when the player is in
                // the same dimension and near one of the lift's floor positions (the lift may be
                // mid-shaft between two floors).
                final Lift lift = simulator.liftIdMap.get(vehicleId);
                if (lift == null) {
                        return false;
                }
                final boolean[] nearLift = {false};
                final double allowed = maxDistance + 128;
                final double allowedSquared = allowed * allowed;
                lift.iterateFloors(liftFloor -> {
                        if (!nearLift[0]) {
                                final Position floorPosition = liftFloor.getPosition();
                                final double dx = serverPlayerEntity.getX() - floorPosition.getX();
                                final double dy = serverPlayerEntity.getY() - floorPosition.getY();
                                final double dz = serverPlayerEntity.getZ() - floorPosition.getZ();
                                if (dx * dx + dy * dy + dz * dz <= allowedSquared) {
                                        nearLift[0] = true;
                                }
                        }
                });
                return nearLift[0];
        }

        public static void updateRidingEntity(ServerPlayer serverPlayerEntity, boolean dismount) {
                if (dismount) {
                        RIDING_PLAYERS.remove(serverPlayerEntity.getUUID());
                        updatePlayer(serverPlayerEntity, false);
                } else {
                        RIDING_PLAYERS.put(serverPlayerEntity.getUUID(), () -> updatePlayer(serverPlayerEntity, true));
                }
        }

        public static String getWorldId(Level world) {
                final ResourceLocation identifier = world.dimension().location();
                return String.format("%s/%s", identifier.getNamespace(), identifier.getPath());
        }

        public static int findFreePort(int startingPort) {
                for (int i = Math.max(1024, startingPort); i <= 65535; i++) {
                        // Start with port 80, then search from 1025 onwards
                        try (final ServerSocket serverSocket = new ServerSocket(i == 1024 ? 80 : i)) {
                                final int port = serverSocket.getLocalPort();
                                LOGGER.info("Found available port: {}", port);
                                return port;
                        } catch (Exception ignored) {
                        }
                }
                return 0;
        }

        public static void openConnectionSafe(String url, Consumer<InputStream> callback, String... requestProperties) {
                try {
                        final URLConnection urlConnection = new java.net.URI(url).toURL().openConnection();
                        // Only HTTP(S) endpoints expose the request-property API; anything else (a jar:
                        // or file: URL) used to fail with a ClassCastException after the cast.
                        if (!(urlConnection instanceof HttpURLConnection connection)) {
                                MTR.LOGGER.error("Unsupported URL scheme for openConnectionSafe: {}", url);
                                return;
                        }
                        // Bound the request: without timeouts a stalled host parked the calling
                        // executor thread (and its callback) forever.
                        connection.setConnectTimeout(HTTP_TIMEOUT_MILLIS);
                        connection.setReadTimeout(HTTP_TIMEOUT_MILLIS);
                        connection.setUseCaches(false);

                        for (int i = 0; i < requestProperties.length / 2; i++) {
                                connection.setRequestProperty(requestProperties[2 * i], requestProperties[2 * i + 1]);
                        }

                        try (final InputStream inputStream = connection.getInputStream()) {
                                callback.accept(inputStream);
                        } catch (Exception e) {
                                MTR.LOGGER.error("", e);
                        }
                } catch (Exception e) {
                        MTR.LOGGER.error("", e);
                }
        }

        public static void openConnectionSafeJson(String url, Consumer<JsonElement> callback, String... requestProperties) {
                openConnectionSafe(url, inputStream -> {
                        try (final InputStreamReader inputStreamReader = new InputStreamReader(inputStream, StandardCharsets.UTF_8)) {
                                callback.accept(JsonParser.parseReader(inputStreamReader));
                        } catch (Exception e) {
                                MTR.LOGGER.error("", e);
                        }
                }, requestProperties);
        }

        public static void writeFromClient() {
                isDedicatedServer = false;
        }

        public static void createWebserverSetup(Consumer<Webserver> webserverSetup) {
                MTR.webserverSetup = webserverSetup;
        }

        private static final java.util.concurrent.ThreadLocalRandom RANDOM = java.util.concurrent.ThreadLocalRandom.current();

        public static String randomString() {
                // One shared RNG instead of a new Random (seeded from the global nanotime
                // counter, under its lock) per call — called once per Blockbench element.
                return Integer.toHexString(RANDOM.nextInt());
        }

        /**
         * @return the embedded simulation core, or {@code null} before the server started or on
         *         the logical client — readers must hop onto the simulator thread through
         *         {@link Main#getSimulators()} + {@code Simulator#run} for live state
         */
        @Nullable
        public static Main getMain() {
                return main;
        }

        private static LiteralCommandNode<CommandSourceStack> depotOperationFromCommand(LiteralArgumentBuilder<CommandSourceStack> commandBuilder, DepotOperation depotOperation) {
                return commandBuilder.requires(serverCommandSource -> serverCommandSource.hasPermission(2)).then(Commands.literal("allDepots").executes(contextHandler -> {
                        contextHandler.getSource().sendSuccess(depotOperation.translationHolderAll::getText, true);
                        return depotOperationFromCommand(contextHandler.getSource().getLevel(), "", depotOperation);
                })).then(Commands.literal("depot").then(Commands.argument("name", StringArgumentType.greedyString()).executes(contextHandler -> {
                        final String filter = StringArgumentType.getString(contextHandler, "name");
                        contextHandler.getSource().sendSuccess(() -> depotOperation.translationHolderName.getText(filter), true);
                        return depotOperationFromCommand(contextHandler.getSource().getLevel(), filter, depotOperation);
                }))).build();
        }

        private static int depotOperationFromCommand(ServerLevel world, String filter, DepotOperation depotOperation) {
                final DepotOperationByName depotOperationByName = new DepotOperationByName();
                depotOperationByName.setFilter(filter);
                sendMessageC2S(depotOperation.operation, world.getServer(), world, depotOperationByName, null, null);
                return 1;
        }

        private static int startBenchmark(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context, boolean orbit) throws CommandSyntaxException {
                final ServerPlayer serverPlayer = context.getSource().getPlayerOrException();
                final int seconds = IntegerArgumentType.getInteger(context, "seconds");
                RegistryServer.sendPacketToClient(serverPlayer, new PacketBenchmark(true, seconds, orbit));
                context.getSource().sendSuccess(() -> Component.literal(String.format("Benchmark started on %s for %d seconds%s", serverPlayer.getName().getString(), seconds, orbit ? " (orbiting camera)" : "")), true);
                return 1;
        }

        private static void updatePlayer(ServerPlayer serverPlayerEntity, boolean isRiding) {
                serverPlayerEntity.fallDistance = 0;
                serverPlayerEntity.setNoGravity(isRiding);
                serverPlayerEntity.noPhysics = isRiding;
                ((PlayerTeleportationStateAccessor) serverPlayerEntity).setIsChangingDimension(isRiding);
        }

        private enum DepotOperation {
                GENERATE(TranslationProvider.COMMAND_MTR_GENERATE_ALL, TranslationProvider.COMMAND_MTR_GENERATE_FILTER, OperationProcessor.GENERATE_BY_DEPOT_NAME),
                CLEAR(TranslationProvider.COMMAND_MTR_CLEAR_ALL, TranslationProvider.COMMAND_MTR_CLEAR_FILTER, OperationProcessor.CLEAR_BY_DEPOT_NAME),
                INSTANT_DEPLOY(TranslationProvider.COMMAND_MTR_INSTANT_DEPLOY_ALL, TranslationProvider.COMMAND_MTR_INSTANT_DEPLOY_FILTER, OperationProcessor.INSTANT_DEPLOY_BY_DEPOT_NAME);

                private final TranslationProvider.TranslationHolder translationHolderAll;
                private final TranslationProvider.TranslationHolder translationHolderName;
                private final String operation;

                DepotOperation(TranslationProvider.TranslationHolder translationHolderAll, TranslationProvider.TranslationHolder translationHolderName, String operation) {
                        this.translationHolderAll = translationHolderAll;
                        this.translationHolderName = translationHolderName;
                        this.operation = operation;
                }
        }
}
