package com.mcbot.ai;

import com.google.gson.*;
import net.minecraft.client.Minecraft;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * ClaudeClient — sends the player's goal to the Claude API and returns
 * a list of tasks as JSON for the TaskQueue to execute.
 *
 * ─── SETUP ───────────────────────────────────────────────────────────────
 * 在 config/mcbot-brain.json 里配置网关、模型和 Key（自由切换，无需重新构建）：
 *   {"apiUrl":"http://127.0.0.1:7863/v1/chat/completions","model":"cn:deepseek-v4.1-flash","apiKey":"..."}
 * 不写配置文件则用下面的默认值。
 * ─────────────────────────────────────────────────────────────────────────
 */
public class ClaudeClient {

    // 可配置：从 config/mcbot-brain.json 读取，改配置即可切换网关/模型/Key
    private static String apiUrl   = "http://127.0.0.1:7863/v1/chat/completions";
    private static String model    = "cn:deepseek-v4.1-flash";
    private static String apiKey   = "sk-98d3359e3b0ba67926e4bdd9a8a3293f96bdb8f6";
    private static final int MAX_TOKENS = 1024;

    private static final Gson GSON = new GsonBuilder().create();

    // 记忆：保留最近的目标，让 AI 有上下文
    private static final List<String> HISTORY = new ArrayList<>();
    private static final int HISTORY_MAX = 5;

    static {
        loadConfig();
    }

    private static void loadConfig() {
        File cfgFile = new File("config/mcbot-brain.json");
        if (!cfgFile.exists()) return;
        try (Reader reader = new FileReader(cfgFile, StandardCharsets.UTF_8)) {
            JsonObject cfg = GSON.fromJson(reader, JsonObject.class);
            if (cfg.has("apiUrl")) apiUrl = cfg.get("apiUrl").getAsString();
            if (cfg.has("model"))  model  = cfg.get("model").getAsString();
            if (cfg.has("apiKey")) apiKey = cfg.get("apiKey").getAsString();
        } catch (Exception e) {
            // 配置读取失败则用默认值
        }
    }

    /**
     * Sends the player's natural-language goal to Claude.
     * Returns a CompletableFuture<String> with the raw JSON task list.
     * Call this off the main thread.
     */
    public static CompletableFuture<String> planTasks(String playerGoal, String inventorySummary, String position) {
        return CompletableFuture.supplyAsync(() -> {
            String key = resolveKey();
            if (key.isBlank()) {
                return errorJson("No API key set. Paste your key into ClaudeClient.java or set MC_BOT_CLAUDE_KEY env var.");
            }

            String systemPrompt = buildSystemPrompt();
            String userMessage  = buildUserMessage(playerGoal, inventorySummary, position);
            // 记录历史（保留最近 5 条，供下次作为上下文）
            HISTORY.add(playerGoal);
            while (HISTORY.size() > HISTORY_MAX) HISTORY.remove(0);

            try {
                String requestBody = buildRequestBody(systemPrompt, userMessage);
                String response = sendRequest(key, requestBody);
                return extractContent(response);
            } catch (Exception e) {
                return errorJson("API error: " + e.getMessage());
            }
        });
    }

    // ── Request building ──────────────────────────────────────────────────

    private static String buildUserMessage(String goal, String inventory, String position) {
        StringBuilder sb = new StringBuilder();
        if (!HISTORY.isEmpty()) {
            sb.append("Previous goals (context of earlier requests):\n");
            for (String h : HISTORY) {
                sb.append("- ").append(h).append("\n");
            }
            sb.append("\n");
        }
        sb.append("Player current position (x,y,z): ").append(position).append("\n");
        sb.append("Player goal: ").append(goal).append("\n\nInventory: ").append(inventory);
        return sb.toString();
    }

