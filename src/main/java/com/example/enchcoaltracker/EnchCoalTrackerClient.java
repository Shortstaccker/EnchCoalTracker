package com.example.enchcoaltracker;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class EnchCoalTrackerClient implements ClientModInitializer {
    private static final String MOD_ID = "enchcoaltracker";
    private static final double COAL_PER_ENCHANTED_COAL = 160.0;
    private static final long DEFAULT_COLLECTION_UPDATE_INTERVAL_MS = 20_000;
    private static final long MIN_COLLECTION_UPDATE_INTERVAL_MS = 5_000;
    private static final long BAZAAR_UPDATE_INTERVAL_MS = 60_000;

    private boolean hudEnabled = true;
    private int hudX = 10;
    private int hudY = 10;
    private int hudColor = 0xFFFFFFFF;
    private BlockPos lastMiningPos = null;
    private boolean wasMiningCoal = false;
    private long apiStartCoalCollection = -1;
    private long apiLatestCoalCollection = -1;
    private double apiConfirmedCoalGained = 0.0;
    private long lastApiRateCoalCollection = -1;
    private long lastApiRateTime = -1;
    private long lastBlockCountTime = 0;
    private double estimatedCoalPerBlock = 95.0;
    private int localCoalBlocksMined = 0;
    private int lastApiCoalBlocksMined = 0;
    private double liveEstimatedCoalGained = 0.0;
    private long apiRateStartTime = -1;
    private double cachedApiEnchCoalPerHour = 0.0;
    private double cachedApiCoinsPerHour = 0.0;
    private double liveEnchCoalPerHour = 0.0;
    private double liveCoinsPerHour = 0.0;
    private long liveRateStartTime = System.currentTimeMillis();
    private long lastCollectionUpdate = 0;
    private long lastBazaarUpdate = 0;
    private long collectionUpdateIntervalMs = DEFAULT_COLLECTION_UPDATE_INTERVAL_MS;
    private long collectionRateLimitedUntil = 0;
    private double enchantedCoalSellPrice = 0.0;
    private String hypixelApiKey = "";
    private final AtomicBoolean collectionUpdateInProgress = new AtomicBoolean(false);
    private final AtomicBoolean bazaarUpdateInProgress = new AtomicBoolean(false);

    @Override
    public void onInitializeClient() {
        loadConfig();
        registerCommands();

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null) return;

            detectCoalMining(client);

            long now = System.currentTimeMillis();

            if (now - lastCollectionUpdate > collectionUpdateIntervalMs) {
                if (updateCoalCollection(client)) {
                    lastCollectionUpdate = now;
                }
            }

            if (now - lastBazaarUpdate > BAZAAR_UPDATE_INTERVAL_MS) {
                if (updateBazaarPrice()) {
                    lastBazaarUpdate = now;
                }
            }
        });

        HudElementRegistry.addLast(Identifier.of(MOD_ID, "hud"), (drawContext, tickCounter) -> {
            MinecraftClient client = MinecraftClient.getInstance();

            if (client.player == null || !hudEnabled) return;

            double sessionEnchCoal = apiConfirmedCoalGained / COAL_PER_ENCHANTED_COAL;

            drawContext.drawText(client.textRenderer, "API Coins/h: " + String.format("%,.0f", cachedApiCoinsPerHour), hudX, hudY, hudColor, true);
            drawContext.drawText(client.textRenderer, "API Ench Coal/h: " + String.format("%.2f", cachedApiEnchCoalPerHour), hudX, hudY + 10, hudColor, true);
            drawContext.drawText(client.textRenderer, "Session Ench Coal: " + String.format("%.2f", sessionEnchCoal), hudX, hudY + 20, hudColor, true);
            drawContext.drawText(client.textRenderer, "Live Coins/h: " + String.format("%,.0f", liveCoinsPerHour), hudX, hudY + 30, hudColor, true);
            drawContext.drawText(client.textRenderer, "Live Ench Coal/h: " + String.format("%.2f", liveEnchCoalPerHour), hudX, hudY + 40, hudColor, true);
        });
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            var ectCommand = dispatcher.register(literal("ect")
                .executes(context -> {
                    sendCommandHelp(context.getSource());
                    return 1;
                })
                .then(literal("toggle")
                        .executes(context -> {
                            hudEnabled = !hudEnabled;
                            saveConfig();
                            context.getSource().sendFeedback(Text.literal("HUD: " + (hudEnabled ? "ON" : "OFF")));
                            return 1;
                        })
                )
                .then(literal("pos")
                        .then(argument("x", IntegerArgumentType.integer(0))
                                .then(argument("y", IntegerArgumentType.integer(0))
                                        .executes(context -> {
                                            hudX = IntegerArgumentType.getInteger(context, "x");
                                            hudY = IntegerArgumentType.getInteger(context, "y");
                                            saveConfig();

                                            context.getSource().sendFeedback(Text.literal("HUD moved to " + hudX + ", " + hudY));
                                            return 1;
                                        })
                                )
                        )
                )
                .then(literal("apikey")
                        .then(argument("key", StringArgumentType.word())
                                .executes(context -> {
                                    return setHypixelApiKey(context.getSource(), StringArgumentType.getString(context, "key"));
                                })
                        )
                )
                .then(literal("api")
                        .then(literal("key")
                                .then(argument("key", StringArgumentType.word())
                                        .executes(context -> {
                                            return setHypixelApiKey(context.getSource(), StringArgumentType.getString(context, "key"));
                                        })
                                )
                        )
                        .then(literal("interval")
                                .then(argument("seconds", IntegerArgumentType.integer(5, 300))
                                        .executes(context -> {
                                            int seconds = IntegerArgumentType.getInteger(context, "seconds");
                                            collectionUpdateIntervalMs = seconds * 1000L;
                                            lastCollectionUpdate = 0;
                                            saveConfig();

                                            context.getSource().sendFeedback(Text.literal("API update interval set to " + seconds + " seconds."));
                                            return 1;
                                        })
                                )
                        )
                )
                .then(literal("color")
                        .then(argument("hex", StringArgumentType.word())
                                .executes(context -> {
                                    String hex = StringArgumentType.getString(context, "hex");

                                    try {
                                        hudColor = parseHudColor(hex);
                                        saveConfig();
                                        context.getSource().sendFeedback(Text.literal("HUD color set to #" + formatHudColor(hudColor)));
                                        return 1;
                                    } catch (IllegalArgumentException e) {
                                        context.getSource().sendError(Text.literal("Use /ect color <RRGGBB> or <AARRGGBB>, for example /ect color 00FFAA."));
                                        return 0;
                                    }
                                })
                        )
                )
                .then(literal("reset")
                        .executes(context -> {
                            resetSession();
                            context.getSource().sendFeedback(Text.literal("Session reset."));
                            return 1;
                        })
                )
            );

            dispatcher.register(literal("enchcoaltracker").redirect(ectCommand));
            dispatcher.register(literal("enchcoal").redirect(ectCommand));
            dispatcher.register(literal(".ect").redirect(ectCommand));
        });
    }

    private void sendCommandHelp(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source) {
        source.sendFeedback(Text.literal("Ench Coal Tracker commands: /ect toggle, /ect pos <x> <y>, /ect color <RRGGBB>, /ect api key <key>, /ect api interval <seconds>, /ect reset"));
    }

    private int setHypixelApiKey(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, String key) {
        hypixelApiKey = key.trim();
        saveConfig();

        source.sendFeedback(Text.literal(
                hypixelApiKey.isEmpty() ? "Hypixel API key cleared." : "Hypixel API key saved."
        ));
        return 1;
    }

    private synchronized void resetSession() {
        apiRateStartTime = System.currentTimeMillis();
        apiStartCoalCollection = apiLatestCoalCollection;
        apiConfirmedCoalGained = 0.0;
        cachedApiEnchCoalPerHour = 0.0;
        cachedApiCoinsPerHour = 0.0;
        lastApiRateCoalCollection = -1;
        lastApiRateTime = -1;
        localCoalBlocksMined = 0;
        lastApiCoalBlocksMined = 0;
        liveEstimatedCoalGained = 0.0;
        liveRateStartTime = System.currentTimeMillis();
        liveEnchCoalPerHour = 0.0;
        liveCoinsPerHour = 0.0;
        lastMiningPos = null;
        wasMiningCoal = false;
    }

    private boolean updateCoalCollection(MinecraftClient client) {
        if (hypixelApiKey.isBlank()) {
            return false;
        }

        if (System.currentTimeMillis() < collectionRateLimitedUntil) {
            return false;
        }

        if (!collectionUpdateInProgress.compareAndSet(false, true)) {
            return false;
        }

        UUID uuid = client.player.getUuid();
        String uuidNoDashes = uuid.toString().replace("-", "");

        new Thread(() -> {
            try {
                HttpURLConnection con = openGetConnection("https://api.hypixel.net/v2/skyblock/profiles?uuid=" + uuidNoDashes);
                con.setRequestMethod("GET");
                con.setRequestProperty("API-Key", hypixelApiKey);

                int responseCode = con.getResponseCode();
                updateCollectionRateLimit(con, responseCode);
                if (responseCode == 429) {
                    return;
                }
                if (responseCode < 200 || responseCode >= 300) {
                    throw new IOException("Hypixel API returned HTTP " + responseCode);
                }

                JsonObject json = JsonParser.parseReader(new InputStreamReader(con.getInputStream())).getAsJsonObject();
                JsonArray profiles = json.getAsJsonArray("profiles");
                if (profiles == null) return;

                JsonObject selectedProfile = null;
                for (JsonElement element : profiles) {
                    JsonObject profile = element.getAsJsonObject();

                    if (profile.has("selected") && profile.get("selected").getAsBoolean()) {
                        selectedProfile = profile;
                        break;
                    }
                }

                if (selectedProfile == null) return;

                JsonObject members = selectedProfile.getAsJsonObject("members");
                if (members == null || !members.has(uuidNoDashes)) return;

                JsonObject member = members.getAsJsonObject(uuidNoDashes);
                JsonObject collection = member.getAsJsonObject("collection");
                if (collection == null || !collection.has("COAL")) return;

                updateApiRates(collection.get("COAL").getAsLong());
            } catch (Exception e) {
                e.printStackTrace();
            } finally {
                collectionUpdateInProgress.set(false);
            }
        }, "EnchCoalTracker-Collection").start();

        return true;
    }

    private synchronized void updateApiRates(long coalCollection) {
        long now = System.currentTimeMillis();

        if (apiStartCoalCollection == -1) {
            apiStartCoalCollection = coalCollection;
            apiRateStartTime = now;
        }

        apiLatestCoalCollection = coalCollection;
        apiConfirmedCoalGained = Math.max(0, apiLatestCoalCollection - apiStartCoalCollection);

        if (lastApiRateCoalCollection == -1 || lastApiRateTime == -1) {
            lastApiRateCoalCollection = coalCollection;
            lastApiRateTime = now;
            lastApiCoalBlocksMined = localCoalBlocksMined;
            return;
        }

        long coalDelta = coalCollection - lastApiRateCoalCollection;
        long timeDelta = now - lastApiRateTime;
        int localBlockDelta = localCoalBlocksMined - lastApiCoalBlocksMined;

        if (coalDelta < 0) {
            lastApiRateCoalCollection = coalCollection;
            lastApiRateTime = now;
            lastApiCoalBlocksMined = localCoalBlocksMined;
            cachedApiEnchCoalPerHour = 0.0;
            cachedApiCoinsPerHour = 0.0;
            return;
        }

        if (coalDelta == 0) {
            return;
        }

        if (timeDelta > 0) {
            double hours = timeDelta / 3600000.0;
            cachedApiEnchCoalPerHour = (coalDelta / COAL_PER_ENCHANTED_COAL) / hours;
            cachedApiCoinsPerHour = cachedApiEnchCoalPerHour * enchantedCoalSellPrice;
        }

        if (localBlockDelta > 0) {
            estimatedCoalPerBlock = (double) coalDelta / localBlockDelta;
        }

        lastApiRateCoalCollection = coalCollection;
        lastApiRateTime = now;
        lastApiCoalBlocksMined = localCoalBlocksMined;
    }

    private boolean updateBazaarPrice() {
        if (!bazaarUpdateInProgress.compareAndSet(false, true)) {
            return false;
        }

        new Thread(() -> {
            try {
                HttpURLConnection con = openGetConnection("https://api.hypixel.net/skyblock/bazaar");
                con.setRequestMethod("GET");

                JsonObject json = JsonParser.parseReader(new InputStreamReader(con.getInputStream())).getAsJsonObject();
                JsonObject quickStatus = json
                        .getAsJsonObject("products")
                        .getAsJsonObject("ENCHANTED_COAL")
                        .getAsJsonObject("quick_status");

                enchantedCoalSellPrice = quickStatus.get("sellPrice").getAsDouble();
                liveCoinsPerHour = liveEnchCoalPerHour * enchantedCoalSellPrice;
            } catch (Exception e) {
                e.printStackTrace();
            } finally {
                bazaarUpdateInProgress.set(false);
            }
        }, "EnchCoalTracker-Bazaar").start();

        return true;
    }

    private void detectCoalMining(MinecraftClient client) {
        if (client.world == null) return;

        if (wasMiningCoal && lastMiningPos != null && !isCoalOre(client.world.getBlockState(lastMiningPos).getBlock())) {
            recordCoalBlockBreak();
        }

        if (client.crosshairTarget == null || client.crosshairTarget.getType() != HitResult.Type.BLOCK) {
            return;
        }

        BlockHitResult hit = (BlockHitResult) client.crosshairTarget;
        BlockPos pos = hit.getBlockPos();

        if (isCoalOre(client.world.getBlockState(pos).getBlock()) && client.options.attackKey.isPressed()) {
            lastMiningPos = pos;
            wasMiningCoal = true;
        }
    }

    private boolean isCoalOre(Block block) {
        return block == Blocks.COAL_ORE || block == Blocks.DEEPSLATE_COAL_ORE;
    }

    private synchronized void recordCoalBlockBreak() {
        long now = System.currentTimeMillis();

        if (now - lastBlockCountTime > 250) {
            localCoalBlocksMined++;
            liveEstimatedCoalGained += estimatedCoalPerBlock;
            updateLiveRates();
            lastBlockCountTime = now;
        }

        wasMiningCoal = false;
        lastMiningPos = null;
    }

    private void updateLiveRates() {
        double hours = (System.currentTimeMillis() - liveRateStartTime) / 3600000.0;
        if (hours <= 0) return;

        double liveEnchCoalGained = liveEstimatedCoalGained / COAL_PER_ENCHANTED_COAL;

        liveEnchCoalPerHour = liveEnchCoalGained / hours;
        liveCoinsPerHour = liveEnchCoalPerHour * enchantedCoalSellPrice;
    }

    private void loadConfig() {
        Path configPath = getConfigPath();
        if (!Files.exists(configPath)) {
            return;
        }

        try {
            JsonObject config = JsonParser.parseReader(Files.newBufferedReader(configPath, StandardCharsets.UTF_8)).getAsJsonObject();

            if (config.has("hypixelApiKey")) {
                hypixelApiKey = config.get("hypixelApiKey").getAsString();
            }
            if (config.has("hudEnabled")) {
                hudEnabled = config.get("hudEnabled").getAsBoolean();
            }
            if (config.has("hudX")) {
                hudX = config.get("hudX").getAsInt();
            }
            if (config.has("hudY")) {
                hudY = config.get("hudY").getAsInt();
            }
            if (config.has("hudColor")) {
                hudColor = parseHudColor(config.get("hudColor").getAsString());
            }
            if (config.has("collectionUpdateIntervalMs")) {
                collectionUpdateIntervalMs = Math.max(
                        MIN_COLLECTION_UPDATE_INTERVAL_MS,
                        config.get("collectionUpdateIntervalMs").getAsLong()
                );
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void saveConfig() {
        JsonObject config = new JsonObject();
        config.addProperty("hypixelApiKey", hypixelApiKey);
        config.addProperty("hudEnabled", hudEnabled);
        config.addProperty("hudX", hudX);
        config.addProperty("hudY", hudY);
        config.addProperty("hudColor", formatHudColor(hudColor));
        config.addProperty("collectionUpdateIntervalMs", collectionUpdateIntervalMs);

        try {
            Path configPath = getConfigPath();
            Files.createDirectories(configPath.getParent());
            Files.writeString(configPath, config.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private Path getConfigPath() {
        return FabricLoader.getInstance().getConfigDir().resolve(MOD_ID + ".json");
    }

    private HttpURLConnection openGetConnection(String url) throws IOException {
        return (HttpURLConnection) URI.create(url).toURL().openConnection();
    }

    private void updateCollectionRateLimit(HttpURLConnection con, int responseCode) {
        int remaining = parseHeaderInt(con, "RateLimit-Remaining", Integer.MAX_VALUE);
        int resetSeconds = parseHeaderInt(con, "RateLimit-Reset", 0);

        if (responseCode == 429 || remaining <= 1) {
            collectionRateLimitedUntil = System.currentTimeMillis() + Math.max(1, resetSeconds) * 1000L;
        }
    }

    private int parseHeaderInt(HttpURLConnection con, String header, int fallback) {
        String value = con.getHeaderField(header);
        if (value == null) {
            return fallback;
        }

        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private int parseHudColor(String rawColor) {
        String color = rawColor.trim();
        if (color.startsWith("#")) {
            color = color.substring(1);
        }

        if (!color.matches("[0-9a-fA-F]{6}|[0-9a-fA-F]{8}")) {
            throw new IllegalArgumentException("Invalid HUD color: " + rawColor);
        }

        long parsed = Long.parseLong(color, 16);
        if (color.length() == 6) {
            parsed |= 0xFF000000L;
        }

        return (int) parsed;
    }

    private String formatHudColor(int color) {
        return String.format("%08X", color);
    }
}