    private static String buildSystemPrompt() {
        return """
                You are the AI brain of a Minecraft bot. Given a player's goal, output ONLY a JSON array of tasks.
                Each task has: {"type":"GATHER|TRAVEL|MINE|NAVIGATE|FARM|BUILD|FIGHT|EXPLORE|WAIT|CHAT","description":"...","args":["..."]}

                Types (PREFER GATHER and TRAVEL — they know when they're done):
                - GATHER: collect N of a resource. args[0] = resource, args[1] = count.
                  resources: diamond, iron, gold, copper, coal, redstone, lapis, emerald, ancient, obsidian, stone, dirt, sand, wood
                - TRAVEL: route to coordinates and stop on arrival. args = ["x","z"] or ["x","y","z"]
                - CRAFT: craft an item at an open crafting table. args[0] = item, args[1] = count.
                  items: planks, stick, crafting_table, chest, furnace, iron/diamond + _pickaxe/_sword/_axe/_helmet/_chestplate/_leggings/_boots
                - MINE: keep mining an ore forever (no count). args[0] = ore name
                - NAVIGATE: like TRAVEL. args[0]=x, args[1]=z
                - FARM / FIGHT / EXPLORE: no args
                - BUILD: build with no schematic. args[0]=shape, then sizes or coords.
  platform(W,L) flat floor at feet; wall(W,H) in front; pillar(W,H); box(W,L,H hollow).
  fill(x1,z1,x2,z2,y) fill a flat rectangle region: two opposite X/Z corners + fixed Y layer. Uses blocks from inventory, skips existing blocks. Example: ["fill","-235","-516","-192","-448","144"] fills that rectangle at Y=144.
                - WAIT: args[0] = ticks
                - CHAT: args[0] = message to send

                Keep task lists SHORT (3-6 tasks max). Prioritise the most direct path to the goal.
                Output ONLY the JSON array. No explanation, no markdown.

                CRITICAL constraints — you are a client-side bot with LIMITED perception and reach:
                - You can only see and act NEAR the player (about 6 blocks). You cannot see distant terrain.
                - Placing blocks works only within ~6 blocks of the player. For a distant build/fill target, FIRST TRAVEL close to it, THEN build.
                - Do NOT invent coordinates for places you have not been told about. Build/fill relative to the player's current position unless the goal gives explicit coordinates.
                - Use ONLY materials listed in the player's Inventory. Never assume unlimited blocks.

                Example for "get me 3 diamonds then come home":
                [
                  {"type":"GATHER","description":"Mine 3 diamonds","args":["diamond","3"]},
                  {"type":"TRAVEL","description":"Return to base","args":["0","64"]},
                  {"type":"CHAT","description":"Done","args":["[MC BOT] Got the diamonds!"]}
                ]
                """;
    }

    private static String buildRequestBody(String system, String user) {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("max_tokens", MAX_TOKENS);

        JsonArray messages = new JsonArray();
        JsonObject sysMsg = new JsonObject();
        sysMsg.addProperty("role", "system");
        sysMsg.addProperty("content", system);
        messages.add(sysMsg);
        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", user);
        messages.add(userMsg);
        body.add("messages", messages);

        return GSON.toJson(body);
    }

    private static String sendRequest(String apiKey, String body) throws Exception {
        URL url = new URL(apiUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setDoOutput(true);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(20000);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }

        int status = conn.getResponseCode();
        InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String response = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        if (status >= 400) throw new IOException("HTTP " + status + ": " + response);
        return response;
    }

    private static String extractContent(String response) {
        JsonObject obj = GSON.fromJson(response, JsonObject.class);
        JsonArray choices = obj.getAsJsonArray("choices");
        if (choices != null && !choices.isEmpty()) {
            return choices.get(0).getAsJsonObject().get("message").getAsJsonObject().get("content").getAsString();
        }
        return errorJson("Empty response from API");
    }

    private static String resolveKey() {
        return apiKey;
    }

    private static String errorJson(String msg) {
        return "[{\"type\":\"CHAT\",\"description\":\"Error\",\"args\":[\"[MC BOT Brain Error] " + msg + "\"]}]";
    }
}
